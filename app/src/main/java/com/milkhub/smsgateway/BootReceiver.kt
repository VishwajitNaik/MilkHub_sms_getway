package com.milkhub.smsgateway

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.milkhub.smsgateway.utils.PreferenceManager

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            val preferenceManager = PreferenceManager(context)
            if (preferenceManager.isLoggedIn()) {
                SmsGatewayService.start(context)
            }
        }
    }
}
