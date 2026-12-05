package ca.taibo.mediaplayer.ui.app

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import ca.taibo.mediaplayer.ui.design.AppTheme
import ca.taibo.mediaplayer.ui.design.Space
import ca.taibo.mediaplayer.ui.design.WindowClass

/**
 * A page's cover and the lines under it. Phones stack them, centred; big screens put the cover
 * beside the title, as album pages on Spotify and book pages on Audible do.
 */
@Composable
internal fun CoverHeader(
    url: String?,
    modifier: Modifier = Modifier,
    placeholder: ImageVector = Icons.Filled.MusicNote,
    content: @Composable ColumnScope.() -> Unit,
) {
    val window = AppTheme.window
    if (window.wide) {
        Row(
            modifier.fillMaxWidth().padding(horizontal = Space.screen, vertical = Space.l),
            verticalAlignment = Alignment.Bottom,
        ) {
            val side = if (window == WindowClass.Expanded) 232.dp else 192.dp
            Artwork(url, Modifier.size(side), RoundedCornerShape(8.dp), placeholder = placeholder)
            Column(Modifier.weight(1f).padding(start = Space.xl), content = content)
        }
    } else {
        Column(modifier.fillMaxWidth().padding(horizontal = Space.screen), horizontalAlignment = Alignment.CenterHorizontally) {
            Artwork(url, Modifier.fillMaxWidth(0.7f).aspectRatio(1f), RoundedCornerShape(8.dp), placeholder = placeholder)
            content()
        }
    }
}

/** A page title: the display size on big screens, where it heads a wide header. */
internal val pageTitle: TextStyle
    @Composable get() = if (AppTheme.window.wide) AppTheme.type.display else AppTheme.type.section

/** The widest a paragraph runs, so text stays readable in a wide window. */
internal val READABLE_WIDTH = 720.dp
