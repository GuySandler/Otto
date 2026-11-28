package com.otto.android.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.support.v4.media.MediaBrowserCompat
import android.support.v4.media.MediaDescriptionCompat
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.media.MediaBrowserServiceCompat
import com.otto.android.MainActivity
import com.otto.android.OttoApplication
import com.otto.android.R
import com.otto.android.core.ConnState
import com.otto.android.core.Phase
import com.otto.android.core.UiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * One service, two jobs:
 *
 * 1. The microphone **foreground service** — keeps the socket + mic alive while
 *    the phone screen is off, posting an ongoing notification with Listen /
 *    Stop turn / End session actions.
 * 2. The **Android Auto media app** — a MediaBrowserServiceCompat so the car's
 *    head unit can browse a single "Talk to Otto" item and map its Play/Pause
 *    buttons onto Otto's turn-taking (Play = interrupt + listen).
 *
 * Android Auto may bind to this service *after the process was killed*, in which
 * case we get onCreate with no start command: browse-only mode. Never call
 * startForeground from onCreate — only from onStartCommand(ACTION_START).
 */
class OttoMediaService : MediaBrowserServiceCompat() {

    private val client get() = (application as OttoApplication).client

    private lateinit var session: MediaSessionCompat
    private lateinit var scope: CoroutineScope

    /** True between startForegroundSafe() and stopForeground(); gates notification re-posts. */
    private var isForeground = false

    // ---------------------------------------------------------------- lifecycle

    override fun onCreate() {
        super.onCreate()

        session = MediaSessionCompat(this, "Otto")
        session.setCallback(object : MediaSessionCompat.Callback() {
            override fun onPlay() {
                // The car's Play button: make sure the mic is live, then take the floor.
                try {
                    if (ContextCompat.checkSelfPermission(
                            this@OttoMediaService, Manifest.permission.RECORD_AUDIO
                        ) == PackageManager.PERMISSION_GRANTED &&
                        !client.state.value.micRunning
                    ) {
                        client.startMic()
                    }
                } catch (e: Exception) {
                    // Never crash the binder thread Auto is talking to.
                }
                client.listenNow()
            }

            override fun onPause() {
                client.cancelTurn()
            }

            override fun onStop() {
                client.cancelTurn()
            }
        })
        session.isActive = true
        setSessionToken(session.sessionToken)

        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_session),
                NotificationManagerCompat.IMPORTANCE_LOW,
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }

        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        scope.launch {
            // Every (conn, phase, micRunning, caption, serverError) change updates
            // the Auto browse row metadata, the playback state, and the notification.
            client.state
                .distinctUntilChanged { old, new ->
                    old.conn == new.conn &&
                        old.phase == new.phase &&
                        old.micRunning == new.micRunning &&
                        old.caption == new.caption &&
                        old.serverError == new.serverError
                }
                .collect { state -> onState(state) }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                startForegroundSafe()
                client.start()
                if (ContextCompat.checkSelfPermission(
                        this, Manifest.permission.RECORD_AUDIO
                    ) == PackageManager.PERMISSION_GRANTED
                ) {
                    client.startMic()
                }
            }
            ACTION_LISTEN -> client.listenNow()
            ACTION_CANCEL -> client.cancelTurn()
            ACTION_STOP -> {
                client.stop()
                if (Build.VERSION.SDK_INT >= 24) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                } else {
                    @Suppress("DEPRECATION")
                    stopForeground(true)
                }
                isForeground = false
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        if (this::session.isInitialized) session.release()
        NotificationManagerCompat.from(this).cancel(NOTIF_ID)
        super.onDestroy()
    }

    /** The task was swiped away; the session keeps running as a foreground service. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        // no-op by design
    }

    // ---------------------------------------------------------------- state plumbing

    private fun onState(state: UiState) {
        val subtitle = if (state.caption.isEmpty()) {
            phaseLabel(state)
        } else {
            "${phaseLabel(state)} — ${state.caption}"
        }
        session.setMetadata(
            MediaMetadataCompat.Builder()
                .putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_TITLE, "Otto")
                .putString(MediaMetadataCompat.METADATA_KEY_TITLE, "Otto")
                .putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_SUBTITLE, subtitle)
                .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, subtitle)
                .build()
        )

        val playing = state.phase == Phase.SPEAKING || state.phase == Phase.THINKING
        val playbackState = when {
            state.conn == ConnState.OFFLINE -> PlaybackStateCompat.STATE_STOPPED
            playing -> PlaybackStateCompat.STATE_PLAYING
            else -> PlaybackStateCompat.STATE_PAUSED
        }
        val actions = if (playing) {
            PlaybackStateCompat.ACTION_PLAY_PAUSE or
                PlaybackStateCompat.ACTION_PAUSE or
                PlaybackStateCompat.ACTION_STOP
        } else {
            PlaybackStateCompat.ACTION_PLAY_PAUSE or
                PlaybackStateCompat.ACTION_PLAY or
                PlaybackStateCompat.ACTION_STOP
        }
        session.setPlaybackState(
            PlaybackStateCompat.Builder()
                .setActions(actions)
                .setState(playbackState, 0, 1f)
                .build()
        )
        session.isActive = true

        if (isForeground) {
            try {
                NotificationManagerCompat.from(this).notify(NOTIF_ID, buildNotification(state))
            } catch (e: SecurityException) {
                // POST_NOTIFICATIONS revoked; the foreground service itself is unaffected.
            }
        }
    }

    // ---------------------------------------------------------------- foreground

    private fun startForegroundSafe() {
        val notification = buildNotification(client.state.value)
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                startForeground(
                    NOTIF_ID,
                    notification,
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                        android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
                )
                isForeground = true
            } catch (e: SecurityException) {
                try {
                    startForeground(NOTIF_ID, notification)
                    isForeground = true
                } catch (e2: Exception) {
                    NotificationManagerCompat.from(this).notify(NOTIF_ID, notification)
                    isForeground = false
                }
            }
        } else {
            try {
                startForeground(NOTIF_ID, notification)
                isForeground = true
            } catch (e: Exception) {
                try {
                    NotificationManagerCompat.from(this).notify(NOTIF_ID, notification)
                } catch (e2: SecurityException) {
                    // nothing else we can do without crashing
                }
                isForeground = false
            }
        }
    }

    private fun buildNotification(state: UiState): Notification {
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val listenIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, OttoMediaService::class.java).setAction(ACTION_LISTEN),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val cancelIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, OttoMediaService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stopIntent = PendingIntent.getService(
            this,
            3,
            Intent(this, OttoMediaService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_otto)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(phaseLabel(state))
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setContentIntent(contentIntent)
            .addAction(0, getString(R.string.action_listen), listenIntent)
            .addAction(0, "Stop turn", cancelIntent)
            .addAction(0, "End session", stopIntent)
            .build()
    }

    // ---------------------------------------------------------------- Android Auto browse

    /** Auto requires a non-null root from every caller or it drops the app. */
    override fun onGetRoot(
        clientPackageName: String,
        clientUid: Int,
        rootHints: Bundle?,
    ): BrowserRoot = BrowserRoot(ROOT_ID, null)

    override fun onLoadChildren(parentId: String, result: Result<List<MediaBrowserCompat.MediaItem>>) {
        if (parentId == ROOT_ID) {
            val description = MediaDescriptionCompat.Builder()
                .setMediaId("talk")
                .setTitle(getString(R.string.media_item_talk))
                .setDescription(phaseLabel(client.state.value))
                .build()
            result.sendResult(
                listOf(
                    MediaBrowserCompat.MediaItem(
                        description,
                        MediaBrowserCompat.MediaItem.FLAG_PLAYABLE or
                            MediaBrowserCompat.MediaItem.FLAG_BROWSABLE,
                    )
                )
            )
        } else {
            result.sendResult(null)
        }
    }

    // ---------------------------------------------------------------- helpers

    private fun micBlocked(state: UiState): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED || state.micPermissionNeeded

    private fun phaseLabel(state: UiState): String = when {
        micBlocked(state) -> "Open Otto on your phone to talk"
        state.phase == Phase.LISTENING -> getString(R.string.state_listening)
        state.phase == Phase.THINKING -> getString(R.string.state_thinking)
        state.phase == Phase.SPEAKING -> getString(R.string.state_speaking)
        state.phase == Phase.AWAITING_CONFIRMATION -> getString(R.string.state_awaiting)
        else -> getString(R.string.state_idle)
    }

    companion object {
        const val ACTION_START = "com.otto.android.START"
        const val ACTION_STOP = "com.otto.android.STOP"
        const val ACTION_LISTEN = "com.otto.android.LISTEN"
        const val ACTION_CANCEL = "com.otto.android.CANCEL"

        private const val CHANNEL_ID = "otto_session"
        private const val NOTIF_ID = 42
        private const val ROOT_ID = "root"

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, OttoMediaService::class.java).setAction(ACTION_START),
            )
        }

        fun stop(context: Context) {
            context.startService(
                Intent(context, OttoMediaService::class.java).setAction(ACTION_STOP),
            )
        }

        fun listen(context: Context) {
            context.startService(
                Intent(context, OttoMediaService::class.java).setAction(ACTION_LISTEN),
            )
        }

        fun cancel(context: Context) {
            context.startService(
                Intent(context, OttoMediaService::class.java).setAction(ACTION_CANCEL),
            )
        }
    }
}
