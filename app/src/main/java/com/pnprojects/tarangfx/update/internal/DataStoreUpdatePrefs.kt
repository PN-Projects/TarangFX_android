package com.pnprojects.tarangfx.update.internal

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.pnprojects.tarangfx.update.UpdatePrefs
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.updateStore by preferencesDataStore(name = "updates")

/** Update preferences in their own DataStore file (kept apart from editor settings). */
internal class DataStoreUpdatePrefs(private val context: Context) : UpdatePrefs {
    private object K {
        val autoCheck = booleanPreferencesKey("auto_check")
        val lastCheck = longPreferencesKey("last_check")
        val snoozedVersion = stringPreferencesKey("snoozed_version")
        val snoozedUntil = longPreferencesKey("snoozed_until")
    }

    private val prefs: Flow<UpdatePrefs.Prefs> = context.updateStore.data.map { p ->
        UpdatePrefs.Prefs(
            autoCheck = p[K.autoCheck] ?: true,
            lastCheck = p[K.lastCheck] ?: 0,
            snoozedVersion = p[K.snoozedVersion] ?: "",
            snoozedUntil = p[K.snoozedUntil] ?: 0,
        )
    }

    override val autoCheck: Flow<Boolean> = prefs.map { it.autoCheck }

    override suspend fun read(): UpdatePrefs.Prefs = prefs.first()

    override suspend fun write(transform: (UpdatePrefs.Prefs) -> UpdatePrefs.Prefs) {
        context.updateStore.edit { p ->
            val cur = UpdatePrefs.Prefs(
                autoCheck = p[K.autoCheck] ?: true,
                lastCheck = p[K.lastCheck] ?: 0,
                snoozedVersion = p[K.snoozedVersion] ?: "",
                snoozedUntil = p[K.snoozedUntil] ?: 0,
            )
            val next = transform(cur)
            p[K.autoCheck] = next.autoCheck
            p[K.lastCheck] = next.lastCheck
            p[K.snoozedVersion] = next.snoozedVersion
            p[K.snoozedUntil] = next.snoozedUntil
        }
    }
}
