package ca.taibo.mediaplayer.library

import android.content.Context
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import ca.taibo.mediaplayer.library.db.LibraryDb

fun androidLibraryDriver(context: Context): SqlDriver = AndroidSqliteDriver(LibraryDb.Schema, context, "library.db")
