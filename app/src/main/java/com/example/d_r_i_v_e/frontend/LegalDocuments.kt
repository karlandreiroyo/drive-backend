package com.example.d_r_i_v_e.frontend

data class FaqItem(
    val question: String,
    val answer: String
)

val PRIVACY_POLICY_TEXT = """
Privacy Policy for D.R.I.V.E. (Drowsiness Recognition and In-Vehicle Vigilance Ecosystem)
Effective Date: December 14, 2026

1. Overview and Privacy-by-Design Commitment

D.R.I.V.E. is an edge-computing driver vigilance and drowsiness detection system designed to protect enclosed four-wheel vehicle operators in Metro Manila while strictly safeguarding personal privacy. In compliance with the Philippine Data Privacy Act of 2012 (Republic Act No. 10173), this Privacy Policy explains how data is processed, stored, and protected across the D.R.I.V.E. hardware unit (Raspberry Pi and ESP32 alert module), Android mobile application, and cloud backend.

2. Data We Process and Edge-Based Video Handling

Account and profile data: When you sign up, D.R.I.V.E. stores your full name, email address, Philippine mobile number, hashed password, vehicle type, plate number, and emergency contact name and number in your user profile.

Real-time camera processing (no video archive): The in-vehicle Raspberry Pi and IR-CUT camera capture live frames to classify drowsiness on-device using a local YOLO model. When you use in-app monitoring, the Android app may also compute on-device face metrics such as eye-closure, blink rate, yawning, and head pose. Frames are analyzed in real time and are not saved as photos or video files in trip history or cloud databases. A live preview may appear on your paired Android app during an active session, including over a session relay used only for that live view. D.R.I.V.E. does not keep a facial-image or video recording archive.

Alert settings: Buzzer volume, vibration intensity, and related alert-threshold settings you adjust in the app are used to configure how interventions feel. They are not treated as biometric templates.

Trip and fatigue event logs: When a drowsiness or related safety event is recorded, the system stores non-visual telemetry such as timestamps, incident type, confidence, and trip labels in a local-first database on the phone, then synchronizes those records to the D.R.I.V.E. backend and Supabase when connectivity is available. D.R.I.V.E. does not currently collect GPS coordinates as part of these logs.

Emergency notifications: If you provide an emergency contact, D.R.I.V.E. stores their Philippine mobile number (09 or +63) to send automated safety SMS. When an incident is synced, SMS may be sent through Semaphore (using a registered sender name such as DRIVEAlert) to your number and your emergency contact. Alert emails may also be sent to your account email. If the hardware or app is offline, the phone may send a cellular SMS fallback to those same numbers when SMS permission is granted.

Support reports: If you submit Help & Support reports, the subject and description are stored so the development team can respond.

3. Purpose of Data Collection

Collected telemetry and account details are used exclusively to:

• Create and secure your account, including email or SMS verification codes.
• Deliver real-time auditory, voice, and seat-embedded haptic interventions to help prevent microsleep collisions.
• Maintain personal trip histories and fatigue event logs in your Android dashboard.
• Trigger automated SMS and email safety alerts during recorded drowsiness or related safety incidents.
• Review support tickets and, in anonymized or aggregate form, evaluate detection accuracy and system reliability for academic research.

4. Data Security and Access

Detection and physical alerts on the hardware unit can run without an internet connection. Telemetry and account traffic between the Android app, backend, and cloud services is sent over HTTPS. Passwords are stored as bcrypt hashes, not as plain text.

Live camera preview is intended for the signed-in driver on the paired phone. The backend stores account, trip, detection, and support-report records; it does not store camera footage for administrative review. Support reports may be reviewed by the development team. D.R.I.V.E. does not sell your personal information.

Service providers used to operate the system include cloud hosting, Supabase, email delivery (Brevo), and SMS delivery (Semaphore). Information is shared with them only as needed to provide those services, with your emergency contact for safety alerts, or when required by law.

5. User Rights and Data Retention

You may view and update your driver profile, emergency contact details, and historical trip logs in the D.R.I.V.E. mobile application. You may delete individual trip records from Trip History or Archive. To request access, correction, or permanent deletion of your account and associated telemetry, use Help & Support in the app.

6. Contact

For privacy questions, use Help & Support in the D.R.I.V.E. mobile application.
""".trim()

val TERMS_AND_CONDITIONS_TEXT = """
Terms and Conditions for D.R.I.V.E.
Effective Date: December 14, 2026

1. Acceptance of Terms

By creating an account, installing, configuring, or operating the D.R.I.V.E. hardware unit and companion software applications, you agree to be bound by these Terms and Conditions.

2. Intended Use and Safety Disclaimer

Driver assistance aid only: D.R.I.V.E. is a supplementary vigilance aid designed to detect behavioral signs of fatigue (such as prolonged eyelid closure and yawning) and rouse the driver through an auditory buzzer, in-app voice prompts, and seat-embedded vibration motors. It is not an autonomous driving system and does not replace attentive, responsible driving.

Duty to pull over: Upon receiving a drowsiness alert, you agree to safely pull over and rest. Relying on continuous hardware alerts to prolong driving while severely sleep-deprived is strictly prohibited.

False alerts: You acknowledge that lighting, eyewear, motion, or other environmental factors may occasionally trigger false alerts. You may stop or dismiss an active alert through the connected hardware or companion app when it is safe to do so.

3. Regulatory Compliance (LTO Standards)

Unobstructed line of sight: To comply with Land Transportation Office (LTO) visual obstruction and Anti-Distracted Driving regulations (Republic Act No. 10913), the IR-CUT camera module must be mounted compactly near the rearview mirror or dashboard cluster without blocking the windshield field of view.

Hands-free operation: All pre-drive setup, alert-intensity adjustments, and trip-log reviews on the Android mobile dashboard must be performed while the vehicle is safely parked.

4. Hardware Installation and Power Requirements

The D.R.I.V.E. unit is designed to draw continuous, regulated power from a standard 12V vehicle auxiliary supply. Users must ensure that seat-embedded vibration motors and wiring harnesses are securely routed so they do not interfere with seatbelts, airbags, or vehicle pedals.

5. Emergency Contact Consent

If you provide an emergency contact, you confirm you have permission to share that person's name and Philippine mobile number, and that they may receive automated safety SMS related to your recorded drowsiness or safety incidents.

6. Limitation of Liability

Developed as an academic capstone prototype for research and safety assistance, the developers of D.R.I.V.E. shall not be held liable for traffic collisions, personal injuries, property damage, or regulatory citations resulting from improper installation, hardware tampering, cellular or internet delays affecting SMS or email delivery, missed or false detections, or continued vehicle operation while fatigued.
""".trim()

val DRIVE_FAQ_ITEMS = listOf(
    FaqItem(
        question = "How does D.R.I.V.E. detect driver drowsiness?",
        answer = "D.R.I.V.E. uses a compact, dashboard- or mirror-adjacent IR CUT camera paired with a Raspberry Pi 5 running YOLOv8 computer vision to continuously track facial landmarks, Eye Aspect Ratio (EAR), prolonged eyelid closure, and yawning in real time."
    ),
    FaqItem(
        question = "Does the camera record or upload video of my face?",
        answer = "No. All video frames are processed locally inside the Raspberry Pi 5's volatile memory (RAM) and immediately discarded. D.R.I.V.E. never saves, records, or uploads facial photos or videos to local storage or external servers."
    ),
    FaqItem(
        question = "Will D.R.I.V.E. work accurately at night or if I wear eyeglasses?",
        answer = "Yes. The system utilizes an infrared-capable (IR CUT) camera sensor that automatically adapts to low-light cabin environments, maintaining accurate ocular tracking during night driving and when the driver wears prescription glasses."
    ),
    FaqItem(
        question = "How does the system alert me without distracting me or waking sleeping passengers?",
        answer = "D.R.I.V.E. uses a tiered, non-intrusive multi-sensory approach. Early signs of fatigue trigger a localized auditory chime or voice prompt, while prolonged eye closure—or silent-mode operation when driving with sleeping passengers—activates intense haptic feedback through seat-embedded vibration motors. You can also customize alert intensities in the companion app."
    ),
    FaqItem(
        question = "What happens if the system triggers a false alarm when I am just blinking normally?",
        answer = "D.R.I.V.E. uses multi-frame temporal tracking and pre-drive calibration to distinguish natural blinking from actual microsleep. If an environmental factor still causes a false trigger, you can press the physical dashboard-mounted override button to immediately cancel the alert."
    ),
    FaqItem(
        question = "Does D.R.I.V.E. require an active internet connection while driving?",
        answer = "No. Core drowsiness detection, hardware alerts, and local telemetry logging run completely offline on the embedded unit and communicate with the Android mobile app via local Bluetooth Low Energy (BLE). An internet connection is only needed later to sync trip logs to the cloud or dispatch optional emergency SMS alerts."
    ),
    FaqItem(
        question = "Is installing D.R.I.V.E. legal under LTO regulations?",
        answer = "Yes. The camera module is designed to be mounted compactly behind or near the rearview mirror or on top of the steering column cluster so it does not obstruct your windshield line of sight, operating completely hands-free in compliance with LTO visual obstruction and Anti-Distracted Driving rules."
    ),
    FaqItem(
        question = "How is the hardware powered, and do I need to charge it?",
        answer = "No charging is required. D.R.I.V.E. draws continuous, regulated power directly from your vehicle’s standard 12V auxiliary supply while the vehicle is in operation."
    )
)
