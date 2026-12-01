package com.stash.feature.settings

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.stash.core.data.prefs.HiResOutputMode
import com.stash.core.media.native.StashDspNative
import com.stash.core.media.output.Esp32SocketStreamer
import com.stash.core.media.output.SignalQuality
import com.stash.core.ui.components.sheetBarsFollow
import com.stash.core.ui.theme.StashError
import com.stash.core.ui.theme.StashSuccess
import com.stash.core.ui.theme.StashTheme
import com.stash.core.ui.theme.StashWarning
import com.stash.feature.settings.components.SettingsRowPadH
import com.stash.feature.settings.components.SettingsRowPadV
import com.stash.feature.settings.components.SettingsValueRow
import com.stash.feature.settings.components.settingsDivider
import kotlin.math.roundToInt

/**
 * Audio & Quality > Output > Hi-Res output row.
 * Displays current mode and verdict, opening the redesigned Cards-based output choice sheet.
 */
@Composable
fun HiResOutputRow(
    viewModel: HiResOutputViewModel = hiltViewModel(),
    onOpenEsp32Config: (() -> Unit)? = null,
) {
    val mode by viewModel.mode.collectAsStateWithLifecycle()
    val verdict by viewModel.signalPath.collectAsStateWithLifecycle()
    val espStatus by Esp32SocketStreamer.status.collectAsStateWithLifecycle()
    val supported = viewModel.isSupported
    var sheetOpen by rememberSaveable { mutableStateOf(false) }
    var confirmBitPerfect by remember { mutableStateOf(false) }
    var showEsp32Dialog by remember { mutableStateOf(false) }

    val now = verdict
    val device = now?.deviceName
    val verdictText = when {
        mode == HiResOutputMode.ESP32_WIFI_DIRECT ->
            if (espStatus.isConnected) {
                "Connected · ${espStatus.host}:8888 (${espStatus.activeDacMode.label})"
            } else if (espStatus.latencyMs != null) {
                "Reachable · ${espStatus.host} (${espStatus.latencyMs}ms)"
            } else {
                "Offline (${espStatus.host}) · Tap to configure"
            }
        now == null -> null
        device != null -> stringResource(R.string.settings_hires_verdict_now_with_device, now.headline, device)
        else -> stringResource(R.string.settings_hires_verdict_now, now.headline)
    }

    SettingsValueRow(
        title = stringResource(R.string.settings_hires_output_title),
        value = when (mode) {
            HiResOutputMode.STANDARD -> stringResource(R.string.settings_hires_mode_standard)
            HiResOutputMode.MATCH_RATE -> stringResource(R.string.settings_hires_value_match_rate)
            HiResOutputMode.BIT_PERFECT -> stringResource(R.string.settings_hires_value_bit_perfect)
            HiResOutputMode.ESP32_WIFI_DIRECT -> "ESP32 Hi-Fi Direct"
        },
        subtitle = verdictText,
        onClick = { sheetOpen = true },
    )

    if (sheetOpen) {
        HiResOutputChoiceSheet(
            currentMode = mode,
            isSupported = supported,
            verdictText = verdictText,
            onSelectMode = { picked ->
                when (picked) {
                    HiResOutputMode.BIT_PERFECT -> {
                        if (picked != mode) confirmBitPerfect = true
                    }
                    HiResOutputMode.ESP32_WIFI_DIRECT -> {
                        viewModel.setMode(picked)
                        sheetOpen = false
                        if (onOpenEsp32Config != null) {
                            onOpenEsp32Config()
                        } else {
                            showEsp32Dialog = true
                        }
                    }
                    else -> {
                        if (picked != mode) viewModel.setMode(picked)
                        sheetOpen = false
                    }
                }
            },
            onDismiss = { sheetOpen = false },
        )
    }

    if (confirmBitPerfect) {
        AlertDialog(
            onDismissRequest = { confirmBitPerfect = false },
            shape = RoundedCornerShape(20.dp),
            title = {
                Text(
                    text = stringResource(R.string.settings_hires_bit_perfect_dialog_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
            },
            text = {
                Text(
                    text = stringResource(R.string.settings_hires_bit_perfect_dialog_body),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        confirmBitPerfect = false
                        viewModel.setMode(HiResOutputMode.BIT_PERFECT)
                        sheetOpen = false
                    },
                    shape = RoundedCornerShape(8.dp),
                ) {
                    Text(stringResource(R.string.settings_hires_bit_perfect_confirm))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { confirmBitPerfect = false },
                    shape = RoundedCornerShape(8.dp),
                ) {
                    Text(stringResource(R.string.settings_cancel))
                }
            },
        )
    }

    if (showEsp32Dialog) {
        Esp32ConnectDialog(
            espStatus = espStatus,
            onDismiss = { showEsp32Dialog = false },
        )
    }
}

/**
 * Hi-Res output choices redesigned with Cards Tile Group recipe:
 * Header with Native DSP badge + single-choice cards with concentric radii and clear specs.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HiResOutputChoiceSheet(
    currentMode: HiResOutputMode,
    isSupported: Boolean,
    verdictText: String?,
    onSelectMode: (HiResOutputMode) -> Unit,
    onDismiss: () -> Unit,
) {
    val extendedColors = StashTheme.extendedColors
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = extendedColors.elevatedSurface,
        properties = sheetBarsFollow(extendedColors.elevatedSurface),
        shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // Sheet Header
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(extendedColors.glassBackground)
                        .border(1.dp, extendedColors.glassBorder, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.GraphicEq,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.settings_hires_output_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = verdictText ?: stringResource(R.string.settings_hires_verdict_idle),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // Native Rust DSP Core Badge
            if (StashDspNative.isLoaded) {
                Surface(
                    shape = RoundedCornerShape(100),
                    color = extendedColors.glassBackground,
                    border = BorderStroke(1.dp, extendedColors.glassBorder),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(StashSuccess)
                        )
                        Text(
                            text = "Native Rust DSP Core v${StashDspNative.version()} · Zero-Alloc PCM",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }

            // Choices as Cards Tile Group
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                HiResChoiceTile(
                    title = stringResource(R.string.settings_hires_mode_standard),
                    desc = stringResource(R.string.settings_hires_mode_standard_desc),
                    badge = "48 kHz Mixer",
                    selected = currentMode == HiResOutputMode.STANDARD,
                    onClick = { onSelectMode(HiResOutputMode.STANDARD) },
                )

                HiResChoiceTile(
                    title = stringResource(R.string.settings_hires_mode_match_rate),
                    desc = if (isSupported) stringResource(R.string.settings_hires_mode_match_rate_desc) else stringResource(R.string.settings_hires_needs_android_14),
                    badge = "Dynamic Rate",
                    selected = currentMode == HiResOutputMode.MATCH_RATE,
                    enabled = isSupported,
                    onClick = { onSelectMode(HiResOutputMode.MATCH_RATE) },
                )

                HiResChoiceTile(
                    title = stringResource(R.string.settings_hires_mode_bit_perfect),
                    desc = if (isSupported) stringResource(R.string.settings_hires_mode_bit_perfect_desc) else stringResource(R.string.settings_hires_needs_android_14),
                    badge = "Bit-Perfect USB",
                    selected = currentMode == HiResOutputMode.BIT_PERFECT,
                    enabled = isSupported,
                    onClick = { onSelectMode(HiResOutputMode.BIT_PERFECT) },
                )

                HiResChoiceTile(
                    title = "ESP32 Hi-Fi Direct",
                    desc = "Streams bit-perfect 32-bit linear PCM over 2.4 GHz Wi-Fi socket (:8888). Bypasses Bluetooth and phone mixer.",
                    badge = "Direct Wi-Fi",
                    selected = currentMode == HiResOutputMode.ESP32_WIFI_DIRECT,
                    onClick = { onSelectMode(HiResOutputMode.ESP32_WIFI_DIRECT) },
                )
            }

            Text(
                text = stringResource(R.string.settings_hires_footer_note),
                style = MaterialTheme.typography.bodySmall,
                color = extendedColors.textTertiary,
                lineHeight = 16.sp,
            )
        }
    }
}

/**
 * Individual Choice Tile in Cards style.
 */
@Composable
private fun HiResChoiceTile(
    title: String,
    desc: String,
    badge: String,
    selected: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val extendedColors = StashTheme.extendedColors
    val containerColor = if (selected) {
        extendedColors.glassBackgroundHover
    } else {
        extendedColors.glassBackground
    }
    val borderColor = if (selected) {
        MaterialTheme.colorScheme.primary
    } else {
        extendedColors.glassBorder
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .alpha(if (enabled) 1f else 0.45f),
        shape = RoundedCornerShape(12.dp),
        color = containerColor,
        border = BorderStroke(if (selected) 1.5.dp else 1.dp, borderColor),
    ) {
        Row(
            modifier = Modifier.padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Surface(
                        shape = RoundedCornerShape(100),
                        color = if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.12f) else extendedColors.glassBackground,
                        border = BorderStroke(0.5.dp, if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.4f) else extendedColors.glassBorder),
                    ) {
                        Text(
                            text = badge,
                            style = MaterialTheme.typography.labelSmall,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Medium,
                            color = if (selected) MaterialTheme.colorScheme.primary else extendedColors.textTertiary,
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                        )
                    }
                }
                Text(
                    text = desc,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    lineHeight = 16.sp,
                )
            }
            if (selected) {
                Box(
                    modifier = Modifier
                        .size(22.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primary),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Check,
                        contentDescription = null,
                        modifier = Modifier.size(14.dp),
                        tint = MaterialTheme.colorScheme.onPrimary,
                    )
                }
            }
        }
    }
}

/**
 * Dedicated, complete ESP32 Hi-Fi Settings Card adhering to the Cards Design System:
 * - Clean Card surface on canvas (`rounded-2xl`, hairline border, no muddy shadows)
 * - Header: Wi-Fi/Audio icon in ring + Title + Subtitle + Live Status Pill
 * - Telemetry Grid: 4 stat cells with tabular numbers (Latency, Signal RSSI, Rate, Buffer)
 * - Hardware DAC Mode Selector: Segmented choice tiles (PCM5102A vs Built-in DAC) with 2-way ACK
 * - Independent Stream Volume: Perceptual gain slider with percentage pill
 * - Network Configuration: Clean IP textfield + tactile action buttons (Ping, Discover, Stream)
 */
@Composable
fun Esp32SettingsCard(
    modifier: Modifier = Modifier,
    viewModel: HiResOutputViewModel = hiltViewModel(),
) {
    val espStatus by Esp32SocketStreamer.status.collectAsStateWithLifecycle()
    val extendedColors = StashTheme.extendedColors

    var ipInput by rememberSaveable { mutableStateOf(Esp32SocketStreamer.espHost) }
    var isPinging by remember { mutableStateOf(false) }
    var isDiscovering by remember { mutableStateOf(false) }
    var isSwitchingMode by remember { mutableStateOf(false) }
    var actionFeedback by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        val target = ipInput.trim().ifEmpty { Esp32SocketStreamer.espHost }
        Esp32SocketStreamer.pingOrQueryStatus(target)
    }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp)),
        shape = RoundedCornerShape(16.dp),
        color = extendedColors.glassBackground,
        border = BorderStroke(1.dp, extendedColors.glassBorder),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            // ── 1. CARD HEADER ────────────────────────────────────────────────
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(extendedColors.glassBackground)
                        .border(1.dp, extendedColors.glassBorder, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.GraphicEq,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "ESP32 Hi-Fi Direct",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "32-bit PCM · Wi-Fi (:8888)",
                        style = MaterialTheme.typography.bodySmall,
                        color = extendedColors.textTertiary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                Esp32StatusPill(status = espStatus)
            }

            HorizontalDivider(color = settingsDivider, thickness = 1.dp)

            // ── 2. TELEMETRY & STATS (Tabular Figures) ─────────────────────────
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Esp32StatCell(
                    label = "LATENCY",
                    value = espStatus.latencyMs?.let { "${it} ms" } ?: "--",
                    active = espStatus.latencyMs != null,
                )
                Esp32StatCell(
                    label = "SIGNAL",
                    value = espStatus.rssiDbm?.let { "${it} dBm" } ?: "--",
                    active = espStatus.rssiDbm != null,
                )
                Esp32StatCell(
                    label = "RATE",
                    value = espStatus.sampleRateHz?.let { "${it / 1000} kHz" } ?: "96 kHz",
                    active = true,
                )
                Esp32StatCell(
                    label = "DMA BUFFER",
                    value = espStatus.bufferPct ?: "--",
                    active = espStatus.isConnected,
                )
            }

            // Live status or action feedback message
            val feedback = actionFeedback ?: espStatus.statusMessage
            if (!feedback.isNullOrEmpty()) {
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                    shape = RoundedCornerShape(8.dp),
                    color = extendedColors.glassBackgroundHover,
                ) {
                    Text(
                        text = feedback,
                        style = MaterialTheme.typography.bodySmall,
                        fontSize = 11.sp,
                        color = if (feedback.startsWith("✓")) StashSuccess else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                }
                Spacer(modifier = Modifier.height(4.dp))
            }

            HorizontalDivider(color = settingsDivider, thickness = 1.dp)

            // ── 3. HARDWARE DAC SELECTION (Cards Tile Group) ───────────────────
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "HARDWARE DAC MODE (TWO-WAY ACK)",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = extendedColors.textTertiary,
                    letterSpacing = 0.5.sp,
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    val isPcm = espStatus.activeDacMode == Esp32SocketStreamer.DacMode.PCM5102A
                    Esp32DacModeTile(
                        title = "PCM5102A",
                        tag = "EXTERNAL I2S",
                        spec = "32-bit / 96 kHz",
                        pinout = "BCK 27 · WS 14 · DIN 22",
                        selected = isPcm,
                        loading = isSwitchingMode && !isPcm,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            val target = ipInput.trim().ifEmpty { Esp32SocketStreamer.espHost }
                            Esp32SocketStreamer.espHost = target
                            isSwitchingMode = true
                            actionFeedback = "Requesting PCM5102A 32-bit mode..."
                            Esp32SocketStreamer.switchDacMode(Esp32SocketStreamer.DacMode.PCM5102A) { ok, msg ->
                                isSwitchingMode = false
                                actionFeedback = if (ok) "✓ Hardware ACK: PCM5102A 32-bit active" else msg
                            }
                        },
                    )

                    val isInternal = espStatus.activeDacMode == Esp32SocketStreamer.DacMode.INTERNAL_DAC
                    Esp32DacModeTile(
                        title = "Built-in DAC",
                        tag = "INTERNAL 8-BIT",
                        spec = "4x TPDF Dither",
                        pinout = "GPIO 25/26 · 1.65V",
                        selected = isInternal,
                        loading = isSwitchingMode && !isInternal,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            val target = ipInput.trim().ifEmpty { Esp32SocketStreamer.espHost }
                            Esp32SocketStreamer.espHost = target
                            isSwitchingMode = true
                            actionFeedback = "Requesting Built-in 8-bit DAC mode..."
                            Esp32SocketStreamer.switchDacMode(Esp32SocketStreamer.DacMode.INTERNAL_DAC) { ok, msg ->
                                isSwitchingMode = false
                                actionFeedback = if (ok) "✓ Hardware ACK: Built-in DAC active" else msg
                            }
                        },
                    )
                }
            }

            HorizontalDivider(color = settingsDivider, thickness = 1.dp)

            // ── 4. INDEPENDENT STREAM VOLUME ──────────────────────────────────
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "STREAM VOLUME",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = extendedColors.textTertiary,
                        letterSpacing = 0.5.sp,
                    )
                    Surface(
                        shape = RoundedCornerShape(100),
                        color = extendedColors.glassBackground,
                        border = BorderStroke(0.5.dp, extendedColors.glassBorder),
                    ) {
                        Text(
                            text = "${(espStatus.volume * 100f).roundToInt()}%",
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                        )
                    }
                }

                Slider(
                    value = espStatus.volume,
                    onValueChange = { Esp32SocketStreamer.setVolume(it) },
                    valueRange = 0f..1f,
                    modifier = Modifier.fillMaxWidth(),
                )

                Text(
                    text = "Isolated stream gain: notification sounds and videos remain on your phone speaker.",
                    style = MaterialTheme.typography.bodySmall,
                    fontSize = 11.sp,
                    color = extendedColors.textTertiary,
                )
            }

            HorizontalDivider(color = settingsDivider, thickness = 1.dp)

            // ── 5. NETWORK CONFIGURATION & QUICK ACTIONS ───────────────────────
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "ESP32 IP ADDRESS",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = extendedColors.textTertiary,
                    letterSpacing = 0.5.sp,
                )

                // Cards Input field recipe
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(extendedColors.glassBackground)
                        .border(BorderStroke(1.dp, extendedColors.glassBorder), RoundedCornerShape(8.dp))
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    BasicTextField(
                        value = ipInput,
                        onValueChange = { ipInput = it },
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodyMedium.copy(
                            color = MaterialTheme.colorScheme.onSurface,
                            fontFamily = FontFamily.Monospace,
                        ),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        modifier = Modifier.weight(1f),
                    )
                    if (ipInput.isNotEmpty()) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "Clear",
                            modifier = Modifier
                                .size(16.dp)
                                .clickable { ipInput = "" },
                            tint = extendedColors.textTertiary,
                        )
                    }
                }

                // Action Buttons: Primary Connect on top, Ping & Auto-Discover below (no cramped text wrap)
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        onClick = {
                            val cleanIp = ipInput.trim().ifEmpty { "192.168.43.1" }
                            Esp32SocketStreamer.espHost = cleanIp
                            if (espStatus.isConnected) {
                                Esp32SocketStreamer.close()
                                actionFeedback = "Disconnected from ESP32"
                            } else {
                                Esp32SocketStreamer.close()
                                Esp32SocketStreamer.connect(cleanIp)
                                viewModel.setMode(HiResOutputMode.ESP32_WIFI_DIRECT)
                                actionFeedback = "Connecting to $cleanIp:8888..."
                            }
                        },
                        shape = RoundedCornerShape(8.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(44.dp),
                    ) {
                        Text(
                            text = if (espStatus.isConnected) "Disconnect ESP32" else "Connect to ESP32",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            onClick = {
                                val target = ipInput.trim().ifEmpty { Esp32SocketStreamer.espHost }
                                Esp32SocketStreamer.espHost = target
                                isPinging = true
                                actionFeedback = "Pinging $target:8889..."
                                Esp32SocketStreamer.pingOrQueryStatus(target) { ok, res ->
                                    isPinging = false
                                    actionFeedback = if (ok) {
                                        "✓ Pong in ${res.latencyMs}ms · RSSI: ${res.rssiDbm ?: -50}dBm"
                                    } else {
                                        "❌ No response from $target:8889"
                                    }
                                }
                            },
                            enabled = !isPinging,
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier
                                .weight(1f)
                                .height(40.dp),
                        ) {
                            if (isPinging) {
                                CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                            } else {
                                Text(
                                    text = "Test Ping",
                                    style = MaterialTheme.typography.labelMedium,
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                        }

                        OutlinedButton(
                            onClick = {
                                isDiscovering = true
                                actionFeedback = "Scanning network subnet..."
                                Esp32SocketStreamer.discoverAndConnect(
                                    onDiscovered = { foundIp ->
                                        isDiscovering = false
                                        ipInput = foundIp
                                        actionFeedback = "✓ Discovered ESP32 at $foundIp"
                                    },
                                    onFailed = {
                                        isDiscovering = false
                                        actionFeedback = "❌ Discovery timed out"
                                    },
                                )
                            },
                            enabled = !isDiscovering,
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier
                                .weight(1f)
                                .height(40.dp),
                        ) {
                            if (isDiscovering) {
                                CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                            } else {
                                Text(
                                    text = "Auto-Discover",
                                    style = MaterialTheme.typography.labelMedium,
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Status pill component matching Cards status badge specifications.
 */
@Composable
private fun Esp32StatusPill(status: Esp32SocketStreamer.Esp32Status) {
    val extendedColors = StashTheme.extendedColors
    val (dotColor, label) = when {
        status.isConnected -> StashSuccess to "Connected"
        status.latencyMs != null -> StashWarning to "Reachable"
        else -> StashError to "Offline"
    }

    Surface(
        shape = RoundedCornerShape(100),
        color = extendedColors.glassBackground,
        border = BorderStroke(1.dp, extendedColors.glassBorder),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(dotColor)
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

/**
 * Single Stat Cell for Telemetry, adhering to the Cards Numbers Line Up rule.
 */
@Composable
private fun Esp32StatCell(label: String, value: String, active: Boolean) {
    val extendedColors = StashTheme.extendedColors
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontSize = 9.sp,
            fontWeight = FontWeight.SemiBold,
            color = extendedColors.textTertiary,
            letterSpacing = 0.5.sp,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            color = if (active) MaterialTheme.colorScheme.onSurface else extendedColors.textTertiary,
        )
    }
}

/**
 * Hardware DAC Mode Tile (Cards Tile Group Recipe).
 */
@Composable
private fun Esp32DacModeTile(
    title: String,
    tag: String,
    spec: String,
    pinout: String,
    selected: Boolean,
    loading: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val extendedColors = StashTheme.extendedColors
    val containerColor = if (selected) {
        extendedColors.glassBackgroundHover
    } else {
        extendedColors.glassBackground
    }
    val borderColor = if (selected) {
        MaterialTheme.colorScheme.primary
    } else {
        extendedColors.glassBorder
    }

    Surface(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(10.dp),
        color = containerColor,
        border = BorderStroke(if (selected) 1.5.dp else 1.dp, borderColor),
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Surface(
                    shape = RoundedCornerShape(100),
                    color = if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.12f) else extendedColors.glassBackground,
                    border = BorderStroke(0.5.dp, if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.35f) else extendedColors.glassBorder),
                ) {
                    Text(
                        text = tag,
                        style = MaterialTheme.typography.labelSmall,
                        fontSize = 8.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = if (selected) MaterialTheme.colorScheme.primary else extendedColors.textTertiary,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }

                if (selected) {
                    Box(
                        modifier = Modifier
                            .size(16.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.primary),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Check,
                            contentDescription = null,
                            modifier = Modifier.size(10.dp),
                            tint = MaterialTheme.colorScheme.onPrimary,
                        )
                    }
                }
            }

            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = spec,
                style = MaterialTheme.typography.bodySmall,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = pinout,
                style = MaterialTheme.typography.bodySmall,
                fontSize = 9.sp,
                color = extendedColors.textTertiary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * Full-width ModalBottomSheet for ESP32 Connect / Manage — replaces the cramped
 * AlertDialog so buttons, DAC tiles, and IP input have full breathing room.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Esp32ConnectDialog(
    espStatus: Esp32SocketStreamer.Esp32Status,
    onConnectAndStream: ((String) -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Esp32SettingsCard()
            TextButton(
                onClick = onDismiss,
                shape = RoundedCornerShape(8.dp),
                modifier = Modifier.align(Alignment.End),
            ) {
                Text("Done")
            }
        }
    }
}
