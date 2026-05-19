package com.milkhub.smsgateway

import android.app.*
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.provider.Telephony
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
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

    private val SENT_ACTION = "com.milkhub.smsgateway.SMS_SENT"
    private val DELIVERY_ACTION = "com.milkhub.smsgateway.SMS_DELIVERED"

    private val smsResultReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val messageId = intent?.getStringExtra("sms_id") ?: "unknown"
            when (intent?.action) {
                SENT_ACTION -> {
                    when (resultCode) {
                        Activity.RESULT_OK -> addLog("📡 Carrier: Accepted $messageId")
                        else -> {
                            val errorMsg = "Carrier Error Code: $resultCode"
                            addLog("❌ $errorMsg ($messageId)")
                            serviceScope.launch { updateSmsStatus(messageId, "failed", errorMsg) }
                        }
                    }
                }
                DELIVERY_ACTION -> addLog("🏁 Delivery: Confirmed for $messageId")
            }
        }
    }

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
            context.stopService(Intent(context, SmsGatewayService::class.java))
        }
    }

    override fun onCreate() {
        super.onCreate()
        apiService = ApiService.create()
        preferenceManager = PreferenceManager(this)
        createNotificationChannel()
        addLog("🚀 Gateway Service Started (v5-DualSim)")

        val filter = IntentFilter().apply {
            addAction(SENT_ACTION)
            addAction(DELIVERY_ACTION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(smsResultReceiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            registerReceiver(smsResultReceiver, filter)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIFICATION_ID, createNotification())
        if (!isRunning) startPolling()
        return START_STICKY
    }

    private fun startPolling() {
        isRunning = true
        serviceScope.launch {
            while (isRunning) {
                try {
                    val token = preferenceManager.getAuthToken()
                    if (token != null) {
                        addLog("🔄 Checking server...")
                        val response = apiService.getPendingSms("Bearer $token")
                        if (response.isSuccessful && response.body()?.success == true) {
                            val pendingList = response.body()?.data ?: emptyList()
                            if (pendingList.isNotEmpty()) {
                                addLog("📨 Found ${pendingList.size} pending messages")
                                for (sms in pendingList) {
                                    sendSmsDirectly(sms)
                                    delay(5000) // 5s gap for multi-part stability
                                }
                            }
                        }
                    }
                } catch (e: Exception) {
                    addLog("❌ Polling Error: ${e.message}")
                }
                delay(POLL_INTERVAL_MS)
            }
        }
    }

    private fun sendSmsDirectly(sms: PendingSms) {
        serviceScope.launch {
            // 1. Mark as sent on server IMMEDIATELY to prevent retry loop
            updateSmsStatus(sms.id, "sent")

            try {
                // 2. Get proper SmsManager for Dual SIM
                val subManager = getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as SubscriptionManager
                val activeList = try { subManager.activeSubscriptionInfoList } catch (e: SecurityException) { null }
                
                val smsManager = if (activeList != null && activeList.isNotEmpty()) {
                    val subId = activeList[0].subscriptionId
                    addLog("📶 Using SIM Slot: ${activeList[0].simSlotIndex + 1} (SubId: $subId)")
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        getSystemService(SmsManager::class.java).createForSubscriptionId(subId)
                    } else {
                        @Suppress("DEPRECATION")
                        SmsManager.getSmsManagerForSubscriptionId(subId)
                    }
                } else {
                    addLog("⚠️ No SIM info found, using default")
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) getSystemService(SmsManager::class.java) 
                    else @Suppress("DEPRECATION") SmsManager.getDefault()
                }

                val parts = smsManager.divideMessage(sms.message)
                addLog("📤 Sending to ${sms.customerName} - ${parts.size} parts")

                val sentIntents = ArrayList<PendingIntent>()
                val deliveryIntents = ArrayList<PendingIntent>()

                for (i in parts.indices) {
                    val requestCode = (sms.id.hashCode() + i).coerceAtLeast(0)
                    val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                    sentIntents.add(PendingIntent.getBroadcast(this@SmsGatewayService, requestCode,
                        Intent(SENT_ACTION).putExtra("sms_id", sms.id),
                        flags))
                    deliveryIntents.add(PendingIntent.getBroadcast(this@SmsGatewayService, requestCode,
                        Intent(DELIVERY_ACTION).putExtra("sms_id", sms.id),
                        flags))
                }

                if (parts.size > 1) {
                    smsManager.sendMultipartTextMessage(sms.mobile, null, parts, sentIntents, deliveryIntents)
                } else {
                    smsManager.sendTextMessage(sms.mobile, null, sms.message, sentIntents[0], deliveryIntents[0])
                }
            } catch (e: Exception) {
                addLog("⚠️ Send Exception: ${e.message}")
            }
        }
    }

    private suspend fun updateSmsStatus(smsId: String, status: String, error: String? = null) {
        addLog("☁️ Server Update: $status ($smsId)")
        try {
            val token = preferenceManager.getAuthToken() ?: return
            val response = apiService.updateSmsStatus("Bearer $token", UpdateStatusRequest(smsId, status, error))
            if (response.isSuccessful) {
                addLog("✅ Server Updated successfully")
            } else {
                addLog("❌ Server Status Fail: ${response.code()}")
            }
        } catch (e: Exception) {
            addLog("⚠️ API Error: ${e.message}")
        }
    }

    private fun addLog(message: String) {
        val timestamp = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())
        _gatewayLogs.value = listOf("$timestamp: $message") + _gatewayLogs.value.take(49)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "SMS Gateway", NotificationManager.IMPORTANCE_LOW)
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    private fun createNotification(): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("MilkHub Gateway Active")
            .setContentText("Checking for pending SMS...")
            .setSmallIcon(R.mipmap.ic_launcher)
            .build()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        isRunning = false
        serviceScope.cancel()
        try { unregisterReceiver(smsResultReceiver) } catch (e: Exception) {}
        super.onDestroy()
    }
}
