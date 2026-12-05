package ca.taibo.mediaplayer.ui.design

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp

/** Card shapes, each matching what the market leader uses for that kind of item. */
enum class CardStyle(val width: Dp, val aspect: Float) {
    /** Albums, playlists, books. */
    Square(148.dp, 1f),

    /** Movies and shows: 2:3 posters. */
    Poster(120.dp, 2f / 3f),

    /** Artists. */
    Circle(120.dp, 1f),

    /** Episodes and "continue watching": 16:9 stills. */
    Wide(220.dp, 16f / 9f),
}

private val cardCorner = RoundedCornerShape(8.dp)

private fun CardStyle.shape(): Shape = if (this == CardStyle.Circle) CircleShape else cardCorner

/**
 * One item on a shelf. [artwork] draws the picture; without it the card shows a tinted tile with
 * the title's first letter, so items without art still look deliberate.
 */
@Composable
fun MediaCard(
    title: String,
    subtitle: String?,
    style: CardStyle,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    artwork: (@Composable () -> Unit)? = null,
    /** Opens the card's menu, on a long press or a right-click; see [itemClicks]. */
    onMenu: ((DpOffset?) -> Unit)? = null,
    /** Picks the card while selecting; see [itemClicks]. */
    onSelect: ((SelectGesture) -> Unit)? = null,
    /** Whether the card is picked, while a selection is under way; null otherwise. */
    selected: Boolean? = null,
) {
    val c = AppTheme.colors
    val clicks = if (onMenu != null) {
        Modifier.itemClicks(onClick, onMenu, onSelect, selecting = selected != null)
    } else {
        Modifier.clickable(onClick = onClick)
    }
    Column(
        modifier.width(style.scaledWidth).clip(cardCorner).then(clicks),
        horizontalAlignment = if (style == CardStyle.Circle) Alignment.CenterHorizontally else Alignment.Start,
    ) {
        Box(
            Modifier.fillMaxWidth().aspectRatio(style.aspect).clip(style.shape()).background(c.surface2),
            contentAlignment = Alignment.Center,
        ) {
            if (artwork != null) {
                artwork()
            } else {
                Box(Modifier.matchParentSize().background(placeholderBrush(title, c)))
                Text(title.trim().take(1).uppercase(), style = AppTheme.type.display, color = c.text.copy(alpha = 0.7f))
            }
            if (selected != null) SelectMark(selected, Modifier.align(Alignment.TopEnd).padding(Space.xs))
        }
        Text(
            title,
            style = AppTheme.type.title,
            color = c.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = Space.s),
        )
        if (subtitle != null) {
            Text(subtitle, style = AppTheme.type.caption, color = c.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/**
 * The check in a picked item's corner while selecting, and an empty ring on the rest, as photo
 * galleries show them.
 */
@Composable
fun SelectMark(selected: Boolean, modifier: Modifier = Modifier) {
    val c = AppTheme.colors
    Box(modifier.size(24.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.35f)), contentAlignment = Alignment.Center) {
        Icon(
            if (selected) Icons.Filled.CheckCircle else Icons.Filled.RadioButtonUnchecked,
            contentDescription = if (selected) "Selected" else "Not selected",
            tint = if (selected) c.accent else Color.White,
            modifier = Modifier.size(22.dp),
        )
    }
}

/** A grey stand-in for a card while its shelf loads, or to show where items will appear. */
@Composable
fun SkeletonCard(style: CardStyle, modifier: Modifier = Modifier) {
    val c = AppTheme.colors
    val width = style.scaledWidth
    Column(modifier.width(width)) {
        Box(Modifier.fillMaxWidth().aspectRatio(style.aspect).clip(style.shape()).background(c.skeleton))
        Box(Modifier.padding(top = Space.s).width(width * 0.7f).height(12.dp).clip(CircleShape).background(c.skeleton))
        Box(Modifier.padding(top = Space.xs).width(width * 0.45f).height(10.dp).clip(CircleShape).background(c.skeleton))
    }
}

/** A titled horizontal row of cards: the building block of every home screen. */
@Composable
fun Shelf(title: String, modifier: Modifier = Modifier, content: LazyListScope.() -> Unit) {
    Column(modifier.fillMaxWidth()) {
        Text(
            title,
            style = AppTheme.type.section,
            color = AppTheme.colors.text,
            modifier = Modifier.padding(horizontal = Space.screen, vertical = Space.m),
        )
        LazyRow(
            contentPadding = PaddingValues(horizontal = Space.screen),
            horizontalArrangement = Arrangement.spacedBy(Space.m),
            content = content,
        )
    }
}

// A stable tint per title, so the same album always gets the same placeholder colour.
private fun placeholderBrush(title: String, c: AppColors): Brush {
    val hues = listOf(0xFF3B5B7A, 0xFF6B4A7A, 0xFF7A5A3B, 0xFF3B7A63, 0xFF7A3B4A, 0xFF4A4F7A)
    val base = androidx.compose.ui.graphics.Color(hues[(title.hashCode() and 0x7fffffff) % hues.size])
    val tint = if (c.isDark) base.copy(alpha = 0.55f) else base.copy(alpha = 0.3f)
    return Brush.linearGradient(listOf(tint, c.surface2))
}
