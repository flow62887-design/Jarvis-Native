package com.jarvisvoice.app.security

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.jarvisvoice.app.util.JarvisLog

/**
 * Encrypted storage for secrets (defect 9).
 *
 * The user's Gemini API key used to live in a plain `SharedPreferences`
 * file, was auto-backed-up to Google Drive, and was even pasted into a
 * WebSocket URL by one of the old connection strategies. Here it lives only
 * in [EncryptedSharedPreferences] (AES256_SIV keys, AES256_GCM values) under
 * the file name [SECURE_PREFS_NAME].
 *
 * The file name is load-bearing: `res/xml/backup_rules.xml` excludes
 * exactly `jarvis_secure_prefs.xml` from auto-backup — do not rename it.
 * Likewise `res/xml/data_extraction_rules.xml` must keep excluding it.
 *
 * The key is entered by the user inside the app and stored encrypted only.
 * No API key, token or password value is ever written in code, docs, tests
 * or logs. Crypto failures are logged via [JarvisLog] and surface as
 * `null` / no-op — they are never thrown raw to the UI.
 */
class SecureKeyStore(context: Context) {

    companion object {
        /** Encrypted prefs file name — excluded from backups, do not change. */
        const val SECURE_PREFS_NAME = "jarvis_secure_prefs"

        private const val KEY_API_KEY = "apiKey"
    }

    private val appContext: Context = context.applicationContext

    /**
     * Lazily created encrypted prefs. `null` only if the AndroidKeyStore /
     * EncryptedSharedPreferences setup itself failed (e.g. a broken keystore
     * on a rooted or corrupted device); every accessor tolerates that.
     */
    private val prefs: SharedPreferences? by lazy {
        try {
            val masterKey = MasterKey.Builder(appContext)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                appContext,
                SECURE_PREFS_NAME,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
            )
        } catch (e: Exception) {
            JarvisLog.e("SecureKeyStore", "failed to open encrypted preferences", e)
            null
        }
    }

    /** Returns the stored Gemini API key, or `null` if none is stored. */
    fun getApiKey(): String? = getString(KEY_API_KEY)

    /** Stores the Gemini API key, encrypted at rest. No-op if storage failed. */
    fun setApiKey(key: String) {
        putString(KEY_API_KEY, key)
    }

    /** Removes the stored Gemini API key. */
    fun clearApiKey() {
        try {
            prefs?.edit()?.remove(KEY_API_KEY)?.apply()
        } catch (e: Exception) {
            JarvisLog.e("SecureKeyStore", "failed to clear API key", e)
        }
    }

    /** Returns a stored string value, or `null` if absent or storage failed. */
    fun getString(key: String): String? {
        return try {
            prefs?.getString(key, null)
        } catch (e: Exception) {
            JarvisLog.e("SecureKeyStore", "failed to read key '$key'", e)
            null
        }
    }

    /** Stores a string value, encrypted at rest. No-op if storage failed. */
    fun putString(key: String, value: String) {
        try {
            prefs?.edit()?.putString(key, value)?.apply()
        } catch (e: Exception) {
            JarvisLog.e("SecureKeyStore", "failed to write key '$key'", e)
        }
    }
}
