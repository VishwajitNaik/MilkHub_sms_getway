package com.milkhub.smsgateway

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity

// 1. Activity to handle "Compose SMS" intents
class ComposeSmsActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // You could implement a UI here to send messages, 
        // but for now, we just close it or redirect to Main.
        finish()
    }
}
