package com.trade.whatsapptranslator

import android.app.Application
import com.trade.whatsapptranslator.core.DuplexCallController

class TradeTranslatorApp : Application() {
    lateinit var controller: DuplexCallController
        private set

    override fun onCreate() {
        super.onCreate()
        controller = DuplexCallController(this)
    }
}
