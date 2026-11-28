package ca.taibo.mediaplayer.app

import ca.taibo.mediaplayer.plugin.PluginJson
import ca.taibo.mediaplayer.plugin.PluginManifest
import ca.taibo.mediaplayer.runtime.InstalledPlugin
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

internal class BundledPlugin(val folder: String, val manifestBase64: String, val sourceBase64: String)

const val BUNDLED_SCHEME = "bundled:"

/** Plugins that ship with the app, ready to install without hosting them anywhere. */
@OptIn(ExperimentalEncodingApi::class)
val bundledPlugins: List<InstalledPlugin> by lazy {
    bundledPluginSources.map {
        val manifest = PluginJson.decodeFromString(PluginManifest.serializer(), Base64.decode(it.manifestBase64).decodeToString())
        InstalledPlugin("$BUNDLED_SCHEME${it.folder}", manifest, Base64.decode(it.sourceBase64).decodeToString())
    }
}
