package ca.taibo.mediaplayer.app.update

/** Where the app looks for new versions: the public repo CI copies every release to. */
const val DEFAULT_UPDATE_FEED = "https://api.github.com/repos/nahueltaibo/media-player-releases/releases/latest"

/** One file of a release. [url] downloads it with no sign-in. */
data class ReleaseAsset(val name: String, val url: String, val size: Long)

/** A published build. [build] is CI's run number, the APK's versionCode and the last part of the version. */
data class Release(val tag: String, val build: Int, val notes: String, val assets: List<ReleaseAsset>) {
    /** As people see it, such as "0.2.215". */
    val version get() = tag.removePrefix("v")
}

/** The build number in a tag such as "v0.2.215", the number after the last dot; null for other tags. */
fun buildNumberOf(tag: String): Int? = tag.substringAfterLast('.').toIntOrNull()

/**
 * Reads GitHub's answer for one release. A release whose tag carries no build number, a draft or a
 * pre-release reads as null, since none of them is an update.
 */
fun parseRelease(json: String): Release? {
    val root = Json.parse(json) as? Map<*, *> ?: return null
    if (root["draft"] == true || root["prerelease"] == true) return null
    val tag = root["tag_name"] as? String ?: return null
    val build = buildNumberOf(tag) ?: return null
    val assets = (root["assets"] as? List<*>).orEmpty().mapNotNull { a ->
        val asset = a as? Map<*, *> ?: return@mapNotNull null
        val name = asset["name"] as? String ?: return@mapNotNull null
        val url = asset["browser_download_url"] as? String ?: return@mapNotNull null
        ReleaseAsset(name, url, (asset["size"] as? Double)?.toLong() ?: -1L)
    }
    return Release(tag, build, root["body"] as? String ?: "", assets)
}

/** Which of a release's files this install takes. */
enum class UpdateTarget {
    /** The APK for 64-bit phones (arm64, and x86_64 emulators). */
    Android64,

    /** The APK for 32-bit ARM tablets, as the Fire HD 8. */
    Android32,

    /** The Windows installer. */
    Windows,
    ;

    fun pick(release: Release): ReleaseAsset? = release.assets.firstOrNull { asset ->
        val name = asset.name.lowercase()
        when (this) {
            Android64 -> name.endsWith(".apk") && !name.endsWith("-32bit.apk")
            Android32 -> name.endsWith("-32bit.apk")
            Windows -> name.endsWith(".msi")
        }
    }
}
