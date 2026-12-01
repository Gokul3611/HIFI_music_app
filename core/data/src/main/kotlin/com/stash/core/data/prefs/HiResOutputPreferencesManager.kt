package com.stash.core.data.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** Singleton DataStore for the hi-res output mode, separate from other preference stores. */
private val Context.hiResOutputDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "hires_output_preferences",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

/**
 * Persists USB/standard [HiResOutputMode] via DataStore.
 *
 * [HiResOutputMode.ESP32_WIFI_DIRECT] is intentionally **session-only**: it is
 * never persisted across app restarts, and any previously stored `ESP32_WIFI_DIRECT`
 * value is coerced back to [HiResOutputMode.STANDARD] on cold launch.
 */
@Singleton
class HiResOutputPreferencesManager @Inject constructor(
    @ApplicationContext private val context: Context,
) : HiResOutputPreference {
    private val modeKey = stringPreferencesKey("mode")
    private val sessionEsp32Active = MutableStateFlow(false)

    private val persistedMode: Flow<HiResOutputMode> = context.hiResOutputDataStore.data
        .map { prefs ->
            val stored = prefs[modeKey]
                ?.let { raw -> HiResOutputMode.entries.firstOrNull { it.name == raw } }
                ?: HiResOutputMode.STANDARD
            if (stored == HiResOutputMode.ESP32_WIFI_DIRECT) {
                HiResOutputMode.STANDARD
            } else {
                stored
            }
        }

    override val mode: Flow<HiResOutputMode> = combine(persistedMode, sessionEsp32Active) { base, esp32 ->
        if (esp32) HiResOutputMode.ESP32_WIFI_DIRECT else base
    }.distinctUntilChanged()

    override suspend fun setMode(mode: HiResOutputMode) {
        if (mode == HiResOutputMode.ESP32_WIFI_DIRECT) {
            sessionEsp32Active.value = true
        } else {
            sessionEsp32Active.value = false
            context.hiResOutputDataStore.edit { prefs -> prefs[modeKey] = mode.name }
        }
    }
}
