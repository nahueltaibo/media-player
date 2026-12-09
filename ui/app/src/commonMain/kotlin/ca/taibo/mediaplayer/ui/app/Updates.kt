package ca.taibo.mediaplayer.ui.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import ca.taibo.mediaplayer.app.update.UpdateState
import ca.taibo.mediaplayer.app.update.Updater
import ca.taibo.mediaplayer.ui.design.AppTheme
import ca.taibo.mediaplayer.ui.design.focusRing
import ca.taibo.mediaplayer.ui.design.Space

/** What the banner and Settings say for a state; null when there is nothing to say. */
internal fun updateText(state: UpdateState, needsRestart: Boolean): String? = when (state) {
    UpdateState.Idle -> null
    UpdateState.Checking -> "Checking for updates…"
    is UpdateState.UpToDate -> "You have the latest version."
    is UpdateState.Available -> "Version ${state.release.version} is available."
    is UpdateState.Downloading -> "Downloading ${state.release.version}" +
        (state.fraction?.let { " · ${(it * 100).toInt()}%" } ?: "…")
    is UpdateState.Ready -> "Version ${state.release.version} is ready. Restart the app to install it."
    is UpdateState.Installing ->
        if (needsRestart) "Closing to install ${state.release.version}…" else "Installing ${state.release.version}…"
    is UpdateState.Failed -> state.message
}

/** The button that moves the update on, or null where there is none. */
internal fun updateAction(state: UpdateState, needsRestart: Boolean): String? = when (state) {
    is UpdateState.Available -> "Update"
    is UpdateState.Ready -> "Restart to update"
    is UpdateState.Failed -> when {
        state.release == null -> null
        state.needsPermission -> "Try again"
        else -> "Retry"
    }
    else -> null
}

/**
 * A card over the top of the app once a newer version is out: Update downloads it; on Windows,
 * "Restart to update" then closes the app and installs it. Closing the card hides it for that version.
 */
@Composable
internal fun UpdateBanner(updater: Updater, modifier: Modifier = Modifier) {
    val state by updater.state.collectAsState()
    val dismissed by updater.dismissed.collectAsState()
    val release = when (val s = state) {
        is UpdateState.Available -> s.release
        is UpdateState.Downloading -> s.release
        is UpdateState.Ready -> s.release
        is UpdateState.Installing -> s.release
        is UpdateState.Failed -> s.release
        else -> null
    } ?: return
    if (release.build == dismissed && (state is UpdateState.Available || state is UpdateState.Failed)) return
    val c = AppTheme.colors
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = c.surface2,
        shadowElevation = 6.dp,
        modifier = modifier
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
            .padding(Space.s)
            .widthIn(max = 560.dp)
            .fillMaxWidth(),
    ) {
        Column(Modifier.padding(start = Space.l, end = Space.xs, top = Space.s, bottom = Space.s)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.SystemUpdate, contentDescription = null, tint = c.accent)
                Text(
                    updateText(state, updater.needsRestart).orEmpty(),
                    style = AppTheme.type.body,
                    color = c.text,
                    modifier = Modifier.weight(1f).padding(horizontal = Space.m),
                )
                updateAction(state, updater.needsRestart)?.let { label ->
                    Button(
                        modifier = Modifier.focusRing(),
                        onClick = updater::update,
                        colors = ButtonDefaults.buttonColors(containerColor = c.accent, contentColor = c.onAccent),
                    ) { Text(label) }
                }
                if (state is UpdateState.Available || state is UpdateState.Failed) {
                    IconButton(onClick = updater::dismiss) {
                        Icon(Icons.Filled.Close, contentDescription = "Not now", tint = c.muted)
                    }
                }
            }
            (state as? UpdateState.Downloading)?.let { d ->
                val bar = Modifier.fillMaxWidth().padding(top = Space.s, end = Space.m)
                d.fraction?.let { LinearProgressIndicator(progress = { it }, modifier = bar, color = c.accent) }
                    ?: LinearProgressIndicator(modifier = bar, color = c.accent)
            }
        }
    }
}

/** Settings' Updates part: the installed version, and a check button. */
@Composable
internal fun UpdatesSection(updater: Updater) {
    val c = AppTheme.colors
    val state by updater.state.collectAsState()
    Text("Updates", style = AppTheme.type.label, color = c.muted, modifier = Modifier.padding(top = Space.s))
    Text("Installed: ${updater.installedVersion}", style = AppTheme.type.body, color = c.text)
    updateText(state, updater.needsRestart)?.let { Text(it, style = AppTheme.type.body, color = c.text) }
    (state as? UpdateState.Downloading)?.let { d ->
        d.fraction?.let { LinearProgressIndicator(progress = { it }, modifier = Modifier.fillMaxWidth(), color = c.accent) }
            ?: LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = c.accent)
    }
    Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
        updateAction(state, updater.needsRestart)?.let { label -> Button(onClick = updater::update) { Text(label) } }
        val busy = state is UpdateState.Checking || state is UpdateState.Downloading || state is UpdateState.Installing
        if (state !is UpdateState.Ready) OutlinedButton(onClick = { updater.check() }, enabled = !busy) { Text("Check for updates") }
    }
    Text(
        if (updater.checksOnItsOwn) "The app checks GitHub for new versions every few hours." else "This build checks only when asked.",
        style = AppTheme.type.caption,
        color = c.muted,
    )
}
