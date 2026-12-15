package com.example.d_r_i_v_e.frontend

import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Archive
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.HelpOutline
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.d_r_i_v_e.backend.Esp32Service
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@Composable
fun SettingsScreen(
    isHardwareConnected: Boolean = false,
    onLogoutClick: () -> Unit = {},
    onAccountProfileClick: () -> Unit = {},
    onCalibrateDeviceClick: () -> Unit = {},
    onConfigureBuzzerClick: () -> Unit = {},
    onArchiveClick: () -> Unit = {},
    onHelpSupportClick: () -> Unit = {},
    onTabDashboardClick: () -> Unit = {},
    onTabCameraClick: () -> Unit = {},
    onTabMapClick: () -> Unit = {},
    onTabSettingsClick: () -> Unit = {}
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var showLogoutDialog by remember { mutableStateOf(false) }
    var showEsp32Dialog by remember { mutableStateOf(false) }
    var esp32UrlInput by remember { mutableStateOf(Esp32Service.getBaseUrl(context)) }

    // Adjustable Buzzer & Vibration Strength states
    var showStrengthPanel by remember { mutableStateOf(true) }
    var motorIntensity by remember { mutableFloatStateOf(200f) }   // 0..255
    var buzzerVolume by remember { mutableFloatStateOf(128f) }     // 0..255
    var buzzerTone by remember { mutableFloatStateOf(2500f) }      // 500..5000 Hz
    var isSavingConfig by remember { mutableStateOf(false) }
    var isTestingAlert by remember { mutableStateOf(false) }
    var statusNote by remember { mutableStateOf<String?>(null) }

    // ---- SARILING POLLING NG ESP32 STATUS ----
    // Kada 2.5s. Nagre-restart agad kapag nagbago ang refreshTick (hal. pag nag-save ng URL).
    var refreshTick by remember { mutableIntStateOf(0) }
    var polledConnected by remember { mutableStateOf<Boolean?>(null) }

    LaunchedEffect(refreshTick) {
        while (true) {
            val s = Esp32Service.checkStatus()
            polledConnected = s.online && s.esp32Connected
            delay(2_500L)
        }
    }

    // Ang polled na value ang masusunod; ang galing sa parent ay fallback lang habang wala pang unang resulta
    val connected = polledConnected ?: isHardwareConnected

    // I-load ang saved strength tuwing nagiging connected
    LaunchedEffect(connected) {
        if (connected) {
            Esp32Service.getAlertStrength().onSuccess { cfg ->
                motorIntensity = cfg.motorIntensity.toFloat()
                buzzerVolume = cfg.buzzerVolume.toFloat()
                buzzerTone = cfg.buzzerTone.toFloat()
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.systemBars)
        ) {

            // Header row: Settings title only
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Settings",
                    color = Color.White,
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Bold
                )
            }

            // Scrollable content above anchored bottom navigation
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp)
            ) {

                // Hardware status card (tap to configure ESP32 URL)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(20.dp))
                        .background(if (connected) Color(0xFF0A2E1A) else Color(0xFF4A4A4C))
                        .then(
                            if (connected)
                                Modifier.border(1.dp, Color(0xFF4CD964), RoundedCornerShape(20.dp))
                            else
                                Modifier
                        )
                        .clickable {
                            esp32UrlInput = Esp32Service.getBaseUrl(context)
                            showEsp32Dialog = true
                        }
                        .padding(horizontal = 20.dp, vertical = 16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Filled.Wifi,
                        contentDescription = "Hardware status",
                        tint = if (connected) Color(0xFF4CD964) else Color.White.copy(alpha = 0.9f),
                        modifier = Modifier.size(40.dp)
                    )
                    Spacer(modifier = Modifier.width(16.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (connected) "ESP32 Connected" else "ESP32 Offline",
                            color = if (connected) Color(0xFF4CD964) else Color(0xFFFF6B6B),
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "Tap to configure IP / URL",
                            color = Color.White.copy(alpha = 0.6f),
                            fontSize = 12.sp
                        )
                    }
                }

                Spacer(modifier = Modifier.height(16.dp))

                // Menu items list + inline Buzzer & Vibration Strength + Test Panel
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color(0xFF2C2C2E))
                ) {
                    SettingsMenuItem(
                        icon = Icons.Filled.Person,
                        label = "Account & Profile",
                        onClick = onAccountProfileClick
                    )
                    SettingsMenuItem(
                        icon = Icons.Filled.CameraAlt,
                        label = "Calibrate Device",
                        onClick = onCalibrateDeviceClick
                    )

                    // Expandable Configure Buzzer & Vibration header
                    Column {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    showStrengthPanel = !showStrengthPanel
                                    onConfigureBuzzerClick()
                                }
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Tune,
                                contentDescription = "Configure Buzzer & Vibration",
                                tint = Color(0xFF4CD964),
                                modifier = Modifier.size(22.dp)
                            )
                            Spacer(modifier = Modifier.width(14.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Configure Buzzer & Vibration",
                                    color = Color.White,
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = "Adjust alert strength & test response",
                                    color = Color.White.copy(alpha = 0.55f),
                                    fontSize = 11.sp
                                )
                            }
                            Icon(
                                imageVector = if (showStrengthPanel) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                                contentDescription = null,
                                tint = Color.White.copy(alpha = 0.6f),
                                modifier = Modifier.size(22.dp)
                            )
                        }

                        AnimatedVisibility(visible = showStrengthPanel) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(Color(0xFF1C1C1E))
                                    .padding(horizontal = 16.dp, vertical = 14.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                if (!connected) {
                                    Text(
                                        text = "ESP32 is OFFLINE. Connect device to apply and test settings live.",
                                        color = Color(0xFFFF6B6B),
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Medium
                                    )
                                }

                                // 1. Vibration Motor Strength (0 - 255)
                                StrengthSliderItem(
                                    label = "Vibration Motor Strength",
                                    valueText = "${((motorIntensity / 255f) * 100).roundToInt()}% (${motorIntensity.roundToInt()}/255)",
                                    value = motorIntensity,
                                    valueRange = 0f..255f,
                                    enabled = connected && !isSavingConfig,
                                    onValueChange = { motorIntensity = it }
                                )

                                // 2. Buzzer Volume (0 - 255)
                                StrengthSliderItem(
                                    label = "Buzzer Volume",
                                    valueText = "${((buzzerVolume / 255f) * 100).roundToInt()}% (${buzzerVolume.roundToInt()}/255)",
                                    value = buzzerVolume,
                                    valueRange = 0f..255f,
                                    enabled = connected && !isSavingConfig,
                                    onValueChange = { buzzerVolume = it }
                                )

                                // 3. Buzzer Tone / Pitch (500 - 5000 Hz)
                                StrengthSliderItem(
                                    label = "Buzzer Tone",
                                    valueText = "${buzzerTone.roundToInt()} Hz",
                                    value = buzzerTone,
                                    valueRange = 500f..5000f,
                                    enabled = connected && !isSavingConfig,
                                    onValueChange = { buzzerTone = it }
                                )

                                if (statusNote != null) {
                                    Text(
                                        text = statusNote!!,
                                        color = Color(0xFF4CD964),
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Medium
                                    )
                                }

                                // Action Buttons: Apply / Save + Test Sound & Vibration
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    Button(
                                        onClick = {
                                            scope.launch {
                                                isSavingConfig = true
                                                statusNote = null
                                                val res = Esp32Service.saveAlertStrength(
                                                    motorIntensity = motorIntensity.roundToInt(),
                                                    buzzerVolume = buzzerVolume.roundToInt(),
                                                    buzzerTone = buzzerTone.roundToInt()
                                                )
                                                isSavingConfig = false
                                                res.onSuccess {
                                                    statusNote = "Applied to ESP32 (saved in flash)"
                                                    Toast.makeText(
                                                        context,
                                                        "Alert strength updated!",
                                                        Toast.LENGTH_SHORT
                                                    ).show()
                                                }.onFailure { err ->
                                                    Toast.makeText(
                                                        context,
                                                        "Failed to save: ${err.message}",
                                                        Toast.LENGTH_SHORT
                                                    ).show()
                                                }
                                            }
                                        },
                                        enabled = connected && !isSavingConfig,
                                        modifier = Modifier
                                            .weight(1f)
                                            .height(44.dp),
                                        shape = RoundedCornerShape(12.dp),
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = Color(0xFF0F0B94),
                                            disabledContainerColor = Color(0xFF3A3A3C)
                                        )
                                    ) {
                                        Text(
                                            text = if (isSavingConfig) "Saving…" else "Save Strength",
                                            color = Color.White,
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                    }

                                    OutlinedButton(
                                        onClick = {
                                            scope.launch {
                                                isTestingAlert = true
                                                statusNote = "Testing vibration & buzzer…"
                                                Toast.makeText(
                                                    context,
                                                    "Testing vibration & sound (2.5s)…",
                                                    Toast.LENGTH_SHORT
                                                ).show()
                                                // Save latest slider values first so the test uses current sliders
                                                Esp32Service.saveAlertStrength(
                                                    motorIntensity = motorIntensity.roundToInt(),
                                                    buzzerVolume = buzzerVolume.roundToInt(),
                                                    buzzerTone = buzzerTone.roundToInt()
                                                )
                                                // Cloud mode: naghihintay ng ~7s dahil ang
                                                // relay flag ay 2.5s lang ang buhay.
                                                val testRes = Esp32Service.triggerTestAlert()
                                                testRes.onFailure { err ->
                                                    statusNote = null
                                                    Toast.makeText(
                                                        context,
                                                        "Test failed: ${err.message}",
                                                        Toast.LENGTH_SHORT
                                                    ).show()
                                                }
                                                isTestingAlert = false
                                            }
                                        },
                                        enabled = connected && !isTestingAlert && !isSavingConfig,
                                        modifier = Modifier
                                            .weight(1f)
                                            .height(44.dp),
                                        shape = RoundedCornerShape(12.dp),
                                        colors = ButtonDefaults.outlinedButtonColors(
                                            contentColor = Color(0xFF4CD964),
                                            disabledContentColor = Color.Gray
                                        )
                                    ) {
                                        Icon(
                                            imageVector = Icons.Filled.NotificationsActive,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text(
                                            text = if (isTestingAlert) "Testing…" else "Test Alert",
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                    }
                                }
                            }
                        }

                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 52.dp)
                                .height(1.dp)
                                .background(Color.White.copy(alpha = 0.08f))
                        )
                    }

                    SettingsMenuItem(
                        icon = Icons.Filled.Archive,
                        label = "Archive",
                        onClick = onArchiveClick
                    )
                    SettingsMenuItem(
                        icon = Icons.Filled.HelpOutline,
                        label = "Help & Support",
                        onClick = onHelpSupportClick,
                        showDivider = false
                    )
                }

                Spacer(modifier = Modifier.height(16.dp))

                // Full-width Log out button
                Button(
                    onClick = { showLogoutDialog = true },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp),
                    shape = RoundedCornerShape(28.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFFD32F2F),
                        contentColor = Color.White
                    )
                ) {
                    Text(
                        text = "Log out",
                        color = Color.White,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }

                Spacer(modifier = Modifier.height(16.dp))
            }

            SharedBottomNav(
                selectedTab = "settings",
                onTabDashboardClick = onTabDashboardClick,
                onTabCameraClick = onTabCameraClick,
                onTabMapClick = onTabMapClick,
                onTabSettingsClick = onTabSettingsClick
            )
        }

        // Logout confirmation dialog
        if (showLogoutDialog) {
            ConfirmationDialog(
                title = "Logging out?",
                confirmLabel = "Log out",
                showWarningIcon = false,
                onConfirm = {
                    showLogoutDialog = false
                    onLogoutClick()
                },
                onDismiss = { showLogoutDialog = false }
            )
        }

        // ESP32 URL configuration dialog
        if (showEsp32Dialog) {
            AlertDialog(
                onDismissRequest = { showEsp32Dialog = false },
                title = {
                    Text(text = "ESP32 URL", color = Color.White, fontWeight = FontWeight.Bold)
                },
                text = {
                    OutlinedTextField(
                        value = esp32UrlInput,
                        onValueChange = { esp32UrlInput = it },
                        label = { Text("Base URL", color = Color.White.copy(alpha = 0.6f)) },
                        singleLine = true,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = Color.White,
                            unfocusedTextColor = Color.White,
                            focusedBorderColor = Color(0xFF4CD964),
                            unfocusedBorderColor = Color.White.copy(alpha = 0.3f),
                            cursorColor = Color(0xFF4CD964)
                        )
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        Esp32Service.setBaseUrl(context, esp32UrlInput.trim())
                        polledConnected = null   // ipakitang "checking" muna
                        refreshTick++            // agad mag-check gamit ang bagong URL
                        showEsp32Dialog = false
                    }) {
                        Text(text = "Save", color = Color(0xFF4CD964), fontWeight = FontWeight.SemiBold)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showEsp32Dialog = false }) {
                        Text(text = "Cancel", color = Color.White.copy(alpha = 0.7f))
                    }
                },
                containerColor = Color(0xFF1C1C1E)
            )
        }
    }
}

@Composable
private fun StrengthSliderItem(
    label: String,
    valueText: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    enabled: Boolean,
    onValueChange: (Float) -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = label,
                color = if (enabled) Color.White else Color.Gray,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium
            )
            Text(
                text = valueText,
                color = if (enabled) Color(0xFF4CD964) else Color.Gray,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold
            )
        }
        Slider(
            value = value,
            onValueChange = onValueChange,
            valueRange = valueRange,
            enabled = enabled,
            colors = SliderDefaults.colors(
                thumbColor = Color(0xFF4CD964),
                activeTrackColor = Color(0xFF4CD964),
                inactiveTrackColor = Color.White.copy(alpha = 0.2f),
                disabledThumbColor = Color.Gray,
                disabledActiveTrackColor = Color.Gray
            )
        )
    }
}

@Composable
private fun SettingsMenuItem(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    showDivider: Boolean = true
) {
    Column {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onClick)
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = Color.White.copy(alpha = 0.85f),
                modifier = Modifier.size(22.dp)
            )
            Spacer(modifier = Modifier.width(14.dp))
            Text(
                text = label,
                color = Color.White,
                fontSize = 15.sp,
                modifier = Modifier.weight(1f)
            )
            Icon(
                imageVector = Icons.Filled.ChevronRight,
                contentDescription = null,
                tint = Color.White.copy(alpha = 0.4f),
                modifier = Modifier.size(20.dp)
            )
        }
        if (showDivider) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 52.dp)
                    .height(1.dp)
                    .background(Color.White.copy(alpha = 0.08f))
            )
        }
    }
}