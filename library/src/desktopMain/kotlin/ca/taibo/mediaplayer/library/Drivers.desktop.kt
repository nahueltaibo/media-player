package ca.taibo.mediaplayer.library

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import ca.taibo.mediaplayer.library.db.LibraryDb
import java.io.File

/** A file-backed library database, created or migrated on open. Pass null for an in-memory one. */
fun desktopLibraryDriver(file: File?): SqlDriver {
    val url = if (file == null) JdbcSqliteDriver.IN_MEMORY else "jdbc:sqlite:${file.absolutePath}"
    file?.parentFile?.mkdirs()
    val fresh = file == null || !file.exists()
    val schema = LibraryDb.Schema
    return JdbcSqliteDriver(url).also { driver ->
        if (fresh) {
            schema.create(driver)
        } else {
            // Files from before migrations existed were created at version 1 without recording it.
            val current = driver.executeQuery(null, "PRAGMA user_version", { c -> c.next(); QueryResult.Value(c.getLong(0)) }, 0)
                .value?.takeIf { it > 0 } ?: 1
            if (current < schema.version) schema.migrate(driver, current, schema.version)
        }
        driver.execute(null, "PRAGMA user_version = ${schema.version}", 0)
    }
}
