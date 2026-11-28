package com.otto.android

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.otto.android.core.User
import com.otto.android.service.OttoMediaService
import com.otto.android.ui.ChatScreen
import com.otto.android.ui.LoginScreen
import com.otto.android.ui.PermissionScreen
import com.otto.android.ui.theme.OttoAppTheme

/**
 * The single activity: login → mic permission → the conversation screen.
 * The microphone itself lives in OttoMediaService (foreground), so the
 * session survives backgrounding and drives Android Auto.
 */
class MainActivity : ComponentActivity() {

    private var pendingAuth by mutableStateOf(false)

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            // state re-derives from checkPermissions()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = application as OttoApplication
        setContent {
            OttoAppTheme {
                val settings by app.settings.flow.collectAsStateWithLifecycle()
                val state by app.client.state.collectAsStateWithLifecycle()
                val authed = settings.authed
                val micGranted = remember { mutableStateOf(hasMic()) }
                val notifGranted = remember { mutableStateOf(hasNotif()) }

                fun refreshPerms() {
                    micGranted.value = hasMic()
                    notifGranted.value = hasNotif()
                }

                when {
                    !authed -> LoginScreen(
                        initialServerUrl = settings.serverUrl,
                        api = app.api,
                        onAuthed = { token: String, user: User ->
                            app.settings.update {
                                it.copy(
                                    serverUrl = app.api.baseUrl(it.serverUrl),
                                    token = token,
                                    email = user.email,
                                    name = user.name,
                                )
                            }
                            app.client.start()
                            pendingAuth = true
                        },
                    )

                    !micGranted.value -> PermissionScreen(
                        onGrant = {
                            val perms = buildList {
                                add(Manifest.permission.RECORD_AUDIO)
                                if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
                            }
                            permissionLauncher.launch(perms.toTypedArray())
                            // permission callback doesn't recompose directly; poll shortly
                        },
                        onOpenSettings = { openAppSettings() },
                    )

                    else -> {
                        LaunchedEffect(Unit) {
                            if (!notifGranted.value && Build.VERSION.SDK_INT >= 33) {
                                permissionLauncher.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
                            }
                            // start (or re-attach to) the foreground session service
                            OttoMediaService.start(this@MainActivity)
                            if (pendingAuth) {
                                pendingAuth = false
                                app.client.start()
                            }
                        }
                        ChatScreen(
                            client = app.client,
                            state = state,
                            onSignOut = {
                                OttoMediaService.stop(this@MainActivity)
                                app.client.signOut()
                            },
                        )
                    }
                }
                // keep the local mirrors fresh
                LaunchedEffect(Unit) {
                    while (true) {
                        refreshPerms()
                        kotlinx.coroutines.delay(500)
                    }
                }
            }
        }
    }

    private fun hasMic(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun hasNotif(): Boolean =
        Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED

    private fun openAppSettings() {
        startActivity(
            android.content.Intent(
                android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                android.net.Uri.fromParts("package", packageName, null),
            )
        )
    }
}
