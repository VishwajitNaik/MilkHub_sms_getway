package com.milkhub.smsgateway.utils

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.milkhub.smsgateway.models.OwnerInfo

class PreferenceManager(context: Context) {

    private var prefs: SharedPreferences

    init {
        try {
            prefs = createEncryptedPrefs(context)
        } catch (e: Exception) {
            Log.e("PreferenceManager", "Failed to initialize EncryptedSharedPreferences", e)
            // If encryption fails (common on Android 12/13), clear and recreate
            context.getSharedPreferences("secure_prefs", Context.MODE_PRIVATE).edit().clear().apply()
            prefs = try {
                createEncryptedPrefs(context)
            } catch (e2: Exception) {
                // Fallback to regular prefs if encryption is completely broken on device
                context.getSharedPreferences("secure_prefs_fallback", Context.MODE_PRIVATE)
            }
        }
    }

    private fun createEncryptedPrefs(context: Context): SharedPreferences {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()

        return EncryptedSharedPreferences.create(
            context,
            "secure_prefs",
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    fun saveAuthToken(token: String) {
        prefs.edit().putString("auth_token", token).apply()
    }

    fun getAuthToken(): String? {
        return prefs.getString("auth_token", null)
    }

    fun saveOwnerInfo(owner: OwnerInfo) {
        prefs.edit()
            .putString("owner_name", owner.name)
            .putString("owner_phone", owner.phone)
            .putString("owner_dairy", owner.dairyName)
            .putInt("owner_register", owner.registerNo)
            .apply()
    }

    fun getOwnerName(): String? = prefs.getString("owner_name", null)
    fun getOwnerPhone(): String? = prefs.getString("owner_phone", null)
    fun getOwnerDairy(): String? = prefs.getString("owner_dairy", null)

    fun saveFcmToken(token: String) {
        prefs.edit().putString("fcm_token", token).apply()
    }

    fun getFcmToken(): String? {
        return prefs.getString("fcm_token", null)
    }

    fun clear() {
        prefs.edit().clear().apply()
    }

    fun isLoggedIn(): Boolean = getAuthToken() != null
}