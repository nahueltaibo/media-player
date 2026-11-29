package ca.taibo.mediaplayer.library

import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import ca.taibo.mediaplayer.library.db.LibraryDb
import java.io.File

/** A file-backed library database, created on first use. Pass null for an in-memory one. */
fun desktopLibraryDriver(file: File?): SqlDriver {
    val url = if (file == null) JdbcSqliteDriver.IN_MEMORY else "jdbc:sqlite:${file.absolutePath}"
    file?.parentFile?.mkdirs()
    val fresh = file == null || !file.exists()
    return JdbcSqliteDriver(url).also { if (fresh) LibraryDb.Schema.create(it) }
}
