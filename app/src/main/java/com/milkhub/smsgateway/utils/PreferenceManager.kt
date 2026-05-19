package com.milkhub.smsgateway.utils

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.milkhub.smsgateway.models.OwnerInfo

class PreferenceManager(context: Context) {

    private val prefs: SharedPreferences

    init {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()

        prefs = EncryptedSharedPreferences.create(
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

    fun clear() {
        prefs.edit().clear().apply()
    }

    fun isLoggedIn(): Boolean = getAuthToken() != null
}