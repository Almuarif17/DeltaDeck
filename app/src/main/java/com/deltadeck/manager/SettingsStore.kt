package com.deltadeck.manager

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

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

    private companion object {
        val CLIENT_ID = stringPreferencesKey("client_id")
        val ENCRYPTED_TOKEN = stringPreferencesKey("encrypted_token")
    }
}
