"""Raspberry Pi drowsiness-detection node.

Pipeline:
    USB webcam (Logitech, MJPG, latest-frame thread) -> YOLO classification (best.pt)
        -> hysteresis debounce -> (optional) DROWSY_ALERT / CLEAR_ALERT over USB serial
        -> ESP32 drives buzzer + 6 vibration motors.

Who controls the ESP32 buzzer/motors?
    The mobile app now drives the ESP32 over Wi-Fi (GET /alert, GET /clear).
    To avoid the Pi and the app switching each other off, the Pi's serial
    alert commands are DISABLED by default. The Pi still runs detection,
    keeps the PING/PONG heartbeat, and reports status to the backend.
    To let the Pi drive the hardware again, set in config.py:
        PI_SENDS_ALERTS = True
    (and then stop the app from calling /alert and /clear).

Detection keeps running even if the ESP32 is unplugged; the serial link
auto-reconnects in the background (see serial_link.py). Press Q in the video
window (or Ctrl+C in the terminal) to exit. Camera and serial are always
released in the finally block.

Optional config.py settings (defaults used if missing):
    CAMERA_INDEX = 0     # /dev/video0
    CAMERA_FPS = 30
    INFER_IMGSZ = 224    # smaller input = faster inference on the Pi
"""

import threading
import time

import cv2
from ultralytics import YOLO

import config
from backend_link import BackendLink
from cloud_stream import CloudStream
from serial_link import SerialLink

# False (default): the app owns the ESP32 alert. True: the Pi sends DROWSY_ALERT / CLEAR_ALERT.
PI_SENDS_ALERTS = bool(getattr(config, "PI_SENDS_ALERTS", False))


class WebcamLatest:
    """Logitech/USB webcam that always returns the most recent frame.

    A background thread keeps reading, so slow inference never lets old
    frames pile up in the driver buffer (the main cause of seconds of lag).
    """

    def __init__(self, index=0, width=640, height=480, fps=30):
        self.cap = cv2.VideoCapture(index, cv2.CAP_V4L2)
        self.cap.set(cv2.CAP_PROP_FOURCC, cv2.VideoWriter_fourcc(*"MJPG"))  # lighter on USB than YUYV
        self.cap.set(cv2.CAP_PROP_FRAME_WIDTH, width)
        self.cap.set(cv2.CAP_PROP_FRAME_HEIGHT, height)
        self.cap.set(cv2.CAP_PROP_FPS, fps)
        self.cap.set(cv2.CAP_PROP_BUFFERSIZE, 1)  # do not queue old frames
        if not self.cap.isOpened():
            raise RuntimeError(f"Cannot open webcam at index {index}")
        self._frame = None
        self._lock = threading.Lock()
        self._running = True
        self._thread = threading.Thread(target=self._loop, daemon=True)
        self._thread.start()

    def _loop(self):
        while self._running:
            ok, frame = self.cap.read()
            if ok:
                with self._lock:
                    self._frame = frame
            else:
                time.sleep(0.01)

    def read(self):
        with self._lock:
            return None if self._frame is None else self._frame.copy()

    def stop(self):
        self._running = False
        self._thread.join(timeout=1)
        self.cap.release()


def draw_line(frame, text, row, color):
    """Draw one overlay row; row 0 is the top line."""
    cv2.putText(
        frame, text, (20, 40 + row * 35),
        cv2.FONT_HERSHEY_SIMPLEX, 0.8, color, 2, cv2.LINE_AA,
    )


def main():
    link = None
    backend = None
    cam = None
    stream = None
    frame_count = 0

    try:
        # --- Serial link (background thread, auto-reconnect, PING/PONG) ---
        print(f"Starting serial link to ESP32 on {config.SERIAL_PORT} @ {config.SERIAL_BAUD}...")
        print(
            "Pi serial alerts: "
            + ("ENABLED (Pi controls buzzer/motors)" if PI_SENDS_ALERTS
               else "DISABLED (the mobile app controls buzzer/motors over Wi-Fi)")
        )
        link = SerialLink(
            config.SERIAL_PORT,
            config.SERIAL_BAUD,
            timeout=config.SERIAL_TIMEOUT,
            write_timeout=config.SERIAL_WRITE_TIMEOUT,
            reconnect_delay=config.SERIAL_RECONNECT_DELAY,
            boot_wait=config.SERIAL_BOOT_WAIT,
            ping_interval=config.PING_INTERVAL,
            pong_timeout=config.PONG_TIMEOUT,
            logger=lambda msg: print(f"[serial] {msg}"),
        )
        link.start()

        # --- Backend bridge (best-effort live status to the phone app) ---
        backend = BackendLink(
            config.BACKEND_BASE_URL,
            config.DEVICE_USER_ID,
            config.DEVICE_API_KEY,
            heartbeat_interval=config.HEARTBEAT_INTERVAL,
            timeout=config.BACKEND_TIMEOUT,
            logger=lambda msg: print(f"[backend] {msg}"),
        )
        backend.start()

        # --- YOLO classification model ---
        print(f"Loading model: {config.MODEL_PATH}")
        model = YOLO(config.MODEL_PATH)
        print(f"Trained class names: {model.names}")

        # --- USB webcam (Logitech) ---
        print("Initializing USB webcam...")
        cam = WebcamLatest(
            index=getattr(config, "CAMERA_INDEX", 0),
            width=config.CAMERA_WIDTH,
            height=config.CAMERA_HEIGHT,
            fps=getattr(config, "CAMERA_FPS", 30),
        )
        infer_size = getattr(config, "INFER_IMGSZ", 224)

        # --- Cloud video relay (the phone's live preview joins this room) ---
        if getattr(config, "CLOUD_STREAM_ENABLED", True):
            stream = CloudStream(
                config.CLOUD_STREAM_URL,
                fps=getattr(config, "CLOUD_STREAM_FPS", 10.0),
                jpeg_quality=getattr(config, "CLOUD_STREAM_JPEG_QUALITY", 70),
                scale=getattr(config, "CLOUD_STREAM_SCALE", 1.0),
                logger=lambda msg: print(f"[stream] {msg}"),
            )
            stream.start()
        else:
            print("Cloud video streaming disabled (CLOUD_STREAM_ENABLED=0).")

        print("Live detection started. Press Q in the video window to exit.")

        drowsy_streak = 0
        clear_streak = 0
        alert_active = False
        last_status = "READY"
        last_warn = 0.0
        warned_no_probs = False
        prev_handshake = False

        while True:
            frame_bgr = cam.read()
            if frame_bgr is None:  # first frame not ready yet
                time.sleep(0.01)
                continue
            frame_count += 1
            if stream is not None:
                stream.publish(frame_bgr)  # pre-overlay copy; never blocks inference

            # --- Inference (classification: top-1 class + confidence) ---
            results = model(frame_bgr, verbose=False, imgsz=infer_size)
            probs = results[0].probs
            if probs is None:
                if not warned_no_probs:
                    print(
                        "ERROR: model output has no classification 'probs'. "
                        "best.pt must be a YOLO *classification* model, not detection."
                    )
                    warned_no_probs = True
                class_name, confidence, is_drowsy = "unknown", 0.0, False
            else:
                top_id = int(probs.top1)
                class_name = results[0].names[top_id]
                confidence = float(probs.top1conf.item())
                is_drowsy = (
                    class_name.lower() in config.DROWSY_CLASSES
                    and confidence >= config.CONFIDENCE_THRESHOLD
                )

            # --- Hysteresis debounce (anti-flicker) ---
            if is_drowsy:
                drowsy_streak += 1
                clear_streak = 0
            else:
                clear_streak += 1
                drowsy_streak = 0

            if not alert_active and drowsy_streak >= config.DROWSY_FRAME_COUNT:
                alert_active = True
                if PI_SENDS_ALERTS:
                    link.send("DROWSY_ALERT")
                    print("--> Sent: DROWSY_ALERT")
                else:
                    print("--> Drowsy detected (Pi serial alert disabled; app controls the ESP32)")
            elif alert_active and clear_streak >= config.CLEAR_FRAME_COUNT:
                alert_active = False
                if PI_SENDS_ALERTS:
                    link.send("CLEAR_ALERT")
                    print("--> Sent: CLEAR_ALERT")
                else:
                    print("--> Driver recovered (Pi serial alert disabled; app controls the ESP32)")

            # --- Drain ESP32 status messages (READY / ALERT_ON / ALERT_OFF) ---
            for message in link.update():
                last_status = message
                print(f"ESP32 says: {message}")

            # --- Handshake state + rate-limited disconnect warning ---
            connected = link.handshake_ok
            now = time.monotonic()
            if not connected:
                if now - last_warn >= config.DISCONNECT_WARN_INTERVAL:
                    last_warn = now
                    print("WARNING: ESP32 DISCONNECTED (no PONG). Detection continues; check USB.")
            else:
                last_warn = 0.0

            # Re-assert the alert whenever the handshake comes back up (only when the
            # Pi owns the alert). Opening the port resets most ESP32 boards (DTR/RTS),
            # wiping the latched alert; without this, a reconnect mid-drowsiness would
            # leave the driver with no buzzer/motors even though alert_active is True.
            # When the app owns the alert we must NOT send CLEAR_ALERT here, or we
            # would switch off an alert the app just started.
            if PI_SENDS_ALERTS and connected and not prev_handshake:
                link.send("DROWSY_ALERT" if alert_active else "CLEAR_ALERT")
            prev_handshake = connected

            # Report live status to the backend (no-op when the bridge is disabled).
            backend.set_state(connected, alert_active, class_name, confidence)

            # --- Video overlay ---
            state_color = (0, 0, 255) if is_drowsy else (0, 255, 0)
            draw_line(frame_bgr, f"Status: {class_name} ({confidence:.2f})", 0, state_color)
            draw_line(
                frame_bgr,
                f"Alert: {'ON' if alert_active else 'OFF'}"
                f"{'' if PI_SENDS_ALERTS else ' [app-controlled]'}  "
                f"(drowsy {drowsy_streak}/{config.DROWSY_FRAME_COUNT})",
                1, (0, 0, 255) if alert_active else (0, 255, 0),
            )
            draw_line(
                frame_bgr,
                "ESP32: CONNECTED" if connected else "ESP32: DISCONNECTED",
                2, (0, 255, 0) if connected else (0, 0, 255),
            )
            draw_line(frame_bgr, f"ESP32 status: {last_status}", 3, (255, 255, 255))

            cv2.imshow(config.WINDOW_NAME, frame_bgr)
            if cv2.waitKey(1) & 0xFF == ord("q"):
                break

    except KeyboardInterrupt:
        print("\nInterrupted by user.")
    except FileNotFoundError as exc:
        print(
            "ERROR: model weights not found. Place best.pt in raspberry_pi/models/. "
            f"Details: {exc}"
        )
    except Exception as exc:  # noqa: BLE001 - top-level guard so resources always release
        print(f"ERROR: {exc}")
    finally:
        # Best-effort: if the Pi owns the alert, tell the ESP32 to stop and give the
        # worker a moment to flush. If the app owns it, send nothing (a CLEAR_ALERT
        # here could switch off an alert the app started). Then close everything.
        if link is not None:
            if PI_SENDS_ALERTS:
                try:
                    link.send("CLEAR_ALERT")
                    time.sleep(0.2)
                except Exception:  # noqa: BLE001
                    pass
            link.stop()
        if backend is not None:
            backend.stop()
        if stream is not None:
            try:
                stream.stop()
            except Exception:  # noqa: BLE001
                pass
        if cam is not None:
            try:
                cam.stop()
            except Exception:  # noqa: BLE001
                pass
        cv2.destroyAllWindows()
        print(f"Frames processed: {frame_count}")


if __name__ == "__main__":
    main()