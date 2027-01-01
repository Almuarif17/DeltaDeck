package com.deltadeck.manager

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** A publisher link that the user has explicitly asked DeltaDeck to keep watching. */
data class SavedLinkSource(val url: String, val label: String)

private val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(name = "settings")

/** Saves the Client ID as plain text (it is not a secret) and the token only in encrypted form. */
class SettingsStore(context: Context) {
    private val dataStore = context.applicationContext.settingsDataStore

    suspend fun clientId(): String = dataStore.data.first()[CLIENT_ID].orEmpty()

    suspend fun saveClientId(clientId: String) {
        dataStore.edit { it[CLIENT_ID] = clientId }
    }

    /** The decrypted token, or null when there is none or it can't be decrypted. */
    suspend fun token(): String? = withContext(Dispatchers.IO) {
        dataStore.data.first()[ENCRYPTED_TOKEN]?.let(TokenCipher::decrypt)
    }

    suspend fun saveToken(token: String) {
        val encrypted = withContext(Dispatchers.IO) { TokenCipher.encrypt(token) }
        dataStore.edit { it[ENCRYPTED_TOKEN] = encrypted }
    }

    suspend fun clearToken() {
        dataStore.edit { it.remove(ENCRYPTED_TOKEN) }
    }

    /** Optional owner-hosted index; blank means the frozen central index. */
    suspend fun customIndexUrl(): String =
        dataStore.data.first()[CUSTOM_INDEX_URL].orEmpty()

    suspend fun saveCustomIndexUrl(url: String) {
        dataStore.edit { it[CUSTOM_INDEX_URL] = url.trim() }
    }

    suspend fun clearCustomIndexUrl() {
        dataStore.edit { it.remove(CUSTOM_INDEX_URL) }
    }

    /** Saved sources are plain, user-visible URLs, never the encrypted GitHub token. */
    suspend fun savedLinkSources(): List<SavedLinkSource> {
        val raw = dataStore.data.first()[SAVED_LINK_SOURCES] ?: return emptyList()
        return try {
            val array = JSONArray(raw)
            buildList {
                for (index in 0 until array.length()) {
                    val item = array.optJSONObject(index) ?: continue
                    val url = item.optString("url").trim()
                    if (url.isNotEmpty()) {
                        add(
                            SavedLinkSource(
                                url = url,
                                label = item.optString("label").ifBlank { url },
                            )
                        )
                    }
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    suspend fun saveSavedLinkSources(sources: List<SavedLinkSource>) {
        val array = JSONArray()
        sources.forEach { source ->
            array.put(
                JSONObject()
                    .put("url", source.url)
                    .put("label", source.label),
            )
        }
        dataStore.edit { it[SAVED_LINK_SOURCES] = array.toString() }
    }

    /** Background checks are opt-in; the launch quick-check remains independent of this toggle. */
    suspend fun autoCheckEnabled(): Boolean =
        dataStore.data.first()[AUTO_CHECK_ENABLED] == true

    suspend fun saveAutoCheckEnabled(enabled: Boolean) {
        dataStore.edit { it[AUTO_CHECK_ENABLED] = enabled }
    }

    /** Zero means that no successful source check has been recorded yet. */
    suspend fun lastCheckSuccessMs(): Long =
        dataStore.data.first()[LAST_CHECK_SUCCESS_MS] ?: 0L

    /** Called only after loadAppUpdatesWithSources has completed successfully. */
    suspend fun recordCheckSuccess() {
        withContext(Dispatchers.IO) {
            dataStore.edit { it[LAST_CHECK_SUCCESS_MS] = System.currentTimeMillis() }
        }
    }

    private companion object {
        val CLIENT_ID = stringPreferencesKey("client_id")
        val ENCRYPTED_TOKEN = stringPreferencesKey("encrypted_token")
        val CUSTOM_INDEX_URL = stringPreferencesKey("custom_index_url")
        val SAVED_LINK_SOURCES = stringPreferencesKey("saved_link_sources")
        val AUTO_CHECK_ENABLED = booleanPreferencesKey("auto_check_enabled")
        val LAST_CHECK_SUCCESS_MS = longPreferencesKey("last_check_success_ms")
    }
}
