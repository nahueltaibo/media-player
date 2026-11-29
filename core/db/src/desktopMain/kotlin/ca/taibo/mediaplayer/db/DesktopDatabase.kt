package ca.taibo.mediaplayer.db

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import java.io.File
import java.util.Properties

/** Opens the library at [file], creating or migrating it. A null [file] keeps it in memory. */
fun openMediaLibrary(file: File?): MediaLibrary {
    file?.parentFile?.mkdirs()
    val url = if (file == null) JdbcSqliteDriver.IN_MEMORY else "jdbc:sqlite:${file.absolutePath}"
    val driver = JdbcSqliteDriver(url, Properties(), MediaDatabase.Schema)
    return MediaLibrary(MediaDatabase(driver))
}
