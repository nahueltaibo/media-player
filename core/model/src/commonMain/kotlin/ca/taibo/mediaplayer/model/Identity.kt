package ca.taibo.mediaplayer.model

import kotlin.math.abs

private val bracketed = Regex("""[(\[][^)\]]*[)\]]""")
private val featuring = Regex("""\s+(feat\.?|ft\.?|featuring)\s+.*$""")
private val versionSuffix = Regex("""\s+-\s+.*(remaster|version|edit|mix).*$""")
private val nonWord = Regex("""[^\p{L}\p{N}]+""")

private val accents = mapOf(
    'á' to 'a', 'à' to 'a', 'ä' to 'a', 'â' to 'a', 'ã' to 'a', 'å' to 'a',
    'é' to 'e', 'è' to 'e', 'ë' to 'e', 'ê' to 'e',
    'í' to 'i', 'ì' to 'i', 'ï' to 'i', 'î' to 'i',
    'ó' to 'o', 'ò' to 'o', 'ö' to 'o', 'ô' to 'o', 'õ' to 'o', 'ø' to 'o',
    'ú' to 'u', 'ù' to 'u', 'ü' to 'u', 'û' to 'u',
    'ñ' to 'n', 'ç' to 'c',
)

/** Lowercase, no accents, no "(Remastered)" or "feat. X", words joined by single spaces. */
fun normalizeName(value: String): String =
    value.lowercase()
        .map { accents[it] ?: it }.joinToString("")
        .replace(bracketed, " ")
        .replace(featuring, "")
        .replace(versionSuffix, "")
        .replace(nonWord, " ")
        .trim()

const val DURATION_TOLERANCE_MS = 3_000L

/**
 * Same recording when the strongest key both songs carry agrees:
 * MusicBrainz ID, then ISRC, then normalized artist + title with close durations.
 */
fun Song.isSameRecordingAs(other: Song): Boolean {
    if (mbid != null && other.mbid != null) return mbid == other.mbid
    if (isrc != null && other.isrc != null) return isrc.equals(other.isrc, ignoreCase = true)
    val artistA = artist ?: return false
    val artistB = other.artist ?: return false
    if (normalizeName(title) != normalizeName(other.title)) return false
    if (normalizeName(artistA) != normalizeName(artistB)) return false
    val a = durationMs
    val b = other.durationMs
    return a == null || b == null || abs(a - b) <= DURATION_TOLERANCE_MS
}
