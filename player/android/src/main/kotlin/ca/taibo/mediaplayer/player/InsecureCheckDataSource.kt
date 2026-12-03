package ca.taibo.mediaplayer.player

import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import ca.taibo.mediaplayer.streaming.InsecureConnectionException
import java.io.IOException

/**
 * Says so when an episode's address, upgraded from http to https because the app allows no
 * cleartext, fails to open: the row then reads "This episode needs an insecure connection".
 * [upgraded] tells such addresses apart.
 */
class InsecureCheckDataSource(private val upstream: DataSource, private val upgraded: (String) -> Boolean) : DataSource by upstream {
    override fun open(dataSpec: DataSpec): Long = try {
        upstream.open(dataSpec)
    } catch (e: IOException) {
        if (e !is InsecureConnectionException && upgraded(dataSpec.uri.toString())) throw InsecureConnectionException(e) else throw e
    }

    class Factory(private val upstream: DataSource.Factory, private val upgraded: (String) -> Boolean) : DataSource.Factory {
        override fun createDataSource(): DataSource = InsecureCheckDataSource(upstream.createDataSource(), upgraded)
    }
}
