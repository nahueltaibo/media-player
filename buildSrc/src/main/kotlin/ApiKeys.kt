import org.gradle.api.Project
import org.gradle.api.provider.Provider
import java.security.MessageDigest
import java.util.Properties

/**
 * The TMDB key the app ships with: `TMDB_API_KEY` from the environment, else from the
 * gitignored local.properties, else empty, which leaves the video catalog off. Only the
 * characters a v3 key or a v4 token use pass, so the key can't break the generated source.
 */
fun Project.tmdbApiKey(): Provider<String> {
    val local = providers.fileContents(rootProject.layout.projectDirectory.file("local.properties")).asText.map { text ->
        Properties().apply { load(text.reader()) }.getProperty("TMDB_API_KEY").orEmpty()
    }
    return providers.environmentVariable("TMDB_API_KEY").orElse(local).orElse("")
        .map { key -> key.trim().filter { it.isLetterOrDigit() || it in "._-" } }
}

/** A hex SHA-256 of [text], to track a secret as a task input without recording it. */
fun sha256(text: String): String =
    MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
