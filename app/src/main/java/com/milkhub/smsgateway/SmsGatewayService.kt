package com.milkhub.smsgateway

import android.app.*
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.provider.Telephony
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.os.BatteryManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import android.Manifest
import com.milkhub.smsgateway.api.ApiService
import com.milkhub.smsgateway.models.PendingSms
import com.milkhub.smsgateway.models.UpdateStatusRequest
import com.milkhub.smsgateway.utils.PreferenceManager
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

class SmsGatewayService : Service() {

    private lateinit var apiService: ApiService
    private lateinit var preferenceManager: PreferenceManager
    private lateinit var wakeLock: android.os.PowerManager.WakeLock
    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var processingJob: Job? = null
    
    // Conflated channel to trigger immediate sync from FCM
    private val syncEvent = Channel<Unit>(Channel.CONFLATED)

    // Per-SMS part tracking to handle multipart results correctly
    private val smsPartTracker = ConcurrentHashMap<String, Int>()
    private val smsStatusReported = ConcurrentHashMap<String, AtomicBoolean>()

    private val SENT_ACTION = "com.milkhub.smsgateway.SMS_SENT"
    private val DELIVERY_ACTION = "com.milkhub.smsgateway.SMS_DELIVERED"
    private val SYNC_ACTION = "com.milkhub.smsgateway.SYNC_NOW"

    private val smsResultReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val messageId = intent?.getStringExtra("sms_id") ?: "unknown"
            val totalParts = intent?.getIntExtra("total_parts", 1) ?: 1
            
            when (intent?.action) {
                SENT_ACTION -> {
                    val errorCode = intent?.getIntExtra("errorCode", -1) ?: -1
                    if (resultCode == Activity.RESULT_OK) {
                        val currentCount = (smsPartTracker[messageId] ?: 0) + 1
                        smsPartTracker[messageId] = currentCount
                        
                        addLog("✅ Part $currentCount/$totalParts sent: $messageId")
                        
                        if (currentCount >= totalParts) {
                            reportFinalStatus(messageId, "sent")
                        }
                    } else {
                        var errorMsg = getSmsErrorDescription(resultCode)
                        if (errorCode != -1) errorMsg += " (Carrier Code: $errorCode)"
                        addLog("❌ $errorMsg ($messageId)")
                        reportFinalStatus(messageId, "failed", errorMsg)
                    }
                }
                DELIVERY_ACTION -> addLog("🏁 Delivered: $messageId")
            }
        }
    }

    private fun reportFinalStatus(smsId: String, status: String, error: String? = null) {
        val alreadyReported = smsStatusReported.getOrPut(smsId) { AtomicBoolean(false) }
        if (alreadyReported.compareAndSet(false, true)) {
            serviceScope.launch {
                updateSmsStatus(smsId, status, error)
                // Cleanup tracking data after some time
                delay(60000)
                smsPartTracker.remove(smsId)
                smsStatusReported.remove(smsId)
            }
        }
    }

    companion object {
        private const val NOTIFICATION_ID = 1001
        private const val CHANNEL_ID = "sms_gateway_channel"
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

        fun forceSync(context: Context) {
            val intent = Intent(context, SmsGatewayService::class.java).apply {
                action = "com.milkhub.smsgateway.SYNC_NOW"
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        apiService = ApiService.create()
        preferenceManager = PreferenceManager(this)
        
        val powerManager = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
        wakeLock = powerManager.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "SmsGateway:Lock")
        
        createNotificationChannel()
        addLog("🚀 Gateway Service Created")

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
        if (!wakeLock.isHeld) wakeLock.acquire()
        
        val notification = createNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        if (intent?.action == SYNC_ACTION) {
            addLog("⚡ Immediate Sync Requested (FCM)")
            syncEvent.trySend(Unit)
        }

        if (processingJob?.isActive == true) {
            return START_STICKY
        }

        processingJob = serviceScope.launch {
            addLog("🚀 Continuous Polling Loop Started")
            while (isActive) {
                try {
                    val token = preferenceManager.getAuthToken()
                    if (token == null) {
                        addLog("⚠️ No Auth Token found. Stopping Gateway.")
                        stopSelf()
                        break
                    }

                    checkAndProcessSms()
                    sendHeartbeat()

                    // Wait 30s OR until triggered by syncEvent
                    addLog("⏳ Waiting 30s for next check...")
                    withTimeoutOrNull(30000) {
                        syncEvent.receive()
                    }
                } catch (e: CancellationException) {
                    addLog("🛑 Service loop cancelled")
                    break
                } catch (e: Exception) {
                    addLog("⚠️ Loop error: ${e.message}")
                    delay(5000) // Short delay on error before retry
                }
            }
            addLog("🏁 Service loop exited")
        }

        return START_STICKY
    }

    private suspend fun sendHeartbeat() {
        try {
            val token = preferenceManager.getAuthToken() ?: return
            val battery = getBatteryLevel()
            val signal = getSignalStrength()
            
            val request = mapOf(
                "battery" to battery.toString(),
                "signal" to signal.toString(),
                "status" to "online",
                "version" to "1.0.0-prod"
            )

            val response = apiService.sendHeartbeat("Bearer $token", request)
            if (response.isSuccessful) {
                // Heartbeat log simplified to reduce noise
                Log.d("SmsGateway", "💓 Heartbeat sent (Bat: $battery%)")
            }
        } catch (e: Exception) {
            Log.e("SmsGateway", "⚠️ Heartbeat failed: ${e.message}")
        }
    }

    private fun getSignalStrength(): Int {
        return try {
            val tm = getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                tm.signalStrength?.level ?: 0
            } else {
                0
            }
        } catch (e: Exception) { 0 }
    }

    private fun getBatteryLevel(): Int {
        val bm = getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        return bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
    }

    private suspend fun checkAndProcessSms() {
        try {
            val token = preferenceManager.getAuthToken() ?: return
            addLog("🔄 Checking for pending SMS...")
            val response = apiService.getPendingSms("Bearer $token")
            if (response.isSuccessful && response.body()?.success == true) {
                val pendingList = response.body()?.data ?: emptyList()
                if (pendingList.isNotEmpty()) {
                    addLog("📨 Found ${pendingList.size} pending messages")
                    for (sms in pendingList) {
                        sendSmsDirectly(sms)
                        delay(2000) // Small gap between messages
                    }
                } else {
                    addLog("😴 Queue is empty")
                }
            }
        } catch (e: Exception) {
            addLog("❌ API Error: ${e.message}")
        }
    }

    private suspend fun sendSmsDirectly(sms: PendingSms) = withContext(Dispatchers.IO) {
        addLog("📤 Sending to ${sms.mobile} (${sms.customerName})")
        
        try {
            val subManager = getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as SubscriptionManager
            val activeList = try {
                if (ContextCompat.checkSelfPermission(this@SmsGatewayService, Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED) {
                    subManager.activeSubscriptionInfoList
                } else null
            } catch (e: SecurityException) { null }
            
            val subId = if (activeList != null && activeList.isNotEmpty()) {
                val info = activeList.firstOrNull { it.simSlotIndex != -1 } ?: activeList[0]
                info.subscriptionId
            } else {
                SubscriptionManager.getDefaultSmsSubscriptionId()
            }

            val smsManager = if (subId != SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    getSystemService(SmsManager::class.java).createForSubscriptionId(subId)
                } else {
                    @Suppress("DEPRECATION")
                    SmsManager.getSmsManagerForSubscriptionId(subId)
                }
            } else {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) getSystemService(SmsManager::class.java) 
                else @Suppress("DEPRECATION") SmsManager.getDefault()
            }

            if (smsManager == null) {
                reportFinalStatus(sms.id, "failed", "Could not obtain SmsManager")
                return@withContext
            }

            val parts = smsManager.divideMessage(sms.message)
            val sentIntents = ArrayList<PendingIntent>()
            val deliveryIntents = ArrayList<PendingIntent>()

            for (i in parts.indices) {
                val requestCode = (sms.id.hashCode() + i + (System.currentTimeMillis() % 1000).toInt()).coerceAtLeast(0)
                val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                } else {
                    PendingIntent.FLAG_UPDATE_CURRENT
                }
                
                val sentIntent = Intent(SENT_ACTION).apply {
                    setPackage(packageName)
                    putExtra("sms_id", sms.id)
                    putExtra("total_parts", parts.size)
                    addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                }
                val deliveryIntent = Intent(DELIVERY_ACTION).apply {
                    setPackage(packageName)
                    putExtra("sms_id", sms.id)
                    putExtra("total_parts", parts.size)
                    addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                }
                
                sentIntents.add(PendingIntent.getBroadcast(this@SmsGatewayService, requestCode, sentIntent, flags))
                deliveryIntents.add(PendingIntent.getBroadcast(this@SmsGatewayService, requestCode, deliveryIntent, flags))
            }

            if (parts.size > 1) {
                smsManager.sendMultipartTextMessage(sms.mobile, null, parts, sentIntents, deliveryIntents)
            } else {
                smsManager.sendTextMessage(sms.mobile, null, sms.message, sentIntents[0], deliveryIntents[0])
            }
        } catch (e: Exception) {
            addLog("⚠️ Send Error: ${e.message}")
            reportFinalStatus(sms.id, "failed", e.message)
        }
    }

    private fun getSmsErrorDescription(code: Int): String {
        return when (code) {
            SmsManager.RESULT_ERROR_GENERIC_FAILURE -> "Generic Failure"
            SmsManager.RESULT_ERROR_NO_SERVICE -> "No Service"
            SmsManager.RESULT_ERROR_NULL_PDU -> "Null PDU"
            SmsManager.RESULT_ERROR_RADIO_OFF -> "Radio Off"
            else -> "Error Code: $code"
        }
    }

    private suspend fun updateSmsStatus(smsId: String, status: String, error: String? = null) {
        try {
            val token = preferenceManager.getAuthToken() ?: return
            val response = apiService.updateSmsStatus("Bearer $token", UpdateStatusRequest(smsId, status, error))
            if (response.isSuccessful) {
                addLog("☁️ Status Updated: $status ($smsId)")
            }
        } catch (e: Exception) {
            Log.e("SmsGateway", "⚠️ Status Update Fail: ${e.message}")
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
            .setContentTitle("MilkHub SMS Gateway")
            .setContentText("Gateway is active - Automatically sending SMS")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        if (wakeLock.isHeld) wakeLock.release()
        serviceScope.cancel()
        try { unregisterReceiver(smsResultReceiver) } catch (e: Exception) {}
        super.onDestroy()
    }
}
