package com.otto.android

import android.app.Application

class OttoApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    companion object {
        lateinit var instance: OttoApplication
            private set
    }
}
