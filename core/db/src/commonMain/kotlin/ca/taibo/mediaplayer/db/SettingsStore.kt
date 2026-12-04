package ca.taibo.mediaplayer.db

/** Settings, as text by key. */
interface SettingsStore {
    fun setting(key: String): String?

    /** Saves [value] under [key]; null removes it. */
    fun saveSetting(key: String, value: String?)
}

internal class SqlSettings(rows: LibraryRows) : SqlStore(rows), SettingsStore {
    override fun setting(key: String): String? = settings.setting(key).executeAsOneOrNull()

    override fun saveSetting(key: String, value: String?) {
        if (value == null) settings.removeSetting(key) else settings.saveSetting(key, value)
    }
}
