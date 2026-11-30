package com.otto.android

import android.app.Application
import com.otto.android.audio.VadConfig
import com.otto.android.audio.createAudioStack
import com.otto.android.core.OttoClient
import com.otto.android.core.SettingsStore
import com.otto.android.net.OttoApi
import com.otto.android.net.OttoSocket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

class OttoApplication : Application() {

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    lateinit var settings: SettingsStore
        private set
    lateinit var api: OttoApi
        private set
    lateinit var socket: OttoSocket
        private set
    lateinit var client: OttoClient
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        settings = SettingsStore(this)
        val http = OttoSocket.newHttpClient()
        api = OttoApi(http)
        socket = OttoSocket(http, appScope)
        client = OttoClient(this, settings, api, socket, appScope) { events, state ->
            createAudioStack(
                events,
                state,
                VadConfig(
                    sensitivity = settings.current.sensitivity,
                    silenceMs = settings.current.silenceMs,
                    interruptMs = settings.current.interruptMs,
                ),
            )
        }
    }

    companion object {
        lateinit var instance: OttoApplication
            private set
    }
}
