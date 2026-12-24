package com.puhboo.mipayhce

import android.app.Application
import com.puhboo.mipayhce.data.bridge.XposedServiceBridge

class MiPayHceApp : Application() {
    override fun onCreate() {
        super.onCreate()
        XposedServiceBridge.init(this)
    }
}
