package com.watchai.wear

import android.app.Application
import com.watchai.wear.transfer.ReceiveScheduler

class WatchApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        ReceiveScheduler.install(this)
    }
}
