package ca.taibo.mediaplayer.app.update

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLConnection

/**
 * Reads the release feed and downloads updates with java.net. GitHub wants a User-Agent. A file:
 * URL also works, which QA uses to serve a release from the device itself.
 */
class UrlReleaseHttp(private val userAgent: String = "MediaPlayer-Updater") : ReleaseHttp {
    override suspend fun text(url: String): String = withContext(Dispatchers.IO) {
        open(url).let { c -> c.getInputStream().use { it.readBytes().decodeToString() } }
    }

    override suspend fun download(url: String, file: String, onProgress: (Float?) -> Unit) = withContext(Dispatchers.IO) {
        val target = File(file)
        target.parentFile?.mkdirs()
        // Written beside the target, then renamed, so a half download is never installed.
        val part = File(target.path + ".part")
        val c = open(url)
        val total = c.contentLengthLong
        c.getInputStream().use { input ->
            part.outputStream().use { out ->
                val buffer = ByteArray(1 shl 16)
                var done = 0L
                var reported = -1
                while (true) {
                    coroutineContext.ensureActive()
                    val n = input.read(buffer)
                    if (n < 0) break
                    out.write(buffer, 0, n)
                    done += n
                    val percent = if (total > 0) (done * 100 / total).toInt() else -1
                    if (percent != reported) {
                        reported = percent
                        onProgress(if (total > 0) done.toFloat() / total else null)
                    }
                }
                if (total > 0 && done != total) throw IOException("Download ended at $done of $total bytes")
            }
        }
        target.delete()
        if (!part.renameTo(target)) throw IOException("Couldn't save $target")
    }

    private fun open(url: String): URLConnection {
        val c = URI(url).toURL().openConnection()
        c.connectTimeout = 20_000
        c.readTimeout = 60_000
        if (c is HttpURLConnection) {
            c.instanceFollowRedirects = true
            c.setRequestProperty("User-Agent", userAgent)
            c.setRequestProperty("Accept", if (url.contains("api.github.com")) "application/vnd.github+json" else "*/*")
            val code = c.responseCode
            if (code !in 200..299) throw IOException("HTTP $code from ${URI(url).host}")
        }
        return c
    }
}
