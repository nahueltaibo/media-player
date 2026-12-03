package ca.taibo.mediaplayer.player

import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import ca.taibo.mediaplayer.streaming.InsecureConnectionException
import ca.taibo.mediaplayer.streaming.isInsecureFailure
import java.io.IOException

/**
 * Says so when an episode's address, upgraded from http to https because the app allows no
 * cleartext, fails to connect (refused, TLS, or a redirect back to http): the row then reads "This episode needs an insecure connection".
 * [upgraded] tells such addresses apart.
 */
class InsecureCheckDataSource(private val upstream: DataSource, private val upgraded: (String) -> Boolean) : DataSource by upstream {
    override fun open(dataSpec: DataSpec): Long = try {
        upstream.open(dataSpec)
    } catch (e: IOException) {
        val insecure = e !is InsecureConnectionException && isInsecureFailure(e) && upgraded(dataSpec.uri.toString())
        if (insecure) throw InsecureConnectionException(e) else throw e
    }

    class Factory(private val upstream: DataSource.Factory, private val upgraded: (String) -> Boolean) : DataSource.Factory {
        override fun createDataSource(): DataSource = InsecureCheckDataSource(upstream.createDataSource(), upgraded)
    }
}
