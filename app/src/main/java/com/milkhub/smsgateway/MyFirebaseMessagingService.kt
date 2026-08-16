package com.milkhub.smsgateway

import android.util.Log
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import com.milkhub.smsgateway.api.ApiService
import com.milkhub.smsgateway.utils.PreferenceManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class MyFirebaseMessagingService : FirebaseMessagingService() {

    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    override fun onNewToken(token: String) {
        super.onNewToken(token)
        Log.d("FCM", "New FCM Token: $token")
        
        val preferenceManager = PreferenceManager(this)
        preferenceManager.saveFcmToken(token)
        
        // Upload token to server if user is logged in
        val authToken = preferenceManager.getAuthToken()
        if (authToken != null) {
            uploadToken(authToken, token)
        }
    }

    override fun onMessageReceived(remoteMessage: RemoteMessage) {
        super.onMessageReceived(remoteMessage)
        Log.d("FCM", "Message received from: ${remoteMessage.from}")

        // Handle both data messages and specific actions
        val action = remoteMessage.data["action"]
        if (action == "sync_sms" || remoteMessage.data.containsKey("new_sms")) {
            Log.d("FCM", "Triggering short-lived SMS Gateway sync session")
            SmsGatewayService.forceSync(this)
        }
    }

    private fun uploadToken(authToken: String, token: String) {
        serviceScope.launch {
            try {
                val apiService = ApiService.create()
                val response = apiService.updateFcmToken(
                    "Bearer $authToken",
                    mapOf("fcm_token" to token)
                )

                if (response.isSuccessful) {
                    Log.d("FCM", "FCM token successfully uploaded to server")
                } else {
                    Log.e("FCM", "Failed to upload FCM token. Server returned: ${response.code()}")
                }
            } catch (e: Exception) {
                Log.e("FCM", "Error uploading FCM token: ${e.message}", e)
            }
        }
    }
}
