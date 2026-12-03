package ca.taibo.mediaplayer.ui.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import ca.taibo.mediaplayer.playback.ListenSettings
import ca.taibo.mediaplayer.streaming.PodcastIndexAccess
import ca.taibo.mediaplayer.streaming.TmdbKeySource
import ca.taibo.mediaplayer.ui.design.AppTheme
import ca.taibo.mediaplayer.ui.design.Space
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Podcast settings: skip silence where the player has it, and the Podcast Index keys behind Trending. */
@Composable
internal fun ListenSection(services: AppServices) {
    val c = AppTheme.colors
    val settings = remember(services) { ListenSettings(services.library) }
    val scope = rememberCoroutineScope()
    Text("Listen", style = AppTheme.type.label, color = c.muted, modifier = Modifier.padding(top = Space.s))
    if (services.player.skipSilenceSupported) {
        var skipSilence by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) { skipSilence = withContext(Dispatchers.IO) { settings.skipSilence } }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Skip silence", style = AppTheme.type.body, color = c.text)
                Text("Podcasts and books skip quiet stretches. Music never does.", style = AppTheme.type.caption, color = c.muted)
            }
            Switch(checked = skipSilence, onCheckedChange = { on ->
                skipSilence = on
                scope.launch(Dispatchers.IO) { settings.skipSilence = on }
                services.player.setSkipSilence(on)
            })
        }
    }
    services.podcastIndex?.let { PodcastIndexKeys(it) }
}

@Composable
private fun PodcastIndexKeys(access: PodcastIndexAccess) {
    val c = AppTheme.colors
    var source by remember { mutableStateOf<TmdbKeySource?>(null) }
    var key by remember { mutableStateOf("") }
    var secret by remember { mutableStateOf("") }
    var message by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) { source = withContext(Dispatchers.IO) { access.source() } }

    fun save(k: String?, s: String?) = scope.launch {
        message = withContext(Dispatchers.IO) {
            runCatching {
                access.save(k, s)
                source = access.source()
                key = ""
                secret = ""
                if (k.isNullOrBlank()) null else "Saved."
            }.getOrElse { it.message ?: "That didn't work." }
        }
    }

    Text(
        when (source) {
            TmdbKeySource.Saved -> "Trending podcasts come from Podcast Index, with your key."
            TmdbKeySource.BuiltIn -> "Trending podcasts come from Podcast Index, with the app's key."
            TmdbKeySource.None -> "No Podcast Index key, so there's no Trending row. Search works without one."
            null -> ""
        },
        style = AppTheme.type.body,
        color = c.text,
    )
    if (access.canSave) {
        OutlinedTextField(
            key, { key = it }, label = { Text("Podcast Index API key") }, singleLine = true,
            placeholder = { if (source == TmdbKeySource.Saved) Text("Saved; type to replace") },
            visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            secret, { secret = it }, label = { Text("Podcast Index API secret") }, singleLine = true,
            visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            Button(onClick = { save(key, secret) }, enabled = key.isNotBlank() && secret.isNotBlank()) { Text("Save keys") }
            if (source == TmdbKeySource.Saved) OutlinedButton(onClick = { save(null, null) }) { Text("Remove your keys") }
        }
    } else {
        Text("This system has no key store the app can use, so Podcast Index keys can't be saved.", style = AppTheme.type.caption, color = c.muted)
    }
    message?.let { Text(it, style = AppTheme.type.body, color = c.accentInk) }
}
