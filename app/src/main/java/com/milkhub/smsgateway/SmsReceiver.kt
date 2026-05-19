package com.milkhub.smsgateway

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        // This is required for Default SMS App status.
        // Incoming SMS handling can be implemented here if needed.
    }
}

class MmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        // Required for Default SMS App status.
    }
}
