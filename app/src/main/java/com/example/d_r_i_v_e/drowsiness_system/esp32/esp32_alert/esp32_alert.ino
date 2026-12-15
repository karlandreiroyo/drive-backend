/*
- ESP32 Drowsiness Alert Controller
- Safe Factory Defaults on Boot + Brownout Protection + Local HTTP + Cloudflare Relay + WiFiMulti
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

// Persistent na TLS client: iwas handshake sa bawat poll (mabagal at nagba-block sa web server)
WiFiClientSecure cloudClient;
HTTPClient cloudHttp;

// ---- Hardware Pins ----
const int motorPins[6] = {4, 13, 14, 18, 19, 21};
const int MOTOR_IN_A = 22;
const int MOTOR_IN_B = 23;
const int buzzerPin = 25;
const int orangeLedPin = 32;
const int redLedPin = 33;
const int RX_PIN = 26;
const int TX_PIN = 27;

// ---- PWM Settings ----
const int MOTOR_PWM_FREQ = 1000;
const int MOTOR_PWM_RESOLUTION = 8;

// ---- Safe Factory Default Settings ----
const int DEFAULT_MOTOR_INTENSITY = 200; // ~78% safe default (prevents brownout)
const int DEFAULT_BUZZER_VOLUME = 128;   // 50% default
const int DEFAULT_BUZZER_TONE = 2500;    // 2500 Hz default
const int MAX_SAFE_MOTOR_PWM = 210;      // Hard cap to avoid ESP32 brownout reset

int motorIntensity = DEFAULT_MOTOR_INTENSITY;
int buzzerVolume = DEFAULT_BUZZER_VOLUME;
int buzzerTone = DEFAULT_BUZZER_TONE;

// ---- Timing constants (milliseconds) ----
const unsigned long PULSE_ON_MS = 500;
const unsigned long PULSE_OFF_MS = 300;
const unsigned long FAILSAFE_TIMEOUT_MS = 5000;
// BINAGO: dating 6000. Sukat sa aktibong board: ang HTTPS poll ay tumatagal ng
// 2-4s at may nakitang 11s at 30s na agwat (ang default TLS handshake allowance
// ng core ay 120s, kaya nakadagdag ng setHandshakeTimeout(5) sa ibaba). Ang 6s
// window ay pumapatay sa ALERT_ON bago pa ang susunod na poll -> ALERT_ON /
// CLOUD STALE / ALERT_OFF na paulit-ulit. Ang 15s ay sapat na buffer sa jitter
// habang pinapatay pa rin ang alert kapag talagang wala nang drowsy=TRUE.
const unsigned long CLOUD_STALE_TIMEOUT_MS = 15000;
const unsigned long BOOT_GRACE_MS = 3000;
const unsigned long WIFI_RETRY_MS = 5000;
const unsigned long TEST_DURATION_MS = 2500;
const unsigned int MAX_LINE_LEN = 120;

// ---- State ----
bool alertActive = false;
bool alertFromSerial = false;
bool alertFromCloud = false;   // BAGO: alam natin kung galing sa cloud ang kasalukuyang alert
bool lastCloudDrowsy = false;
bool lastCloudTest = false;
bool localTestActive = false;
unsigned long localTestUntil = 0;
unsigned long lastCloudAlertSeenAt = 0;

bool pulseOn = false;
bool readyAnnounced = false;
bool wifiWasConnected = false;

unsigned long bootFinishedAt = 0;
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

void resetToSafeDefaults() {
  motorIntensity = DEFAULT_MOTOR_INTENSITY;
  buzzerVolume = DEFAULT_BUZZER_VOLUME;
  buzzerTone = DEFAULT_BUZZER_TONE;

  prefs.begin("drive_cfg", false);
  prefs.clear();
  prefs.putInt("motor", motorIntensity);
  prefs.putInt("buzVol", buzzerVolume);
  prefs.putInt("buzTone", buzzerTone);
  prefs.end();
}

void saveConfigToFlash() {
  prefs.begin("drive_cfg", false);
  prefs.putInt("motor", motorIntensity);
  prefs.putInt("buzVol", buzzerVolume);
  prefs.putInt("buzTone", buzzerTone);
  prefs.end();
}

// ---------- Hardware Control ----------

void setOutputs(bool on) {
  digitalWrite(MOTOR_IN_A, HIGH);
  digitalWrite(MOTOR_IN_B, LOW);

  int safeMotorPwm = clampInt(motorIntensity, 0, MAX_SAFE_MOTOR_PWM);

  for (int i = 0; i < 6; i++) {
    ledcWrite(motorPins[i], on ? safeMotorPwm : 0);
  }

  if (on && buzzerVolume > 0) {
    tone(buzzerPin, buzzerTone);
  } else {
    noTone(buzzerPin);
  }
}

void setLEDs(bool on) {
  digitalWrite(orangeLedPin, LOW);
  digitalWrite(redLedPin, on ? HIGH : LOW);
}

void broadcast(const String &msg) {
  Serial.println(msg);
  Serial2.println(msg);
}

// ---------- Alert Control ----------

void startAlert(bool fromSerial) {
  if (millis() < bootFinishedAt) {
    return;
  }

  if (fromSerial) {
    lastCommandTime = millis();
  }
  alertFromSerial = fromSerial;
  alertFromCloud = false; // ang cloud poll ang magse-set nito pagkatapos tumawag dito

  if (!alertActive) {
    alertActive = true;
    pulseOn = true;
    lastPulseChange = millis();

    setOutputs(true);
    setLEDs(true);
    Serial.printf("--> startAlert (source=%s)\n", fromSerial ? "SERIAL" : "HTTP/CLOUD");
    broadcast("ALERT_ON");
  }
}

void stopAlert() {
  alertActive = false;
  alertFromCloud = false;
  pulseOn = false;
  lastCloudDrowsy = false;
  lastCloudTest = false;
  localTestActive = false;

  setOutputs(false);
  setLEDs(false);
  broadcast("ALERT_OFF");
}

void failSafeStop(const char *reason) {
  alertActive = false;
  alertFromCloud = false;
  pulseOn = false;
  lastCloudDrowsy = false;
  lastCloudTest = false;

  if (!localTestActive) {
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

void handleApiReset() {
  resetToSafeDefaults();
  Serial.println("--> HTTP /reset: Restored factory defaults (200 / 128 / 2500Hz)");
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
    int v = clampInt(doc["motorIntensity"].as<int>(), 0, MAX_SAFE_MOTOR_PWM);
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
  if (WiFi.status() != WL_CONNECTED || millis() < bootFinishedAt) return;

  cloudClient.setInsecure();
  // BINAGO: ang default ng core (NetworkClientSecure.cpp:41) ay 120,000 ms bawat
  // TLS handshake, at blocking ang handshake na iyan sa loob ng loop(). Kaya
  // 3-30 segundo ang nakikita sa pagitan ng polls sa halip na 1s — at ang 6s
  // stale window ay pumapatay sa ALERT_ON bago pa ang susunod na poll.
  // (Ang argument ay SEGUNDO: i-multiply ng 1000 sa loob ng setHandshakeTimeout.)
  cloudClient.setHandshakeTimeout(5);
  HTTPClient &http = cloudHttp;
  http.setReuse(true);
  http.setConnectTimeout(CLOUD_HTTP_TIMEOUT_MS);
  http.setTimeout(CLOUD_HTTP_TIMEOUT_MS);

  if (http.begin(cloudClient, CLOUD_STATUS_URL)) {
    int httpCode = http.GET();

    if (httpCode == 200) {
      String payload = http.getString();
      JsonDocument doc;
      DeserializationError err = deserializeJson(doc, payload);

      if (!err) {
        bool cfgChanged = false;
        if (doc["motorIntensity"].is<int>()) {
          int m = clampInt(doc["motorIntensity"].as<int>(), 0, MAX_SAFE_MOTOR_PWM);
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
        }

        bool cloudDrowsy = doc["drowsy"] | false;
        if (cloudDrowsy) {
          // BINAGO: ang lastCloudAlertSeenAt ay naire-refresh dati lang sa
          // rising edge, at ang startAlert ay tumatawag lang kung
          // !lastCloudDrowsy. Kaya kapag naputol ang alert (stale timeout o
          // failsafe) habang drowsy=TRUE pa rin sa relay, nanatiling tahimik ang
          // hardware hanggang sa mag-toggle ang flag ng app. Ngayon: BAWAT poll
          // na drowsy=true ay nagre-refresh at nagre-assert ng alert.
          lastCloudAlertSeenAt = millis();
          if (!lastCloudDrowsy) {
            Serial.println("--> CLOUD RELAY: Drowsy = TRUE (Triggering alert)");
          }
          if (!alertActive) {
            startAlert(false);
            alertFromCloud = true; // BAGO: markahan na galing sa cloud
          } else {
            // Habang drowsy=true, ang cloud ang may-ari ng alert: tanggalin ang
            // serial failsafe marker para hindi ito mapatay ng FAILSAFE_TIMEOUT
            // sa pagitan ng dalawang poll.
            alertFromSerial = false;
            alertFromCloud = true;
          }
        } else if (lastCloudDrowsy) {
          Serial.println("--> CLOUD RELAY: Drowsy = FALSE (Clearing alert)");
          stopAlert();
        }
        lastCloudDrowsy = cloudDrowsy;

        bool cloudTest = doc["testAlert"] | false;
        if (cloudTest) {
          lastCloudAlertSeenAt = millis();
          if (!lastCloudTest) {
            Serial.println("--> CLOUD RELAY: Test Alert = TRUE");
            // BINAGO: dating setOutputs(true) lang, kaya sa bawat poll na
            // testAlert=false (ang relay flag ay 2.5s lang ang buhay) agad
            // namatay ang vibration. Ang triggerLocalTest ay self-latching:
            // isang pagkakita lang sa flag sapat na para buo ang 2.5s.
            triggerLocalTest();
          }
        } else if (lastCloudTest) {
          Serial.println("--> CLOUD RELAY: Test Alert = FALSE");
          if (!alertActive && !localTestActive) {
            setOutputs(false);
            setLEDs(false);
          }
        }
        lastCloudTest = cloudTest;
      }
    } else {
      Serial.printf("--> CLOUD RELAY: HTTP %d\n", httpCode);
      if (httpCode <= 0) cloudClient.stop(); // sira ang koneksyon: mag-reconnect sa susunod na poll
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
  } else if (cmd == "RESET_DEFAULTS") {
    resetToSafeDefaults();
    Serial.println("Factory defaults restored (200 / 128 / 2500Hz).");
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

  // Always start with safe factory defaults (200 / 128 / 2500Hz)
  resetToSafeDefaults();

  pinMode(MOTOR_IN_A, OUTPUT);
  pinMode(MOTOR_IN_B, OUTPUT);
  digitalWrite(MOTOR_IN_A, HIGH);
  digitalWrite(MOTOR_IN_B, LOW);

  for (int i = 0; i < 6; i++) {
    ledcAttach(motorPins[i], MOTOR_PWM_FREQ, MOTOR_PWM_RESOLUTION);
    ledcWrite(motorPins[i], 0);
  }

  pinMode(buzzerPin, OUTPUT);
  noTone(buzzerPin);

  pinMode(orangeLedPin, OUTPUT);
  pinMode(redLedPin, OUTPUT);
  digitalWrite(orangeLedPin, LOW);
  digitalWrite(redLedPin, LOW);

  WiFi.mode(WIFI_STA);
  WiFi.setSleep(false);

  // PALITAN ng sarili mong Wi-Fi credentials
  wifiMulti.addAP("YOUR_WIFI_1", "YOUR_PASSWORD_1");
  wifiMulti.addAP("YOUR_WIFI_2", "YOUR_PASSWORD_2");
  wifiMulti.addAP("YOUR_WIFI_3", "YOUR_PASSWORD_3");

  Serial.println("Scanning for available Wi-Fi networks...");

  // DIAGNOSTIC (tanggalin na lang kapag okay na ang koneksyon):
  // IPakita ang lahat ng network na TALAGANG nakikita ng board, kasama ang
  // channel. Kung walang lumabas, malaki ang tsansang 5 GHz ang hotspot ng
  // phone at 2.4 GHz lang ang classic ESP32.
  int16_t foundNetworks = WiFi.scanNetworks();
  if (foundNetworks == 0) {
    Serial.println("  SCAN RESULT: walang nakitang network (5GHz hotspot? hidden SSID?)");
  }
  for (int16_t i = 0; i < foundNetworks; i++) {
    Serial.printf("  [%d] ssid=\"%s\" ch=%d rssi=%d enc=%d\n",
                  i, WiFi.SSID(i).c_str(), WiFi.channel(i), WiFi.RSSI(i),
                  (int)WiFi.encryptionType(i));
  }

  wifiMulti.run();

  server.on("/", handleRoot);
  server.on("/alert", handleApiAlert);
  server.on("/clear", handleApiClear);
  server.on("/status", handleApiStatus);
  server.on("/reset", HTTP_GET, handleApiReset);
  server.on("/reset", HTTP_POST, handleApiReset);
  server.on("/test", HTTP_GET, handleApiTest);
  server.on("/test", HTTP_POST, handleApiTest);
  server.on("/test", HTTP_OPTIONS, handleOptions);
  server.on("/config", HTTP_POST, handleApiConfig);
  server.on("/config", HTTP_PUT, handleApiConfig);
  server.on("/config", HTTP_OPTIONS, handleOptions);
  server.onNotFound(handleNotFound);

  server.begin();

  bootFinishedAt = millis() + BOOT_GRACE_MS;
  lastCommandTime = millis();
  broadcast("READY");

  Serial.printf("ESP32 alert controller ready (Default safe settings: motor=%d, buzVol=%d, buzTone=%dHz).\n",
                motorIntensity, buzzerVolume, buzzerTone);
}

// ---------- Main Loop ----------

void loop() {
  server.handleClient();

  readPort(Serial, usbLine, true);
  readPort(Serial2, piLine, false);

  unsigned long now = millis();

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

  if (connected &&
      now >= bootFinishedAt &&
      now - lastCloudPoll >= CLOUD_POLL_INTERVAL_MS) {
    lastCloudPoll = now;
    pollCloudflareRelay();
  }

  if (localTestActive && (long)(now - localTestUntil) >= 0) {
    localTestActive = false;
    if (!alertActive && !lastCloudTest) {
      setOutputs(false);
      setLEDs(false);
    }
    Serial.println("--> TEST_ALERT_OFF");
  }

  // BINAGO: ang stale-cloud timeout ay para lang sa alert na GALING SA CLOUD.
  // Dati, ang lumang lastCloudAlertSeenAt ay nagpapahinto agad sa mga bagong
  // alert mula sa local HTTP (/alert), kaya biglang tumatahimik ang hardware.
  bool cloudDriven = (alertActive && alertFromCloud) || lastCloudTest;
  if (cloudDriven && !localTestActive &&
      lastCloudAlertSeenAt > 0 &&
      now - lastCloudAlertSeenAt >= CLOUD_STALE_TIMEOUT_MS) {
    Serial.println("--> CLOUD STALE: walang bagong cloud signal, stopping alert");
    stopAlert();
  }

  if (alertActive && !localTestActive && !lastCloudTest) {
    unsigned long interval = pulseOn ? PULSE_ON_MS : PULSE_OFF_MS;

    if (now - lastPulseChange >= interval) {
      lastPulseChange = now;
      pulseOn = !pulseOn;

      setOutputs(pulseOn);
      setLEDs(pulseOn);
    }

    if (alertFromSerial &&
        now - lastCommandTime >= FAILSAFE_TIMEOUT_MS) {
      failSafeStop("FAILSAFE_TIMEOUT");
    }
  }
}