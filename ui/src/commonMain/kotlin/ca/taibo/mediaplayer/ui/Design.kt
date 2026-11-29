package ca.taibo.mediaplayer.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ca.taibo.mediaplayer.app.SourceKind

/** A filter chip: accent fill when on, an outline when off. */
@Composable
fun Chip(text: String, selected: Boolean, onClick: () -> Unit, small: Boolean = false) {
    val c = AppTheme.colors
    val shape = CircleShape
    Box(
        Modifier.height(if (small) 34.dp else 36.dp).clip(shape)
            .then(if (selected) Modifier.background(c.accent) else Modifier.border(1.dp, c.line, shape))
            .selectable(selected, onClick = onClick, role = Role.Tab)
            .padding(horizontal = if (small) 14.dp else 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        val style = if (small) AppTheme.type.small else AppTheme.type.label
        Text(
            text,
            style = style.copy(fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium),
            color = if (selected) c.onAccent else c.text,
            maxLines = 1,
        )
    }
}

@Composable
fun ChipRow(modifier: Modifier = Modifier, content: @Composable RowScope.() -> Unit) =
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(8.dp), content = content)

enum class ButtonLook { Accent, Inverse, Outline, Ghost }

/** A pill button, 36 high. [ButtonLook.Inverse] is the approval card's text-on-ground style. */
@Composable
fun PillButton(
    text: String,
    onClick: () -> Unit,
    look: ButtonLook = ButtonLook.Outline,
    enabled: Boolean = true,
    outline: Color = AppTheme.colors.line,
    height: Dp = 36.dp,
    shape: RoundedCornerShape = CircleShape,
) {
    val c = AppTheme.colors
    val (bg, fg) = when (look) {
        ButtonLook.Accent -> c.accent to c.onAccent
        ButtonLook.Inverse -> c.text to c.bg
        ButtonLook.Outline, ButtonLook.Ghost -> Color.Transparent to c.text
    }
    Box(
        Modifier.height(height).clip(shape).background(bg)
            .then(if (look == ButtonLook.Outline) Modifier.border(1.dp, outline, shape) else Modifier)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        val filled = look == ButtonLook.Accent || look == ButtonLook.Inverse
        Text(
            text,
            style = AppTheme.type.small.copy(fontWeight = if (filled) FontWeight.SemiBold else FontWeight.Medium),
            color = if (enabled) fg else fg.copy(alpha = 0.5f),
            maxLines = 1,
        )
    }
}

/** A small label saying where a song comes from. */
@Composable
fun SourceBadge(kind: SourceKind) {
    val (bg, fg) = when (kind) {
        SourceKind.Phone -> PhoneBadge to OnPhoneBadge
        SourceKind.Web -> WebBadge to OnWebBadge
        SourceKind.Torrent -> Accent to OnAccent
    }
    Text(
        kind.label,
        style = AppTheme.type.badge,
        color = fg,
        modifier = Modifier.clip(RoundedCornerShape(3.dp)).background(bg).padding(horizontal = 4.dp, vertical = 1.dp),
    )
}

/** Badges followed by a line of muted text, as in song rows and the mini player. */
@Composable
fun BadgedLine(badges: List<SourceKind>, text: String, color: Color = AppTheme.colors.muted) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        badges.forEach { SourceBadge(it) }
        Text(text, style = AppTheme.type.caption, color = color, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** A coloured square or circle with an icon, for entries that aren't artwork (Liked songs, folders). */
@Composable
fun IconTile(icon: ImageVector, background: Color, tint: Color, size: Dp = 56.dp, round: Boolean = false) {
    Box(
        Modifier.size(size).clip(if (round) CircleShape else RoundedCornerShape(6.dp)).background(background),
        contentAlignment = Alignment.Center,
    ) { Icon(icon, null, Modifier.size(24.dp), tint) }
}

/** A rounded panel on the surface colour. */
@Composable
fun Panel(
    modifier: Modifier = Modifier,
    color: Color = AppTheme.colors.surface,
    padding: PaddingValues = PaddingValues(14.dp),
    content: @Composable ColumnScope.() -> Unit,
) = Column(
    modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(color).padding(padding),
    verticalArrangement = Arrangement.spacedBy(12.dp),
    content = content,
)

@Composable
fun Overline(text: String, color: Color = AppTheme.colors.muted, modifier: Modifier = Modifier) =
    Text(text.uppercase(), style = AppTheme.type.overline, color = color, modifier = modifier)

/** An on/off switch drawn to the design: accent track when on. */
@Composable
fun Toggle(checked: Boolean, onChange: (Boolean) -> Unit, label: String, enabled: Boolean = true) {
    val c = AppTheme.colors
    Box(
        Modifier.size(52.dp, 32.dp).clip(CircleShape).background(if (checked) c.accent else c.off)
            .toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = onChange)
            .semantics { contentDescription = label }
            .padding(4.dp),
        contentAlignment = if (checked) Alignment.CenterEnd else Alignment.CenterStart,
    ) { Box(Modifier.size(24.dp).clip(CircleShape).background(if (enabled) c.knob else c.knob.copy(alpha = 0.5f))) }
}

/** Three-way choice on a surface tray, like the theme picker. */
@Composable
fun <T> Segmented(options: List<Pair<T, String>>, selected: T, onSelect: (T) -> Unit) {
    val c = AppTheme.colors
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(c.surface).padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        options.forEach { (value, label) ->
            val on = value == selected
            Box(
                Modifier.weight(1f).height(40.dp).clip(RoundedCornerShape(9.dp)).background(if (on) c.bg else Color.Transparent)
                    .selectable(on, role = Role.RadioButton) { onSelect(value) },
                contentAlignment = Alignment.Center,
            ) {
                Text(label, style = AppTheme.type.label.copy(fontWeight = if (on) FontWeight.SemiBold else FontWeight.Medium), color = c.text)
            }
        }
    }
}

/** A seek bar that also shows how far the source has loaded. */
@Composable
fun SeekBar(positionMs: Long, durationMs: Long, buffered: Float, onSeek: (Long) -> Unit) {
    val c = AppTheme.colors
    var drag by remember { mutableStateOf<Float?>(null) }
    val enabled = durationMs > 0
    val played = drag ?: if (enabled) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f
    val text = c.text
    Canvas(
        Modifier.fillMaxWidth().height(24.dp)
            .semantics {
                progressBarRangeInfo = ProgressBarRangeInfo(played, 0f..1f)
                if (enabled) setProgress { onSeek((it * durationMs).toLong()); true }
            }
            .pointerInput(durationMs) {
                if (!enabled) return@pointerInput
                detectTapGestures { onSeek((it.x / size.width * durationMs).toLong()) }
            }
            .pointerInput(durationMs) {
                if (!enabled) return@pointerInput
                detectHorizontalDragGestures(
                    onDragStart = { drag = (it.x / size.width).coerceIn(0f, 1f) },
                    onDragEnd = {
                        drag?.let { onSeek((it * durationMs).toLong()) }
                        drag = null
                    },
                    onDragCancel = { drag = null },
                ) { change, _ -> drag = (change.position.x / size.width).coerceIn(0f, 1f) }
            },
    ) {
        val h = 4.dp.toPx()
        val top = (size.height - h) / 2
        val r = CornerRadius(h / 2)
        drawRoundRect(c.track, Offset(0f, top), Size(size.width, h), r)
        drawRoundRect(c.buffer, Offset(0f, top), Size(size.width * maxOf(buffered, played).coerceIn(0f, 1f), h), r)
        drawRoundRect(text, Offset(0f, top), Size(size.width * played, h), r)
        drawCircle(text, 7.dp.toPx(), Offset(size.width * played, size.height / 2))
    }
}

/** The bottom bar: four tabs, the selected one in accent ink. */
@Composable
fun BottomNav(tabs: List<Pair<String, ImageVector>>, selected: Int, onSelect: (Int) -> Unit) {
    val c = AppTheme.colors
    Column(Modifier.fillMaxWidth().background(c.bg).windowInsetsPadding(WindowInsets.navigationBars)) {
        Box(Modifier.fillMaxWidth().height(1.dp).background(c.navLine))
        Row(Modifier.fillMaxWidth().height(71.dp)) {
            tabs.forEachIndexed { i, (label, icon) ->
                val on = i == selected
                val color = if (on) c.accentInk else c.muted
                Column(
                    Modifier.weight(1f).height(71.dp).selectable(on, role = Role.Tab) { onSelect(i) },
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Icon(icon, null, Modifier.size(24.dp), color)
                    Text(
                        label,
                        style = AppTheme.type.caption.copy(
                            fontSize = 11.sp,
                            fontWeight = if (on) FontWeight.SemiBold else FontWeight.Medium,
                        ),
                        color = color,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            }
        }
    }
}

/** An icon button with the design's 44 px target. */
@Composable
fun RoundIconButton(icon: ImageVector, label: String, onClick: () -> Unit, tint: Color = AppTheme.colors.text, size: Dp = 44.dp, iconSize: Dp = 22.dp) {
    Box(
        Modifier.size(size).clip(CircleShape).clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) { Icon(icon, null, Modifier.size(iconSize), tint) }
}

@Composable
fun Divider() = Box(Modifier.fillMaxWidth().height(1.dp).background(AppTheme.colors.line))

@Composable
fun Gap(width: Dp) = Box(Modifier.width(width))
