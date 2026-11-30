package com.otto.android.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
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
import com.otto.android.core.ConfirmEntry
import com.otto.android.core.ConnState
import com.otto.android.core.Phase
import com.otto.android.core.UiState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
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
 *    head unit can browse Otto (talk, pending actions, saved sessions) and map
 *    its Play/Pause buttons onto the mic's mute/unmute (Play = unmute).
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
                // The car's Play button is the mic's unmute — the user's primary
                // in-car control. toggleMute() unmutes and starts the mic.
                try {
                    if (client.state.value.muted) client.toggleMute()
                } catch (e: Exception) {
                    // Never crash the binder thread Auto is talking to.
                }
            }

            override fun onPause() {
                // Pause/Stop = mute: toggleMute() stops the mic and persists it.
                if (!client.state.value.muted) client.toggleMute()
            }

            override fun onStop() {
                if (!client.state.value.muted) client.toggleMute()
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
            // Every (conn, phase, muted, caption, serverError) change updates
            // the Auto browse row metadata, the playback state, and the notification.
            client.state
                .distinctUntilChanged { old, new ->
                    old.conn == new.conn &&
                        old.phase == new.phase &&
                        old.muted == new.muted &&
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
        val art = phaseBitmap(this, state.phase)
        session.setMetadata(
            MediaMetadataCompat.Builder()
                .putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_TITLE, "Otto")
                .putString(MediaMetadataCompat.METADATA_KEY_TITLE, "Otto")
                .putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_SUBTITLE, subtitle)
                .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, subtitle)
                .putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, art)
                .build()
        )

        // Play/Pause tracks the mic mute, not audio playback: muted car buttons
        // should read as paused, a live mic as playing.
        val playbackState = when {
            state.conn == ConnState.OFFLINE -> PlaybackStateCompat.STATE_STOPPED
            state.muted -> PlaybackStateCompat.STATE_PAUSED
            else -> PlaybackStateCompat.STATE_PLAYING
        }
        session.setPlaybackState(
            PlaybackStateCompat.Builder()
                .setActions(
                    PlaybackStateCompat.ACTION_PLAY_PAUSE or
                        PlaybackStateCompat.ACTION_PLAY or
                        PlaybackStateCompat.ACTION_STOP
                )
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
            .setLargeIcon(phaseBitmap(this, state.phase))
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
        val items: List<MediaBrowserCompat.MediaItem> = when (parentId) {
            ROOT_ID -> listOf(
                MediaBrowserCompat.MediaItem(
                    MediaDescriptionCompat.Builder()
                        .setMediaId("talk")
                        .setTitle(getString(R.string.media_item_talk))
                        .setDescription(phaseLabel(client.state.value))
                        .build(),
                    MediaBrowserCompat.MediaItem.FLAG_PLAYABLE or
                        MediaBrowserCompat.MediaItem.FLAG_BROWSABLE,
                ),
                MediaBrowserCompat.MediaItem(
                    MediaDescriptionCompat.Builder()
                        .setMediaId(ACTIONS_ID)
                        .setTitle(getString(R.string.media_folder_actions))
                        .setIconBitmap(smallIconBitmap())
                        .build(),
                    MediaBrowserCompat.MediaItem.FLAG_BROWSABLE,
                ),
                MediaBrowserCompat.MediaItem(
                    MediaDescriptionCompat.Builder()
                        .setMediaId(SESSIONS_ID)
                        .setTitle(getString(R.string.media_folder_sessions))
                        .build(),
                    MediaBrowserCompat.MediaItem.FLAG_BROWSABLE,
                ),
            )
            ACTIONS_ID -> {
                // The pending confirmations; answering needs the app's danger-aware
                // buttons, so these rows are display-only pointers.
                val pending = client.state.value.entries
                    .filterIsInstance<ConfirmEntry>()
                    .filter { !it.resolved }
                if (pending.isEmpty()) {
                    listOf(placeholder(ACTIONS_ID, getString(R.string.media_actions_placeholder)))
                } else {
                    pending.map { c ->
                        MediaBrowserCompat.MediaItem(
                            MediaDescriptionCompat.Builder()
                                .setMediaId("$ACTIONS_ID/${c.confirmId}")
                                .setTitle(c.summary.ifEmpty { c.name })
                                .setDescription("Approve or deny in the app")
                                .build(),
                            0, // display-only
                        )
                    }
                }
            }
            SESSIONS_ID -> {
                val sessions = client.sessionHistory()
                if (sessions.isEmpty()) {
                    listOf(placeholder(SESSIONS_ID, getString(R.string.media_sessions_placeholder)))
                } else {
                    sessions.map { s ->
                        val snippet = s.firstUserText.replace('\n', ' ').trim().take(60)
                        MediaBrowserCompat.MediaItem(
                            MediaDescriptionCompat.Builder()
                                .setMediaId("$SESSIONS_ID/${s.id}")
                                .setTitle(sessionDateFormat().format(Date(s.startedAt)))
                                .setDescription(
                                    if (snippet.isEmpty()) "${s.entryCount} messages"
                                    else "$snippet — ${s.entryCount} messages"
                                )
                                .build(),
                            0, // display-only
                        )
                    }
                }
            }
            else -> {
                result.sendResult(null)
                return
            }
        }
        result.sendResult(items)
    }

    // ---------------------------------------------------------------- helpers

    private fun micBlocked(state: UiState): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED || state.micPermissionNeeded

    /** A non-interactive row Auto can still render (empty folders, saved sessions). */
    private fun placeholder(parentId: String, title: String): MediaBrowserCompat.MediaItem =
        MediaBrowserCompat.MediaItem(
            MediaDescriptionCompat.Builder()
                .setMediaId("$parentId/none")
                .setTitle(title)
                .build(),
            0, // display-only
        )

    /** The status-bar icon as a bitmap — MediaDescriptionCompat's builder has
     *  no icon-resource variant, only setIconBitmap/setIconUri. */
    private fun smallIconBitmap(): Bitmap? {
        val d = ContextCompat.getDrawable(this, R.drawable.ic_stat_otto) ?: return null
        val size = 128
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        d.setBounds(0, 0, size, size)
        d.draw(canvas)
        return bmp
    }

    private fun sessionDateFormat() = SimpleDateFormat("MMM d, yyyy · HH:mm", Locale.getDefault())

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
        private const val ACTIONS_ID = "actions"
        private const val SESSIONS_ID = "sessions"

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
