/*
 * ESP32 Drowsiness Alert Controller
 * Serial + Local HTTP + Cloudflare Relay + WiFiMulti + Dynamic PWM + NVS Flash
 */

#include <WiFi.h>
#include <WiFiMulti.h>
#include <WebServer.h>
#include <HTTPClient.h>
#include <WiFiClientSecure.h>
#include <Preferences.h>
#include <ArduinoJson.h>

WiFiMulti wifiMulti;
Preferences prefs;

// ---- Cloudflare Relay URL ----
const char* CLOUD_STATUS_URL =
        "https://drive-app-relay.webcam-cloud-server.workers.dev/status?source=esp32";

const unsigned long CLOUD_POLL_INTERVAL_MS = 1000;
const int CLOUD_HTTP_TIMEOUT_MS = 2500;

WebServer server(80);

// ---- Hardware Pins (Matched to your exact wiring) ----

// Six motor PWM pins (L298N ENA/ENB)
const int motorPins[6] = {4, 13, 14, 18, 19, 21};

// Shared L298N direction pins
const int MOTOR_IN_A = 22;
const int MOTOR_IN_B = 23;

// Passive Grove buzzer
const int buzzerPin = 25;

// LEDs
const int orangeLedPin = 32;
const int redLedPin = 33;

// Raspberry Pi UART
const int RX_PIN = 26;
const int TX_PIN = 27;

// ---- PWM Settings ----
const int MOTOR_PWM_FREQ = 1000;
const int MOTOR_PWM_RESOLUTION = 8;

const int BUZZER_PWM_FREQ = 2500;
const int BUZZER_PWM_RESOLUTION = 8;

// ---- Dynamic Alert Strength (Saved in NVS Flash) ----
int motorIntensity = 200; // 0 - 255
int buzzerVolume = 128;   // 0 - 255
int buzzerTone = 2500;    // 500 - 5000 Hz

// ---- Timing constants (milliseconds) ----
const unsigned long PULSE_ON_MS = 500;
const unsigned long PULSE_OFF_MS = 300;
const unsigned long FAILSAFE_TIMEOUT_MS = 5000;
const unsigned long WIFI_RETRY_MS = 5000;
const unsigned long TEST_DURATION_MS = 2500;
const unsigned int MAX_LINE_LEN = 120;

// ---- State ----
bool alertActive = false;
bool alertFromSerial = false;
bool lastCloudDrowsy = false;
bool lastCloudTest = false;
bool localTestActive = false;
unsigned long localTestUntil = 0;

bool pulseOn = false;
bool readyAnnounced = false;
bool wifiWasConnected = false;

unsigned long lastPulseChange = 0;
unsigned long lastCommandTime = 0;
unsigned long lastWifiRetry = 0;
unsigned long lastCloudPoll = 0;

String usbLine = "";
String piLine = "";

int clampInt(int val, int minVal, int maxVal) {
  if (val < minVal) return minVal;
  if (val > maxVal) return maxVal;
  return val;
}

void saveConfigToFlash() {
  prefs.begin("drive_cfg", false);
  prefs.putInt("motor", motorIntensity);
  prefs.putInt("buzVol", buzzerVolume);
  prefs.putInt("buzTone", buzzerTone);
  prefs.end();
}

void loadConfigFromFlash() {
  prefs.begin("drive_cfg", true);
  motorIntensity = clampInt(prefs.getInt("motor", 200), 0, 255);
  buzzerVolume = clampInt(prefs.getInt("buzVol", 128), 0, 255);
  buzzerTone = clampInt(prefs.getInt("buzTone", 2500), 500, 5000);
  prefs.end();
}

// ---------- Hardware Control ----------

void setOutputs(bool on) {
  // Ensure L298N forward direction is active
  digitalWrite(MOTOR_IN_A, HIGH);
  digitalWrite(MOTOR_IN_B, LOW);

  // Control all six motors together via PWM
  for (int i = 0; i < 6; i++) {
    ledcWrite(motorPins[i], on ? motorIntensity : 0);
  }

  // Passive Grove buzzer (GPIO 25)
  if (on && buzzerVolume > 0) {
    ledcChangeFrequency(buzzerPin, buzzerTone, BUZZER_PWM_RESOLUTION);
    int duty = map(buzzerVolume, 1, 255, 16, 128);
    ledcWrite(buzzerPin, duty);
  } else {
    ledcWrite(buzzerPin, 0);
  }
}

// ---------- LED Control ----------

void setLEDs(bool on) {
  digitalWrite(orangeLedPin, LOW);
  digitalWrite(redLedPin, on ? HIGH : LOW);
}

// ---------- Communication ----------

void broadcast(const String &msg) {
  Serial.println(msg);
  Serial2.println(msg);
}

// ---------- Alert Control ----------

void startAlert(bool fromSerial) {
  if (fromSerial) {
    lastCommandTime = millis();
  }

  alertFromSerial = fromSerial;

  if (!alertActive) {
    alertActive = true;
    pulseOn = true;
    lastPulseChange = millis();

    setOutputs(true);
    setLEDs(true);

    broadcast("ALERT_ON");
  }
}

void stopAlert() {
  if (alertActive) {
    alertActive = false;
    pulseOn = false;

    if (!localTestActive && !lastCloudTest) {
      setOutputs(false);
      setLEDs(false);
    }

    broadcast("ALERT_OFF");
  } else if (!localTestActive && !lastCloudTest) {
    setOutputs(false);
    setLEDs(false);
  }
}

void failSafeStop(const char *reason) {
  alertActive = false;
  pulseOn = false;

  if (!localTestActive && !lastCloudTest) {
    setOutputs(false);
    setLEDs(false);
  }

  broadcast("ALERT_OFF");
  broadcast(reason);
}

void triggerLocalTest() {
  localTestActive = true;
  localTestUntil = millis() + TEST_DURATION_MS;
  setOutputs(true);
  setLEDs(true);
  Serial.printf("--> TEST_ALERT_ON (2.5s | motor=%d, buzVol=%d, buzTone=%dHz)\n",
                motorIntensity, buzzerVolume, buzzerTone);
}

// ---------- Local HTTP ----------

void sendJson(int code, const String &body) {
  server.sendHeader("Access-Control-Allow-Origin", "*");
  server.sendHeader("Access-Control-Allow-Methods", "GET, POST, PUT, OPTIONS");
  server.sendHeader("Access-Control-Allow-Headers", "Content-Type");
  server.sendHeader("Cache-Control", "no-store");
  server.send(code, "application/json", body);
}

String buildStatusJson() {
  JsonDocument doc;
  doc["esp32"] = "CONNECTED";
  doc["esp32Connected"] = true;
  doc["alert"] = alertActive || localTestActive || lastCloudTest;
  doc["alertActive"] = alertActive || localTestActive || lastCloudTest;
  doc["motorIntensity"] = motorIntensity;
  doc["buzzerVolume"] = buzzerVolume;
  doc["buzzerTone"] = buzzerTone;
  doc["rssi"] = WiFi.RSSI();
  doc["uptime_s"] = millis() / 1000;
  String out;
  serializeJson(doc, out);
  return out;
}

void handleOptions() {
  sendJson(204, "");
}

void handleRoot() {
  server.sendHeader("Access-Control-Allow-Origin", "*");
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

void handleApiTest() {
  Serial.println("--> HTTP /test");
  triggerLocalTest();
  sendJson(200, buildStatusJson());
}

void handleApiConfig() {
  if (!server.hasArg("plain")) {
    sendJson(400, "{\"status\":\"error\",\"message\":\"Missing JSON body\"}");
    return;
  }

  JsonDocument doc;
  DeserializationError err = deserializeJson(doc, server.arg("plain"));
  if (err) {
    sendJson(400, "{\"status\":\"error\",\"message\":\"Invalid JSON\"}");
    return;
  }

  bool changed = false;
  if (doc["motorIntensity"].is<int>()) {
    int v = clampInt(doc["motorIntensity"].as<int>(), 0, 255);
    if (v != motorIntensity) { motorIntensity = v; changed = true; }
  }
  if (doc["buzzerVolume"].is<int>()) {
    int v = clampInt(doc["buzzerVolume"].as<int>(), 0, 255);
    if (v != buzzerVolume) { buzzerVolume = v; changed = true; }
  }
  if (doc["buzzerTone"].is<int>()) {
    int v = clampInt(doc["buzzerTone"].as<int>(), 500, 5000);
    if (v != buzzerTone) { buzzerTone = v; changed = true; }
  }

  if (changed) {
    saveConfigToFlash();
    Serial.printf("--> HTTP /config saved: motor=%d, buzVol=%d, buzTone=%dHz\n",
                  motorIntensity, buzzerVolume, buzzerTone);
    if ((alertActive && pulseOn) || localTestActive || lastCloudTest) {
      setOutputs(true);
    }
  }

  sendJson(200, buildStatusJson());
}

void handleApiStatus() {
  sendJson(200, buildStatusJson());
}

void handleNotFound() {
  if (server.method() == HTTP_OPTIONS) {
    sendJson(204, "");
    return;
  }
  sendJson(404, "{\"status\":\"error\",\"message\":\"Not found\"}");
}

// ---------- Cloudflare Relay Poll ----------

void pollCloudflareRelay() {
  if (WiFi.status() != WL_CONNECTED) return;

  WiFiClientSecure client;
  client.setInsecure();

  HTTPClient http;
  http.setConnectTimeout(CLOUD_HTTP_TIMEOUT_MS);
  http.setTimeout(CLOUD_HTTP_TIMEOUT_MS);

  if (http.begin(client, CLOUD_STATUS_URL)) {
    int httpCode = http.GET();

    if (httpCode == 200) {
      String payload = http.getString();
      JsonDocument doc;
      DeserializationError err = deserializeJson(doc, payload);

      if (!err) {
        // 1. Sync adjustable strength config from Cloudflare
        bool cfgChanged = false;
        if (doc["motorIntensity"].is<int>()) {
          int m = clampInt(doc["motorIntensity"].as<int>(), 0, 255);
          if (m != motorIntensity) { motorIntensity = m; cfgChanged = true; }
        }
        if (doc["buzzerVolume"].is<int>()) {
          int v = clampInt(doc["buzzerVolume"].as<int>(), 0, 255);
          if (v != buzzerVolume) { buzzerVolume = v; cfgChanged = true; }
        }
        if (doc["buzzerTone"].is<int>()) {
          int t = clampInt(doc["buzzerTone"].as<int>(), 500, 5000);
          if (t != buzzerTone) { buzzerTone = t; cfgChanged = true; }
        }

        if (cfgChanged) {
          saveConfigToFlash();
          Serial.printf("--> CLOUD SYNC config: motor=%d, buzVol=%d, buzTone=%dHz\n",
                        motorIntensity, buzzerVolume, buzzerTone);
          if ((alertActive && pulseOn) || localTestActive || lastCloudTest) {
            setOutputs(true);
          }
        }

        // 2. Sync drowsiness alert state
        bool cloudDrowsy = doc["drowsy"] | false;
        if (cloudDrowsy && !lastCloudDrowsy) {
          Serial.println("--> CLOUD RELAY: Drowsy = TRUE (Triggering alert)");
          startAlert(false);
        } else if (!cloudDrowsy && lastCloudDrowsy) {
          Serial.println("--> CLOUD RELAY: Drowsy = FALSE (Clearing alert)");
          stopAlert();
        }
        lastCloudDrowsy = cloudDrowsy;

        // 3. Sync 3-second testAlert pulse from Settings
        bool cloudTest = doc["testAlert"] | false;
        if (cloudTest && !lastCloudTest) {
          Serial.println("--> CLOUD RELAY: Test Alert = TRUE");
          setOutputs(true);
          setLEDs(true);
        } else if (!cloudTest && lastCloudTest) {
          Serial.println("--> CLOUD RELAY: Test Alert = FALSE");
          if (!alertActive && !localTestActive) {
            setOutputs(false);
            setLEDs(false);
          }
        }
        lastCloudTest = cloudTest;
      }
    }

    http.end();
  }
}

// ---------- Serial ----------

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
  } else if (cmd == "TEST_ALERT") {
    triggerLocalTest();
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

// ---------- Setup ----------

void setup() {
  Serial.begin(115200);
  delay(1000);

  Serial2.begin(115200, SERIAL_8N1, RX_PIN, TX_PIN);

  loadConfigFromFlash();

  // L298N direction pins
  pinMode(MOTOR_IN_A, OUTPUT);
  pinMode(MOTOR_IN_B, OUTPUT);

  // All motors rotate in the same direction
  digitalWrite(MOTOR_IN_A, HIGH);
  digitalWrite(MOTOR_IN_B, LOW);

  // Attach PWM to all six motor enable pins
  for (int i = 0; i < 6; i++) {
    ledcAttach(
            motorPins[i],
            MOTOR_PWM_FREQ,
            MOTOR_PWM_RESOLUTION
    );
    ledcWrite(motorPins[i], 0);
  }

  // Passive Grove buzzer PWM (GPIO 25)
  ledcAttach(
          buzzerPin,
          buzzerTone,
          BUZZER_PWM_RESOLUTION
  );
  ledcWrite(buzzerPin, 0);

  // LED setup
  pinMode(orangeLedPin, OUTPUT);
  pinMode(redLedPin, OUTPUT);

  digitalWrite(orangeLedPin, LOW);
  digitalWrite(redLedPin, LOW);

  // WiFi
  WiFi.mode(WIFI_STA);
  WiFi.setSleep(false);

  // Existing WiFiMulti networks
  wifiMulti.addAP("Dace", "Shin09666741206");
  wifiMulti.addAP("PiCam", "12345678");
  wifiMulti.addAP("Mosh", "09666741206");

  Serial.println("Scanning for available Wi-Fi networks...");
  wifiMulti.run();

  // HTTP routes (Local Wi-Fi + Settings Config & Test)
  server.on("/", handleRoot);
  server.on("/alert", handleApiAlert);
  server.on("/clear", handleApiClear);
  server.on("/status", handleApiStatus);
  server.on("/test", HTTP_GET, handleApiTest);
  server.on("/test", HTTP_POST, handleApiTest);
  server.on("/test", HTTP_OPTIONS, handleOptions);
  server.on("/config", HTTP_POST, handleApiConfig);
  server.on("/config", HTTP_PUT, handleApiConfig);
  server.on("/config", HTTP_OPTIONS, handleOptions);
  server.onNotFound(handleNotFound);

  server.begin();

  lastCommandTime = millis();

  broadcast("READY");

  Serial.printf("ESP32 alert controller ready (Motor PWM + Grove Buzzer GPIO25 + NVS: motor=%d, buzVol=%d, buzTone=%dHz).\n",
                motorIntensity, buzzerVolume, buzzerTone);
}

// ---------- Main Loop ----------

void loop() {
  server.handleClient();

  readPort(Serial, usbLine, true);
  readPort(Serial2, piLine, false);

  unsigned long now = millis();

  // WiFi reconnection
  if (WiFi.status() != WL_CONNECTED &&
      now - lastWifiRetry >= WIFI_RETRY_MS) {
    lastWifiRetry = now;
    wifiMulti.run();
  }

  bool connected = (WiFi.status() == WL_CONNECTED);

  if (connected && !wifiWasConnected) {
    Serial.print("Wi-Fi connected to: ");
    Serial.println(WiFi.SSID());

    Serial.print("Local IP: http://");
    Serial.println(WiFi.localIP());

    Serial.print("Polling Cloudflare Relay: ");
    Serial.println(CLOUD_STATUS_URL);
  } else if (!connected && wifiWasConnected) {
    Serial.println("Wi-Fi lost, scanning for another network...");
  }

  wifiWasConnected = connected;

  // Cloudflare polling
  if (connected &&
      now - lastCloudPoll >= CLOUD_POLL_INTERVAL_MS) {
    lastCloudPoll = now;
    pollCloudflareRelay();
  }

  // Stop local 2.5s test pulse when elapsed
  if (localTestActive && (long)(now - localTestUntil) >= 0) {
    localTestActive = false;
    if (!alertActive && !lastCloudTest) {
      setOutputs(false);
      setLEDs(false);
    }
    Serial.println("--> TEST_ALERT_OFF");
  }

  // Alert pulsing
  if (alertActive && !localTestActive && !lastCloudTest) {
    unsigned long interval = pulseOn ? PULSE_ON_MS : PULSE_OFF_MS;

    if (now - lastPulseChange >= interval) {
      lastPulseChange = now;
      pulseOn = !pulseOn;

      setOutputs(pulseOn);
      setLEDs(pulseOn);
    }

    // Existing serial failsafe
    if (alertFromSerial &&
        now - lastCommandTime >= FAILSAFE_TIMEOUT_MS) {
      failSafeStop("FAILSAFE_TIMEOUT");
    }
  }
}