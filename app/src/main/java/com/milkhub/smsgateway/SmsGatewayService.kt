package com.milkhub.smsgateway

import android.app.*
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.provider.Telephony
import android.telephony.SmsManager
import androidx.core.app.NotificationCompat
import com.milkhub.smsgateway.api.ApiService
import com.milkhub.smsgateway.models.PendingSms
import com.milkhub.smsgateway.models.UpdateStatusRequest
import com.milkhub.smsgateway.utils.PreferenceManager
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

class SmsGatewayService : Service() {

    private lateinit var apiService: ApiService
    private lateinit var preferenceManager: PreferenceManager
    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var isRunning = false

    companion object {
        private const val NOTIFICATION_ID = 1001
        private const val CHANNEL_ID = "sms_gateway_channel"
        private const val POLL_INTERVAL_MS = 30000L

        private val _gatewayLogs = MutableStateFlow<List<String>>(emptyList())
        val gatewayLogs = _gatewayLogs.asStateFlow()

        fun start(context: Context) {
            val intent = Intent(context, SmsGatewayService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, SmsGatewayService::class.java)
            context.stopService(intent)
        }
    }

    override fun onCreate() {
        super.onCreate()
        apiService = ApiService.create()
        preferenceManager = PreferenceManager(this)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIFICATION_ID, createNotification())
        startPolling()
        return START_STICKY
    }

    private fun startPolling() {
        isRunning = true
        serviceScope.launch {
            while (isRunning) {
                try {
                    addLog("🔄 Checking for pending SMS...")
                    val token = preferenceManager.getAuthToken()
                    if (token != null) {
                        val response = apiService.getPendingSms("Bearer $token")
                        if (response.isSuccessful && response.body()?.success == true) {
                            val pendingList = response.body()?.data ?: emptyList()
                            addLog("📨 Found ${pendingList.size} pending messages")

                            for (sms in pendingList) {
                                sendSmsDirectly(sms)
                                delay(2000) // Wait between messages
                            }
                        }
                    }
                } catch (e: Exception) {
                    addLog("❌ Error: ${e.message}")
                }
                delay(POLL_INTERVAL_MS)
            }
        }
    }

    private fun sendSmsDirectly(sms: PendingSms) {
        try {
            addLog("📤 Auto-sending SMS to: ${sms.customerName}")
            val smsManager = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                this.getSystemService(SmsManager::class.java)
            } else {
                @Suppress("DEPRECATION")
                SmsManager.getDefault()
            }

            val parts = smsManager.divideMessage(sms.message)
            if (parts.size > 1) {
                smsManager.sendMultipartTextMessage(sms.mobile, null, parts, null, null)
            } else {
                smsManager.sendTextMessage(sms.mobile, null, sms.message, null, null)
            }

            addLog("✅ SMS sent automatically to ${sms.customerName}")
            serviceScope.launch {
                updateSmsStatus(sms.id, "sent")
            }
        } catch (e: Exception) {
            addLog("⚠️ Auto-send failed: ${e.message}. Trying manual...")
            sendSmsWithIntent(sms)
        }
    }

    private fun sendSmsWithIntent(sms: PendingSms) {
        try {
            addLog("📤 Opening SMS for: ${sms.customerName} (${sms.mobile})")

            val intent = Intent(Intent.ACTION_VIEW).apply {
                data = Uri.parse("smsto:${sms.mobile}")
                putExtra("sms_body", sms.message)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }

            // Check if device can handle SMS intent
            if (intent.resolveActivity(packageManager) != null) {
                startActivity(intent)

                // Update status to "opened" (not fully sent)
                serviceScope.launch {
                    updateSmsStatus(sms.id, "opened")
                }
                addLog("✅ SMS app opened for ${sms.customerName}")
            } else {
                addLog("❌ No SMS app found")
                serviceScope.launch {
                    updateSmsStatus(sms.id, "failed", "No SMS app")
                }
            }
        } catch (e: Exception) {
            addLog("❌ Failed: ${e.message}")
            serviceScope.launch {
                updateSmsStatus(sms.id, "failed", e.message)
            }
        }
    }

    private suspend fun updateSmsStatus(smsId: String, status: String, error: String? = null) {
        try {
            val token = preferenceManager.getAuthToken()
            if (token != null) {
                val request = UpdateStatusRequest(smsId, status, error)
                apiService.updateSmsStatus("Bearer $token", request)
            }
        } catch (e: Exception) {
            addLog("⚠️ Status update failed: ${e.message}")
        }
    }

    private fun addLog(message: String) {
        val timestamp = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault())
            .format(java.util.Date())
        _gatewayLogs.value = listOf("$timestamp: $message") + _gatewayLogs.value.take(99)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "SMS Gateway Service",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Running in background to check for pending SMS"
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    private fun createNotification(): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("MilkHub SMS Gateway")
            .setContentText("Running - Checking for pending SMS")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        isRunning = false
        serviceScope.cancel()
        super.onDestroy()
    }
}