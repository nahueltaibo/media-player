package ca.taibo.mediaplayer.ui.design

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

/** What a screen shows before it has anything: what will go here, and the one way to fill it. */
@Composable
fun EmptyState(
    icon: ImageVector,
    title: String,
    body: String,
    modifier: Modifier = Modifier,
    action: String? = null,
    onAction: () -> Unit = {},
) {
    val c = AppTheme.colors
    Column(
        modifier.fillMaxWidth().padding(horizontal = Space.xxl, vertical = Space.xl),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(Space.s),
    ) {
        Icon(icon, contentDescription = null, tint = c.muted, modifier = Modifier.size(40.dp))
        Text(title, style = AppTheme.type.section, color = c.text, textAlign = TextAlign.Center)
        Text(body, style = AppTheme.type.body, color = c.muted, textAlign = TextAlign.Center)
        if (action != null) {
            Button(onClick = onAction, modifier = Modifier.padding(top = Space.s).focusRing()) { Text(action) }
        }
    }
}
