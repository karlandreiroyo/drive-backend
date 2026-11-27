/*
 * ESP32 Drowsiness Alert Controller (Serial + Local HTTP + Cloudflare Relay)
 * -------------------------------------------------------------------------
 * Drives 6 vibration motors + 1 buzzer:
 *  1) Local Mobile App over Wi-Fi (HTTP, port 80): GET /, /alert, /clear, /status
 *  2) Cloud Relay Polling (HTTPS): GET https://drive-app-relay.webcam-cloud-server.workers.dev/status
 *  3) Raspberry Pi / PC bridge over Serial (USB) or Serial2 (UART)
 */

#include <WiFi.h>
#include <WebServer.h>
#include <HTTPClient.h>
#include <WiFiClientSecure.h>

// ---- Wi-Fi (2.4 GHz only) ----
const char* WIFI_SSID = "Mosh";
const char* WIFI_PASS = "09666741206";

// ---- Cloudflare Relay URL ----
const char* CLOUD_STATUS_URL = "https://drive-app-relay.webcam-cloud-server.workers.dev/status";
const unsigned long CLOUD_POLL_INTERVAL_MS = 350;  // Fast polling (~3x per second)
const int CLOUD_HTTP_TIMEOUT_MS = 1200;

WebServer server(80);

// ---- Pin assignments ----
const int motorPins[6] = {4, 16, 17, 18, 19, 21};
const int buzzerPin = 23;
const int RX_PIN = 26;
const int TX_PIN = 27;

// ---- Timing constants (milliseconds) ----
const unsigned long PULSE_ON_MS = 500;
const unsigned long PULSE_OFF_MS = 300;
const unsigned long FAILSAFE_TIMEOUT_MS = 5000;
const unsigned long HTTP_ALERT_MAX_MS = 0;
const unsigned long WIFI_RETRY_MS = 10000;
const unsigned int MAX_LINE_LEN = 120;

// ---- State ----
bool alertActive = false;
bool alertFromSerial = false;
bool lastCloudDrowsy = false;
bool pulseOn = false;
bool readyAnnounced = false;
bool wifiWasConnected = false;
unsigned long lastPulseChange = 0;
unsigned long lastCommandTime = 0;
unsigned long alertStartedAt = 0;
unsigned long lastWifiRetry = 0;
unsigned long lastCloudPoll = 0;

String usbLine = "";
String piLine = "";

void setOutputs(bool on) {
  digitalWrite(buzzerPin, on ? HIGH : LOW);
  for (int i = 0; i < 6; i++) {
    digitalWrite(motorPins[i], on ? HIGH : LOW);
  }
}

void broadcast(const String &msg) {
  Serial.println(msg);
  Serial2.println(msg);
}

void startAlert(bool fromSerial) {
  if (fromSerial) lastCommandTime = millis();
  alertFromSerial = fromSerial;
  if (!alertActive) {
    alertActive = true;
    pulseOn = true;
    lastPulseChange = millis();
    alertStartedAt = millis();
    setOutputs(true);
    broadcast("ALERT_ON");
  }
}

void stopAlert() {
  if (alertActive) {
    alertActive = false;
    pulseOn = false;
    setOutputs(false);
    broadcast("ALERT_OFF");
  } else {
    setOutputs(false);
  }
}

void failSafeStop(const char *reason) {
  alertActive = false;
  pulseOn = false;
  setOutputs(false);
  broadcast("ALERT_OFF");
  broadcast(reason);
}

// ---------- Local HTTP (mobile app hotspot mode) ----------
void sendJson(int code, const String &body) {
  server.sendHeader("Access-Control-Allow-Origin", "*");
  server.sendHeader("Cache-Control", "no-store");
  server.send(code, "application/json", body);
}

void handleRoot() {
  server.sendHeader("Cache-Control", "no-store");
  server.send(200, "text/plain", "ESP32 Drowsiness System API is Active!");
}

void handleApiAlert() {
  Serial.println("--> HTTP /alert");
  startAlert(false);
  sendJson(200, "{\"status\":\"success\",\"message\":\"Alert triggered\"}");
}

void handleApiClear() {
  Serial.println("--> HTTP /clear");
  stopAlert();
  sendJson(200, "{\"status\":\"success\",\"message\":\"Alert cleared\"}");
}

void handleApiStatus() {
  String json = "{\"esp32\":\"CONNECTED\",\"alert\":";
  json += alertActive ? "true" : "false";
  json += ",\"rssi\":" + String(WiFi.RSSI());
  json += ",\"uptime_s\":" + String(millis() / 1000) + "}";
  sendJson(200, json);
}

void handleNotFound() {
  sendJson(404, "{\"status\":\"error\",\"message\":\"Not found\"}");
}

// ---------- Cloudflare Relay Poll ----------
void pollCloudflareRelay() {
  if (WiFi.status() != WL_CONNECTED) return;

  WiFiClientSecure client;
  client.setInsecure();  // Skip root CA verification for fast Cloudflare TLS handshake
  HTTPClient http;
  http.setConnectTimeout(CLOUD_HTTP_TIMEOUT_MS);
  http.setTimeout(CLOUD_HTTP_TIMEOUT_MS);

  if (http.begin(client, CLOUD_STATUS_URL)) {
    int httpCode = http.GET();
    if (httpCode == 200) {
      String payload = http.getString();
      payload.replace(" ", "");  // Normalize whitespace around colons
      bool cloudDrowsy = payload.indexOf("\"drowsy\":true") != -1;

      if (cloudDrowsy && !lastCloudDrowsy) {
        Serial.println("--> CLOUD RELAY: Drowsy = TRUE (Triggering alert)");
        startAlert(false);
      } else if (!cloudDrowsy && lastCloudDrowsy) {
        Serial.println("--> CLOUD RELAY: Drowsy = FALSE (Clearing alert)");
        stopAlert();
      }
      lastCloudDrowsy = cloudDrowsy;
    }
    http.end();
  }
}

// ---------- Serial (Raspberry Pi / PC bridge) ----------
void handleCommand(const String &cmd, bool fromUsb) {
  lastCommandTime = millis();
  if (cmd == "PING") {
    if (fromUsb) {
      Serial.print("\r\n");
      Serial.println("PONG");
      Serial.flush();
    } else {
      Serial2.print("\r\n");
      Serial2.println("PONG");
      Serial2.flush();
    }
    if (!readyAnnounced) {
      readyAnnounced = true;
      broadcast("READY");
    }
  } else if (cmd == "DROWSY_ALERT") {
    startAlert(true);
  } else if (cmd == "CLEAR_ALERT") {
    stopAlert();
  } else if (cmd.length() > 0) {
    Serial.println("UNKNOWN_CMD: " + cmd);
  }
}

void readPort(Stream &port, String &buffer, bool fromUsb) {
  while (port.available()) {
    char c = (char)port.read();
    if (c == '\n') {
      buffer.trim();
      if (buffer.length() > 0) {
        handleCommand(buffer, fromUsb);
      }
      buffer = "";
    } else if (c != '\r') {
      if (buffer.length() < MAX_LINE_LEN) {
        buffer += c;
      } else {
        buffer = "";
      }
    }
  }
}

void setup() {
  Serial.begin(115200);
  delay(1000);
  Serial2.begin(115200, SERIAL_8N1, RX_PIN, TX_PIN);

  pinMode(buzzerPin, OUTPUT);
  digitalWrite(buzzerPin, LOW);
  for (int i = 0; i < 6; i++) {
    pinMode(motorPins[i], OUTPUT);
    digitalWrite(motorPins[i], LOW);
  }

  WiFi.mode(WIFI_STA);
  WiFi.setSleep(false);
  WiFi.setAutoReconnect(true);
  WiFi.begin(WIFI_SSID, WIFI_PASS);
  Serial.println("Connecting to Wi-Fi (non-blocking)...");

  server.on("/", handleRoot);
  server.on("/alert", handleApiAlert);
  server.on("/clear", handleApiClear);
  server.on("/status", handleApiStatus);
  server.onNotFound(handleNotFound);
  server.begin();

  lastCommandTime = millis();
  broadcast("READY");
  Serial.println("ESP32 alert controller ready (Serial + Local HTTP + Cloudflare Relay).");
}

void loop() {
  server.handleClient();
  readPort(Serial, usbLine, true);
  readPort(Serial2, piLine, false);

  unsigned long now = millis();

  bool connected = (WiFi.status() == WL_CONNECTED);
  if (connected && !wifiWasConnected) {
    Serial.println("Wi-Fi connected!");
    Serial.print("Local IP: http://");
    Serial.println(WiFi.localIP());
    Serial.print("Polling Cloudflare Relay: ");
    Serial.println(CLOUD_STATUS_URL);
  } else if (!connected && wifiWasConnected) {
    Serial.println("Wi-Fi lost, retrying...");
  }
  wifiWasConnected = connected;

  if (!connected && now - lastWifiRetry >= WIFI_RETRY_MS) {
    lastWifiRetry = now;
    WiFi.disconnect();
    WiFi.begin(WIFI_SSID, WIFI_PASS);
  }

  // Poll Cloudflare Relay every 350ms when connected to internet
  if (connected && now - lastCloudPoll >= CLOUD_POLL_INTERVAL_MS) {
    lastCloudPoll = now;
    pollCloudflareRelay();
  }

  if (alertActive) {
    unsigned long interval = pulseOn ? PULSE_ON_MS : PULSE_OFF_MS;
    if (now - lastPulseChange >= interval) {
      lastPulseChange = now;
      pulseOn = !pulseOn;
      setOutputs(pulseOn);
    }

    if (alertFromSerial && now - lastCommandTime >= FAILSAFE_TIMEOUT_MS) {
      failSafeStop("FAILSAFE_TIMEOUT");
    }

    if (!alertFromSerial && HTTP_ALERT_MAX_MS > 0 && now - alertStartedAt >= HTTP_ALERT_MAX_MS) {
      failSafeStop("HTTP_ALERT_TIMEOUT");
    }
  }
}