package com.anigooli.player

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.anigooli.streaming.SubtitleTrack
import java.util.Locale
import kotlin.math.roundToInt

private const val PERCENT_SCALE = 100
private const val MIN_FONT_SIZE_SP = 12f
private const val MAX_FONT_SIZE_SP = 36f
private const val MIN_WIDTH_FRACTION = 0.4f
private const val MAX_WIDTH_FRACTION = 1.0f
private const val MIN_LINE_SPACING = 1.0f
private const val MAX_LINE_SPACING = 1.6f
private const val SHADOW_BLUR_RADIUS = 5f
private const val SHADOW_OFFSET_Y = 2f
private const val OUTLINE_STROKE_WIDTH_PX = 4.5f
private const val PANEL_WIDTH_DP = 340
private const val CONTROLS_BOTTOM_CLEARANCE_DP = 88
private const val DEFAULT_EDGE_PADDING_DP = 20
private const val DELAY_STEP_COARSE_MS = 500L
private const val DELAY_STEP_FINE_MS = 100L
private const val DELAY_SLIDER_RANGE_MS = 15_000f
private const val MS_PER_SECOND_FLOAT = 1000f

private val SUBTITLE_TEXT_COLOR_SWATCHES = listOf(
    0xFFFFFFFFL, // White
    0xFFFFEB3BL, // Yellow
    0xFF4DD0E1L, // Cyan
    0xFFA5D6A7L, // Soft Green
    0xFFF48FB1L, // Soft Pink
    0xFFFFCC80L, // Warm Gold
)

private val SUBTITLE_BG_COLOR_SWATCHES = listOf(
    0xFF000000L, // Black
    0xFF263238L, // Charcoal
    0xFF1A237EL, // Navy
    0xFF1B5E20L, // Forest Green
    0xFF7F0000L, // Maroon
    0xFF4A148CL, // Purple
    0xFF006064L, // Teal
    0xFFE65100L, // Amber/Orange
    0xFFFFFFFFL, // White
)

/**
 * Renders active subtitle lines (or a live sample preview while [isPreviewMode] is true)
 * using the user's real-time [style] configuration.
 */
@Composable
fun SubtitleOverlay(
    lines: List<String>,
    style: SubtitleStyleConfig,
    showControls: Boolean,
    isPreviewMode: Boolean,
    modifier: Modifier = Modifier,
) {
    val displayLines = if (lines.isNotEmpty()) {
        lines
    } else if (isPreviewMode) {
        listOf("Subtitle preview — live appearance", "Adjust size, position, width & background")
    } else {
        emptyList()
    }
    if (displayLines.isEmpty()) return

    val verticalBias = (1f - 2f * style.verticalPosition).coerceIn(-1f, 1f)
    val fontFamily = when (SubtitleFontOption.fromId(style.fontFamilyId)) {
        SubtitleFontOption.SANS_SERIF -> FontFamily.SansSerif
        SubtitleFontOption.SERIF -> FontFamily.Serif
        SubtitleFontOption.MONOSPACE -> FontFamily.Monospace
        SubtitleFontOption.CURSIVE -> FontFamily.Cursive
    }
    val fontWeight = when (SubtitleWeightOption.fromId(style.fontWeightId)) {
        SubtitleWeightOption.NORMAL -> FontWeight.Normal
        SubtitleWeightOption.MEDIUM -> FontWeight.Medium
        SubtitleWeightOption.BOLD -> FontWeight.Bold
    }
    val edgeStyle = SubtitleEdgeStyle.fromId(style.edgeStyleId)
    val textColor = Color(style.textColorArgb)
    val bgColor = if (style.backgroundEnabled) {
        Color(style.backgroundColorArgb).copy(alpha = style.backgroundOpacity.coerceIn(0f, 1f))
    } else {
        Color.Transparent
    }
    val lineHeightSp = (style.fontSizeSp * style.lineSpacingMultiplier.coerceIn(MIN_LINE_SPACING, MAX_LINE_SPACING)).sp
    val textStyle = TextStyle(
        color = textColor,
        fontSize = style.fontSizeSp.sp,
        lineHeight = lineHeightSp,
        fontFamily = fontFamily,
        fontWeight = fontWeight,
        textAlign = TextAlign.Center,
        shadow = if (edgeStyle == SubtitleEdgeStyle.SHADOW) {
            Shadow(
                color = Color.Black,
                offset = Offset(1f, SHADOW_OFFSET_Y),
                blurRadius = SHADOW_BLUR_RADIUS,
            )
        } else {
            null
        },
    )
    val outlineStyle = textStyle.copy(
        color = Color.Black,
        shadow = null,
        drawStyle = Stroke(width = OUTLINE_STROKE_WIDTH_PX, join = StrokeJoin.Round),
    )

    val bottomPadding = if (showControls && !isPreviewMode) {
        CONTROLS_BOTTOM_CLEARANCE_DP.dp
    } else {
        DEFAULT_EDGE_PADDING_DP.dp
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .padding(
                start = 16.dp,
                end = 16.dp,
                top = DEFAULT_EDGE_PADDING_DP.dp,
                bottom = bottomPadding,
            ),
    ) {
        val maxBoxWidth = maxWidth * style.widthFraction.coerceIn(MIN_WIDTH_FRACTION, MAX_WIDTH_FRACTION)
        val joined = displayLines.joinToString("\n")
        Box(
            modifier = Modifier
                .align(BiasAlignment(horizontalBias = 0f, verticalBias = verticalBias))
                .widthIn(max = maxBoxWidth),
        ) {
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = bgColor,
            ) {
                Box(modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
                    if (edgeStyle == SubtitleEdgeStyle.OUTLINE) {
                        Text(text = joined, style = outlineStyle)
                    }
                    Text(text = joined, style = textStyle)
                }
            }
        }
    }
}

/**
 * Floating, non-dimming side panel for real-time subtitle customization so the user can
 * watch the subtitle update live on the video canvas as they adjust every option.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
@Suppress("LongMethod", "LongParameterList")
fun SubtitleStylePanel(
    style: SubtitleStyleConfig,
    subtitleDelayMs: Long,
    onAdjustDelay: (Long) -> Unit,
    onResetDelay: () -> Unit,
    onFontFamilyChange: (String) -> Unit,
    onFontWeightChange: (String) -> Unit,
    onFontSizeChange: (Float) -> Unit,
    onLineSpacingChange: (Float) -> Unit,
    onVerticalPositionChange: (Float) -> Unit,
    onWidthFractionChange: (Float) -> Unit,
    onTextColorChange: (Long) -> Unit,
    onEdgeStyleChange: (String) -> Unit,
    onBackgroundEnabledChange: (Boolean) -> Unit,
    onBackgroundColorChange: (Long) -> Unit,
    onBackgroundOpacityChange: (Float) -> Unit,
    onReset: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(modifier = modifier.fillMaxSize()) {
        Surface(
            color = Color.Black.copy(alpha = 0.86f),
            shape = RoundedCornerShape(topStart = 16.dp, bottomStart = 16.dp),
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .width(PANEL_WIDTH_DP.dp)
                .fillMaxHeight(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 16.dp, vertical = 12.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = "Subtitle Style & Sync",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = onReset) {
                            Text("Reset")
                        }
                        IconButton(onClick = onDismiss) {
                            Icon(Icons.Rounded.Close, contentDescription = "Close", tint = Color.White)
                        }
                    }
                }

                HorizontalDivider(color = Color.White.copy(alpha = 0.14f))

                // Live timing sync
                SubtitleDelayStepperRow(
                    subtitleDelayMs = subtitleDelayMs,
                    onAdjustDelay = onAdjustDelay,
                    onResetDelay = onResetDelay,
                    isDarkSurface = true,
                )

                HorizontalDivider(color = Color.White.copy(alpha = 0.14f))

                // Font family
                Text("Font", style = MaterialTheme.typography.labelLarge, color = Color.White)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    SubtitleFontOption.entries.forEach { option ->
                        FilterChip(
                            selected = style.fontFamilyId == option.id,
                            onClick = { onFontFamilyChange(option.id) },
                            label = { Text(option.label) },
                        )
                    }
                }

                // Font weight
                Text("Font Weight", style = MaterialTheme.typography.labelLarge, color = Color.White)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    SubtitleWeightOption.entries.forEach { option ->
                        FilterChip(
                            selected = style.fontWeightId == option.id,
                            onClick = { onFontWeightChange(option.id) },
                            label = { Text(option.label) },
                        )
                    }
                }

                // Font size
                SliderSettingRow(
                    label = "Font Size",
                    valueText = "${style.fontSizeSp.roundToInt()} sp",
                    value = style.fontSizeSp,
                    valueRange = MIN_FONT_SIZE_SP..MAX_FONT_SIZE_SP,
                    onValueChange = onFontSizeChange,
                )

                // Line spacing
                SliderSettingRow(
                    label = "Line Spacing",
                    valueText = String.format(Locale.US, "%.2fx", style.lineSpacingMultiplier),
                    value = style.lineSpacingMultiplier,
                    valueRange = MIN_LINE_SPACING..MAX_LINE_SPACING,
                    onValueChange = onLineSpacingChange,
                )

                // Text color
                Text("Text Color", style = MaterialTheme.typography.labelLarge, color = Color.White)
                ColorSwatchRow(
                    swatches = SUBTITLE_TEXT_COLOR_SWATCHES,
                    selectedArgb = style.textColorArgb,
                    onSelect = onTextColorChange,
                )

                // Edge style
                Text("Edge Style", style = MaterialTheme.typography.labelLarge, color = Color.White)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    SubtitleEdgeStyle.entries.forEach { option ->
                        FilterChip(
                            selected = style.edgeStyleId == option.id,
                            onClick = { onEdgeStyleChange(option.id) },
                            label = { Text(option.label) },
                        )
                    }
                }

                // Location (Vertical Position)
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    SliderSettingRow(
                        label = "Location",
                        valueText = "${(style.verticalPosition * PERCENT_SCALE).roundToInt()}%",
                        value = style.verticalPosition,
                        valueRange = 0f..1f,
                        onValueChange = onVerticalPositionChange,
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        LocationPresetChip("Bottom", 0.05f, style.verticalPosition, onVerticalPositionChange)
                        LocationPresetChip("Middle", 0.50f, style.verticalPosition, onVerticalPositionChange)
                        LocationPresetChip("Top", 0.95f, style.verticalPosition, onVerticalPositionChange)
                    }
                }

                // Width
                SliderSettingRow(
                    label = "Subtitle Width",
                    valueText = "${(style.widthFraction * PERCENT_SCALE).roundToInt()}%",
                    value = style.widthFraction,
                    valueRange = MIN_WIDTH_FRACTION..MAX_WIDTH_FRACTION,
                    onValueChange = onWidthFractionChange,
                )

                HorizontalDivider(color = Color.White.copy(alpha = 0.14f))

                // Background toggle
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = "Subtitle Background",
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color.White,
                    )
                    Switch(
                        checked = style.backgroundEnabled,
                        onCheckedChange = onBackgroundEnabledChange,
                    )
                }

                if (style.backgroundEnabled) {
                    // Background Opacity
                    SliderSettingRow(
                        label = "Background Opacity",
                        valueText = "${(style.backgroundOpacity * PERCENT_SCALE).roundToInt()}%",
                        value = style.backgroundOpacity,
                        valueRange = 0f..1f,
                        onValueChange = onBackgroundOpacityChange,
                    )

                    // Background Color
                    Text(
                        text = "Background Color",
                        style = MaterialTheme.typography.labelLarge,
                        color = Color.White,
                    )
                    ColorSwatchRow(
                        swatches = SUBTITLE_BG_COLOR_SWATCHES,
                        selectedArgb = style.backgroundColorArgb,
                        onSelect = onBackgroundColorChange,
                    )
                }
            }
        }
    }
}

@Composable
private fun ColorSwatchRow(
    swatches: List<Long>,
    selectedArgb: Long,
    onSelect: (Long) -> Unit,
) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(vertical = 4.dp),
    ) {
        swatches.forEach { argb ->
            val swatchColor = Color(argb)
            val isSelected = selectedArgb == argb
            val checkTint = if (swatchColor.luminance() > 0.5f) Color.Black else Color.White
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(swatchColor)
                    .border(
                        width = if (isSelected) 2.5.dp else 1.dp,
                        color = if (isSelected) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            Color.White.copy(alpha = 0.4f)
                        },
                        shape = CircleShape,
                    )
                    .clickable { onSelect(argb) },
            ) {
                if (isSelected) {
                    Icon(
                        imageVector = Icons.Rounded.Check,
                        contentDescription = "Selected",
                        tint = checkTint,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
@Suppress("LongMethod", "LongParameterList")
/**
 * Dedicated in-player Subtitle menu offering per-anime ON/OFF toggle, multi-source track selection,
 * local subtitle import, standalone subtitle download, timing offset sync, and live style customization.
 */
fun SubtitleMenuSheet(
    subtitlesEnabled: Boolean,
    availableSubtitles: List<SubtitleTrack>,
    selectedSubtitle: SubtitleTrack?,
    isFetchingSubtitles: Boolean,
    subtitleDelayMs: Long,
    isLocalFile: Boolean,
    onToggleSubtitles: (Boolean) -> Unit,
    onSelectTrack: (SubtitleTrack) -> Unit,
    onDownloadTrack: (SubtitleTrack?) -> Unit,
    onImportSubtitle: () -> Unit,
    onFetchAllSources: () -> Unit,
    onAdjustDelay: (Long) -> Unit,
    onSetDelayMs: (Long) -> Unit,
    onResetDelay: () -> Unit,
    onOpenSubtitleStyle: () -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column {
                    Text(
                        text = "Subtitles",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = "Saved for this anime",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("Subtitle", style = MaterialTheme.typography.bodyMedium)
                    Switch(checked = subtitlesEnabled, onCheckedChange = onToggleSubtitles)
                }
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                OutlinedButton(onClick = onImportSubtitle) {
                    Text("Import Subtitle")
                }
                OutlinedButton(
                    enabled = selectedSubtitle != null || availableSubtitles.isNotEmpty(),
                    onClick = { onDownloadTrack(selectedSubtitle) },
                ) {
                    Text("Download Subtitle")
                }
                OutlinedButton(onClick = onOpenSubtitleStyle) {
                    Text("Customize Subtitle Style")
                }
            }

            HorizontalDivider()

            SubtitleDelayStepperRow(
                subtitleDelayMs = subtitleDelayMs,
                onAdjustDelay = onAdjustDelay,
                onResetDelay = onResetDelay,
                isDarkSurface = false,
            )
            Slider(
                value = subtitleDelayMs.toFloat().coerceIn(-DELAY_SLIDER_RANGE_MS, DELAY_SLIDER_RANGE_MS),
                onValueChange = { onSetDelayMs(it.roundToInt().toLong()) },
                valueRange = -DELAY_SLIDER_RANGE_MS..DELAY_SLIDER_RANGE_MS,
            )

            HorizontalDivider()

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = "Subtitle Sources (${availableSubtitles.size})",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                if (!isLocalFile) {
                    TextButton(
                        enabled = !isFetchingSubtitles,
                        onClick = onFetchAllSources,
                    ) {
                        if (isFetchingSubtitles) {
                            CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(6.dp))
                        }
                        Text(if (isFetchingSubtitles) "Fetching..." else "Fetch All Sources")
                    }
                }
            }

            if (availableSubtitles.isEmpty()) {
                Text(
                    text = if (isFetchingSubtitles) {
                        "Searching all subtitle sources..."
                    } else {
                        "No subtitles found yet. Tap Fetch All Sources or Import Subtitle."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                GroupedSubtitleSourcesList(
                    availableSubtitles = availableSubtitles,
                    selectedSubtitle = selectedSubtitle,
                    onSelectTrack = onSelectTrack,
                    onDownloadTrack = onDownloadTrack,
                )
            }
        }
    }
}

@Composable
@Suppress("LongMethod")
private fun GroupedSubtitleSourcesList(
    availableSubtitles: List<SubtitleTrack>,
    selectedSubtitle: SubtitleTrack?,
    onSelectTrack: (SubtitleTrack) -> Unit,
    onDownloadTrack: (SubtitleTrack?) -> Unit,
) {
    var searchQuery by remember { mutableStateOf("") }
    val groups = remember(availableSubtitles, searchQuery) {
        SubtitleLanguageGrouper.groupTracks(availableSubtitles, searchQuery)
    }
    val expandedOverrides = remember { mutableStateMapOf<String, Boolean>() }
    val activeGroupName = remember(availableSubtitles, selectedSubtitle) {
        val selected = selectedSubtitle
        when {
            selected != null && selected.isLocal -> SubtitleLanguageGrouper.LOCAL
            selected != null -> SubtitleLanguageGrouper.canonicalLanguage(selected)
            else -> SubtitleLanguageGrouper.ENGLISH
        }
    }

    OutlinedTextField(
        value = searchQuery,
        onValueChange = { searchQuery = it },
        singleLine = true,
        placeholder = {
            Text(
                text = "Search language or source...",
                style = MaterialTheme.typography.bodySmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        leadingIcon = {
            Icon(
                imageVector = Icons.Rounded.Search,
                contentDescription = "Search subtitles",
                modifier = Modifier.size(18.dp),
            )
        },
        trailingIcon = {
            if (searchQuery.isNotEmpty()) {
                IconButton(onClick = { searchQuery = "" }) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "Clear search",
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        },
        textStyle = MaterialTheme.typography.bodyMedium,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth(),
    )

    if (groups.isEmpty()) {
        Text(
            text = "No subtitles match \"${searchQuery.trim()}\".",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(vertical = 4.dp),
        )
        return
    }

    val isSearching = searchQuery.isNotBlank()
    Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
        groups.forEach { group ->
            val hasSelectedTrack = selectedSubtitle != null &&
                group.tracks.any { it.url == selectedSubtitle.url }
            val defaultExpanded = isSearching ||
                groups.size == 1 ||
                hasSelectedTrack ||
                group.languageName == activeGroupName
            val isExpanded = if (isSearching) {
                true
            } else {
                expandedOverrides[group.languageName] ?: defaultExpanded
            }

            Surface(
                shape = RoundedCornerShape(12.dp),
                tonalElevation = if (hasSelectedTrack) 2.dp else 1.dp,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                expandedOverrides[group.languageName] = !isExpanded
                            }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(
                                text = group.languageName,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = "(${group.tracks.size})",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (hasSelectedTrack) {
                                Surface(
                                    shape = RoundedCornerShape(6.dp),
                                    color = MaterialTheme.colorScheme.primary.copy(alpha = 0.16f),
                                ) {
                                    Text(
                                        text = "Active",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                    )
                                }
                            }
                        }
                        Icon(
                            imageVector = if (isExpanded) {
                                Icons.Rounded.KeyboardArrowUp
                            } else {
                                Icons.Rounded.KeyboardArrowDown
                            },
                            contentDescription = if (isExpanded) "Collapse" else "Expand",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp),
                        )
                    }

                    AnimatedVisibility(visible = isExpanded) {
                        Column(
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 8.dp, end = 8.dp, bottom = 8.dp),
                        ) {
                            HorizontalDivider(
                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                                modifier = Modifier.padding(bottom = 4.dp),
                            )
                            group.tracks.forEach { track ->
                                SubtitleTrackItemRow(
                                    track = track,
                                    isSelected = selectedSubtitle?.url == track.url,
                                    onSelect = { onSelectTrack(track) },
                                    onDownload = { onDownloadTrack(track) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SubtitleTrackItemRow(
    track: SubtitleTrack,
    isSelected: Boolean,
    onSelect: () -> Unit,
    onDownload: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        tonalElevation = if (isSelected) 4.dp else 0.dp,
        color = if (isSelected) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
        } else {
            Color.Transparent
        },
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onSelect),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = track.label,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val sourceMeta = track.sourceName.takeIf { it.isNotBlank() }
                if (sourceMeta != null) {
                    Text(
                        text = sourceMeta,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (isSelected) {
                    Icon(
                        imageVector = Icons.Rounded.Check,
                        contentDescription = "Selected",
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                }
                TextButton(onClick = onDownload) {
                    Text("Save")
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SubtitleDelayStepperRow(
    subtitleDelayMs: Long,
    onAdjustDelay: (Long) -> Unit,
    onResetDelay: () -> Unit,
    isDarkSurface: Boolean,
) {
    val labelColor = if (isDarkSurface) Color.White else MaterialTheme.colorScheme.onSurface
    val subLabelColor = if (isDarkSurface) {
        Color.White.copy(alpha = 0.78f)
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }
    val sec = subtitleDelayMs / MS_PER_SECOND_FLOAT
    val offsetLabel = when {
        subtitleDelayMs == 0L -> "0.0s (Synced)"
        subtitleDelayMs < 0L -> String.format(Locale.US, "%.1fs (Earlier)", sec)
        else -> String.format(Locale.US, "+%.1fs (Delayed)", sec)
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
        Row(
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Subtitle Sync", style = MaterialTheme.typography.labelLarge, color = labelColor)
            Text(offsetLabel, style = MaterialTheme.typography.labelMedium, color = subLabelColor)
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            FilterChip(
                selected = false,
                onClick = { onAdjustDelay(-DELAY_STEP_COARSE_MS) },
                label = { Text("-0.5s") },
            )
            FilterChip(
                selected = false,
                onClick = { onAdjustDelay(-DELAY_STEP_FINE_MS) },
                label = { Text("-0.1s") },
            )
            FilterChip(
                selected = subtitleDelayMs == 0L,
                onClick = onResetDelay,
                label = { Text("Reset") },
            )
            FilterChip(
                selected = false,
                onClick = { onAdjustDelay(DELAY_STEP_FINE_MS) },
                label = { Text("+0.1s") },
            )
            FilterChip(
                selected = false,
                onClick = { onAdjustDelay(DELAY_STEP_COARSE_MS) },
                label = { Text("+0.5s") },
            )
        }
    }
}

@Composable
private fun LocationPresetChip(
    label: String,
    targetPosition: Float,
    currentPosition: Float,
    onSelect: (Float) -> Unit,
) {
    val isSelected = kotlin.math.abs(currentPosition - targetPosition) < 0.06f
    FilterChip(
        selected = isSelected,
        onClick = { onSelect(targetPosition) },
        label = { Text(label) },
    )
}

@Composable
private fun SliderSettingRow(
    label: String,
    valueText: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    onValueChange: (Float) -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(label, style = MaterialTheme.typography.labelLarge, color = Color.White)
            Text(valueText, style = MaterialTheme.typography.labelMedium, color = Color.White.copy(alpha = 0.8f))
        }
        Slider(
            value = value.coerceIn(valueRange.start, valueRange.endInclusive),
            onValueChange = onValueChange,
            valueRange = valueRange,
        )
    }
}

/**
 * Bottom sheet offering three download options: Video & Subtitle, Video Only, or Subtitle Only.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DownloadOptionsSheet(
    hasSubtitle: Boolean,
    onDownloadBoth: () -> Unit,
    onDownloadVideoOnly: () -> Unit,
    onDownloadSubtitleOnly: () -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
        ) {
            Text(
                text = "Download Options",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
            DownloadOptionRow(
                title = "Video & Subtitle",
                subtitle = if (hasSubtitle) {
                    "Download episode video together with its subtitle file"
                } else {
                    "Download episode video (no external subtitle available)"
                },
                enabled = true,
                onClick = onDownloadBoth,
            )
            DownloadOptionRow(
                title = "Video Only",
                subtitle = "Download only the episode video without subtitle",
                enabled = true,
                onClick = onDownloadVideoOnly,
            )
            DownloadOptionRow(
                title = "Subtitle Only",
                subtitle = if (hasSubtitle) {
                    "Save subtitle file to Downloads/AniGooli"
                } else {
                    "No external subtitle available for this stream"
                },
                enabled = hasSubtitle,
                onClick = onDownloadSubtitleOnly,
            )
        }
    }
}

@Composable
private fun DownloadOptionRow(
    title: String,
    subtitle: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        tonalElevation = if (enabled) 2.dp else 0.dp,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(enabled = enabled, onClick = onClick),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.SemiBold,
                color = if (enabled) {
                    MaterialTheme.colorScheme.onSurface
                } else {
                    MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f)
                },
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = if (enabled) {
                    MaterialTheme.colorScheme.onSurfaceVariant
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                },
            )
        }
    }
}
