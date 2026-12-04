import org.gradle.api.Project
import org.gradle.api.provider.Provider
import java.security.MessageDigest

/**
 * A service key the app ships with, such as `TMDB_API_KEY`: from the environment, else from the
 * gitignored local.properties, else empty, which leaves that service off. Only the characters
 * keys and tokens use pass, so a key can't break the generated source.
 */
fun Project.apiKey(name: String): Provider<String> =
    rawKey(name).map { key -> key.filter { it.isLetterOrDigit() || it in "._-" } }

private fun Project.rawKey(name: String): Provider<String> {
    val local = providers.fileContents(rootProject.layout.projectDirectory.file("local.properties")).asText.map { text ->
        localProperty(text, name).orEmpty()
    }
    return providers.environmentVariable(name).orElse(local).orElse("").map { it.trim() }
}

/**
 * [name]'s value in a local.properties file, as written. java.util.Properties would treat a
 * backslash as an escape and drop it, which breaks secrets that contain one.
 */
internal fun localProperty(text: String, name: String): String? = text.lineSequence()
    .map { it.trimStart() }
    .filterNot { it.isEmpty() || it.startsWith("#") || it.startsWith("!") }
    .mapNotNull { line ->
        val at = line.indexOfFirst { it == '=' || it == ':' }.takeIf { it > 0 } ?: return@mapNotNull null
        line.substring(0, at).trim() to line.substring(at + 1).trim()
    }
    .lastOrNull { it.first == name }
    ?.second

/** The TMDB key, a v3 key or a v4 token; empty leaves the video catalog off. */
fun Project.tmdbApiKey(): Provider<String> = apiKey("TMDB_API_KEY")

/** The OpenSubtitles key; empty leaves online subtitles off. */
fun Project.openSubtitlesApiKey(): Provider<String> = apiKey("OPENSUBTITLES_API_KEY")

/** A hex SHA-256 of [text], to track a secret as a task input without recording it. */
fun sha256(text: String): String =
    MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
