package ca.taibo.mediaplayer.db

import android.content.Context
import app.cash.sqldelight.driver.android.AndroidSqliteDriver

/** Opens the library in the app's private database folder, creating or migrating it. */
fun openMediaLibrary(context: Context, name: String = "media.db"): MediaLibrary =
    MediaLibrary(MediaDatabase(AndroidSqliteDriver(MediaDatabase.Schema, context, name)))
