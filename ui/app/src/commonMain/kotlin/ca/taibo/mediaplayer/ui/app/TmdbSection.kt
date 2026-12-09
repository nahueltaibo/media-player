package ca.taibo.mediaplayer.ui.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import ca.taibo.mediaplayer.video.TmdbAccess
import ca.taibo.mediaplayer.video.TmdbKeySource
import ca.taibo.mediaplayer.ui.design.AppTheme
import ca.taibo.mediaplayer.ui.design.focusRing
import ca.taibo.mediaplayer.ui.design.Space
import ca.taibo.mediaplayer.ui.design.textEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Which TMDB key names movies and shows, and a field to use one's own instead. */
@Composable
internal fun TmdbSection(tmdb: TmdbAccess) {
    val c = AppTheme.colors
    var source by remember { mutableStateOf<TmdbKeySource?>(null) }
    var key by remember { mutableStateOf("") }
    var message by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) { source = withContext(Dispatchers.IO) { tmdb.source() } }

    fun save(value: String?) = scope.launch {
        message = withContext(Dispatchers.IO) {
            runCatching {
                tmdb.save(value)
                source = tmdb.source()
                key = ""
                if (value.isNullOrBlank()) null else "Saved."
            }.getOrElse { it.message ?: "That didn't work." }
        }
    }

    Text("Movies and TV", style = AppTheme.type.label, color = c.muted, modifier = Modifier.padding(top = Space.s))
    Text(
        when (source) {
            TmdbKeySource.Saved -> "Names, posters and plots come from TMDB, with your key."
            TmdbKeySource.BuiltIn -> "Names, posters and plots come from TMDB, with the app's key."
            TmdbKeySource.None -> "No TMDB key, so movies and shows are named from their files. Add a key to look them up."
            null -> ""
        },
        style = AppTheme.type.body,
        color = c.text,
    )
    if (tmdb.keyRefused) {
        Text("TMDB refused this key, so nothing new is being named. Save a working key.", style = AppTheme.type.body, color = c.accentInk)
    }
    if (tmdb.canSave) {
        OutlinedTextField(
            key, { key = it }, label = { Text("Your TMDB API key or read token") }, singleLine = true,
            placeholder = { if (source == TmdbKeySource.Saved) Text("Saved; type to replace") },
            visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth().textEntry(),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            Button(modifier = Modifier.focusRing(), onClick = { save(key) }, enabled = key.isNotBlank()) { Text("Save key") }
            if (source == TmdbKeySource.Saved) OutlinedButton(onClick = { save(null) }) { Text("Remove your key") }
        }
    } else {
        Text("This system has no key store the app can use, so a TMDB key can't be saved.", style = AppTheme.type.caption, color = c.muted)
    }
    message?.let { Text(it, style = AppTheme.type.body, color = c.accentInk) }
}
