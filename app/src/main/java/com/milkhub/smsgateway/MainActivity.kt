package com.milkhub.smsgateway

import android.Manifest
import android.app.role.RoleManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Telephony
import android.util.Log
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import com.google.firebase.messaging.FirebaseMessaging
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textview.MaterialTextView
import com.milkhub.smsgateway.api.ApiService
import com.milkhub.smsgateway.models.*
import com.milkhub.smsgateway.utils.PreferenceManager
import kotlinx.coroutines.launch
import retrofit2.Response
import java.util.UUID

class MainActivity : AppCompatActivity() {

    private lateinit var apiService: ApiService
    private lateinit var preferenceManager: PreferenceManager

    private lateinit var phoneInput: TextInputEditText
    private lateinit var passwordInput: TextInputEditText
    private lateinit var loginButton: MaterialButton
    private lateinit var statusText: MaterialTextView
    private lateinit var startStopButton: MaterialButton
    private lateinit var logoutButton: MaterialButton
    private lateinit var logsText: MaterialTextView

    private var isServiceRunning = false

    private val permissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        val smsGranted = permissions[Manifest.permission.SEND_SMS] ?: false
        val notificationGranted = permissions[Manifest.permission.POST_NOTIFICATIONS] ?: true
        
        if (smsGranted) {
            Toast.makeText(this, "Permissions granted", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "SMS permission is required for the gateway", Toast.LENGTH_LONG).show()
        }
    }

    private val roleManagerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { _ ->
        if (isDefaultSmsApp()) {
            Toast.makeText(this, "MilkHub is now your default SMS app", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "Default SMS app status is required for auto-send", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        Log.d("FCM", "MAIN ACTIVITY STARTED")

        setContentView(R.layout.activity_main)

        apiService = ApiService.create()
        preferenceManager = PreferenceManager(this)

        initViews()
        checkPermissions()

        Log.d(
            "FCM",
            "LOGIN STATUS = ${preferenceManager.isLoggedIn()}"
        )

        if (preferenceManager.isLoggedIn()) {
            Log.d("FCM", "USER IS LOGGED IN - CALLING FCM")

            showDashboard()
            startSmsGatewayService()
            checkDefaultSmsApp()
            checkBatteryOptimization()
            getAndUploadFcmToken()
        }

        loginButton.setOnClickListener { performLogin() }
        startStopButton.setOnClickListener { toggleGateway() }
        logoutButton.setOnClickListener { performLogout() }
    }

    private fun checkBatteryOptimization() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val intent = Intent()
            val packageName = packageName
            val pm = getSystemService(android.os.PowerManager::class.java)
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                AlertDialog.Builder(this)
                    .setTitle("Battery Optimization")
                    .setMessage("For the Gateway to run reliably on Android 15, please set Battery usage to 'Unrestricted' in the next screen.")
                    .setPositiveButton("Settings") { _, _ ->
                        val intent = Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                        intent.data = android.net.Uri.parse("package:$packageName")
                        startActivity(intent)
                    }
                    .setNegativeButton("Later", null)
                    .show()
            }
        }
    }

    private fun checkDefaultSmsApp() {
        if (!isDefaultSmsApp()) {
            AlertDialog.Builder(this)
                .setTitle("Default SMS App Required")
                .setMessage("To send SMS automatically without opening the messages app, MilkHub must be set as your default SMS app.")
                .setPositiveButton("Set as Default") { _, _ ->
                    requestDefaultSmsApp()
                }
                .setNegativeButton("Later", null)
                .show()
        }
    }

    private fun isDefaultSmsApp(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val roleManager = getSystemService(RoleManager::class.java)
            roleManager?.isRoleHeld(RoleManager.ROLE_SMS) == true
        } else {
            Telephony.Sms.getDefaultSmsPackage(this) == packageName
        }
    }

    private fun requestDefaultSmsApp() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val roleManager = getSystemService(RoleManager::class.java)
            val intent = roleManager?.createRequestRoleIntent(RoleManager.ROLE_SMS)
            intent?.let { roleManagerLauncher.launch(it) }
        } else {
            @Suppress("DEPRECATION")
            val intent = Intent(Telephony.Sms.Intents.ACTION_CHANGE_DEFAULT)
            intent.putExtra(Telephony.Sms.Intents.EXTRA_PACKAGE_NAME, packageName)
            roleManagerLauncher.launch(intent)
        }
    }

    private fun initViews() {
        phoneInput = findViewById(R.id.phoneInput)
        passwordInput = findViewById(R.id.passwordInput)
        loginButton = findViewById(R.id.loginButton)
        statusText = findViewById(R.id.statusText)
        startStopButton = findViewById(R.id.startStopButton)
        logoutButton = findViewById(R.id.logoutButton)
        logsText = findViewById(R.id.logsText)
    }

    private fun checkPermissions() {
        val permissions = mutableListOf(Manifest.permission.SEND_SMS, Manifest.permission.READ_PHONE_STATE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissions.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        
        val toRequest = permissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }

        if (toRequest.isNotEmpty()) {
            permissionsLauncher.launch(toRequest.toTypedArray())
        }
    }

    private fun performLogin() {
        val phone = phoneInput.text.toString().trim()
        val password = passwordInput.text.toString()

        if (phone.length != 10) {
            Toast.makeText(this, "Enter valid 10-digit phone number", Toast.LENGTH_SHORT).show()
            return
        }

        if (password.isEmpty()) {
            Toast.makeText(this, "Enter password", Toast.LENGTH_SHORT).show()
            return
        }

        loginButton.isEnabled = false
        loginButton.text = "Logging in..."

        lifecycleScope.launch {
            try {
                val deviceId = UUID.randomUUID().toString()
                val response: Response<LoginResponse> = apiService.login(LoginRequest(phone, password, deviceId))

                if (response.isSuccessful) {
                    val loginResponse = response.body()
                    if (loginResponse != null && loginResponse.success && loginResponse.data != null) {
                        val data = loginResponse.data
                        Log.d("GATEWAY_AUTH", "LOGIN SUCCESS - TOKEN RECEIVED")
                        preferenceManager.saveAuthToken(data.token)
                        Log.d(
                            "GATEWAY_AUTH",
                            "TOKEN: ${data.token}"
                        )
                        preferenceManager.saveOwnerInfo(data.owner)
                        Toast.makeText(this@MainActivity, "Welcome ${data.owner.name}!", Toast.LENGTH_LONG).show()
                        showDashboard()
                        startSmsGatewayService()
                        getAndUploadFcmToken()
                    } else {
                        val errorMsg = loginResponse?.message ?: "Unknown error"
                        Toast.makeText(this@MainActivity, "Login failed: $errorMsg", Toast.LENGTH_LONG).show()
                    }
                } else {
                    Toast.makeText(this@MainActivity, "Login failed: Invalid credentials", Toast.LENGTH_LONG).show()
                }
            } catch (e: Exception) {
                Toast.makeText(this@MainActivity, "Error: ${e.message}", Toast.LENGTH_LONG).show()
            } finally {
                loginButton.isEnabled = true
                loginButton.text = "Login"
            }
        }
    }

    private fun showDashboard() {
        findViewById<androidx.cardview.widget.CardView>(R.id.loginCard).visibility = android.view.View.GONE
        findViewById<androidx.cardview.widget.CardView>(R.id.dashboardCard).visibility = android.view.View.VISIBLE

        val ownerName = preferenceManager.getOwnerName()
        val ownerDairy = preferenceManager.getOwnerDairy()
        statusText.text = "Logged in as: $ownerName\nDairy: $ownerDairy"
    }

    private fun startSmsGatewayService() {
        isServiceRunning = true
        startStopButton.text = "⏹ Stop Gateway"
        startStopButton.setBackgroundColor(getColor(android.R.color.holo_red_dark))
        SmsGatewayService.start(this)

        // Start log viewer coroutine
        lifecycleScope.launch {
            SmsGatewayService.gatewayLogs.collect { logsList: List<String> ->
                logsText.text = logsList.joinToString("\n")
            }
        }
    }

    private fun stopSmsGatewayService() {
        isServiceRunning = false
        startStopButton.text = "▶ Start Gateway"
        startStopButton.setBackgroundColor(getColor(android.R.color.holo_green_dark))
        SmsGatewayService.stop(this)
    }

    private fun toggleGateway() {
        if (isServiceRunning) {
            stopSmsGatewayService()
        } else {
            startSmsGatewayService()
        }
    }

    private fun getAndUploadFcmToken() {
        Log.d("FCM", "1. getAndUploadFcmToken() STARTED")

        FirebaseMessaging.getInstance().token.addOnCompleteListener { task ->
            Log.d("FCM", "2. Firebase token request completed")

            if (!task.isSuccessful) {
                Log.e(
                    "FCM",
                    "3. FAILED TO GET FCM TOKEN",
                    task.exception
                )
                return@addOnCompleteListener
            }

            val token = task.result

            Log.d(
                "FCM",
                "3. FCM TOKEN RECEIVED: ${token.take(20)}..."
            )

            preferenceManager.saveFcmToken(token)

            uploadFcmToken(token)
        }
    }

    private fun uploadFcmToken(token: String) {
        Log.d("FCM", "4. uploadFcmToken() STARTED")

        val authToken = preferenceManager.getAuthToken()

        if (authToken == null) {
            Log.e("FCM", "5. AUTH TOKEN IS NULL")
            return
        }

        Log.d("FCM", "5. AUTH TOKEN FOUND")

        lifecycleScope.launch {
            try {
                Log.d("FCM", "6. Uploading token to API...")

                val response = apiService.updateFcmToken(
                    "Bearer $authToken",
                    mapOf(
                        "fcm_token" to token
                    )
                )

                Log.d("FCM", "7. API RESPONSE CODE = ${response.code()}")

                if (response.isSuccessful) {
                    Log.d("FCM", "8. FCM TOKEN SAVED SUCCESSFULLY")
                } else {
                    Log.e("FCM", "8. FCM TOKEN FAILED")
                }
            } catch (e: Exception) {
                Log.e("FCM", "9. API ERROR", e)
            }
        }
    }

    private fun performLogout() {
        AlertDialog.Builder(this)
            .setTitle("Logout")
            .setMessage("Are you sure you want to logout? Gateway will stop.")
            .setPositiveButton("Yes") { _, _ ->
                if (isServiceRunning) {
                    stopSmsGatewayService()
                }
                
                // Clear FCM token on server before local clear
                val authToken = preferenceManager.getAuthToken()
                if (authToken != null) {
                    lifecycleScope.launch {
                        try {
                            apiService.updateFcmToken("Bearer $authToken", mapOf("fcm_token" to ""))
                        } catch (e: Exception) {
                            Log.e("Logout", "Failed to clear FCM token on server", e)
                        }
                    }
                }

                preferenceManager.clear()
                recreate()
            }
            .setNegativeButton("No", null)
            .show()
    }
}