package com.sven.cardesk.media

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.app.NotificationManager
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.data.BaseBean

class MediaSessionMonitor(
    context: Context,
    private val onStateChanged: (MediaState?) -> Unit
) {

    data class MediaState(
        val title: String,
        val artist: String?,
        val artwork: Bitmap?,
        val isPlaying: Boolean,
        val packageName: String?,
        val lyrics: List<LyricLine> = emptyList(),
        val positionMs: Long = 0L,
        val durationMs: Long = 0L,
        val playbackSpeed: Float = 1f,
        val positionSampledAtElapsedMs: Long = SystemClock.elapsedRealtime()
    ) : BaseBean()

    private val appContext = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())
    private val sessionManager =
        appContext.getSystemService(MediaSessionManager::class.java)
    private var controller: MediaController? = null
    private var callback: MediaController.Callback? = null
    private var activeSessionsListener: MediaSessionManager.OnActiveSessionsChangedListener? = null
    private var registeredComponent: ComponentName? = null
    private var started = false

    fun start() {
        if (started) return
        started = true
        val manager = sessionManager ?: run {
            publish(null)
            return
        }
        val listener = MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
            updateController(controllers.orEmpty())
        }
        activeSessionsListener = listener
        val notificationListener = ComponentName(
            appContext,
            MediaNotificationListenerService::class.java
        )
        val hasMediaControl = appContext.checkSelfPermission(
            Manifest.permission.MEDIA_CONTENT_CONTROL
        ) == PackageManager.PERMISSION_GRANTED
        val component = if (hasMediaControl) {
            null
        } else {
            ensureNotificationListener(notificationListener)
        }
        registeredComponent = component
        AppLog.logI("MediaSessionMonitor 启动媒体会话监听，具备媒体控制权限=$hasMediaControl")
        registerSessions(manager, listener, component, allowRetry = true)
    }

    fun stop() {
        if (!started) return
        started = false
        AppLog.logI("MediaSessionMonitor 停止媒体会话监听")
        activeSessionsListener?.let { listener ->
            runCatching { sessionManager?.removeOnActiveSessionsChangedListener(listener) }
        }
        activeSessionsListener = null
        registeredComponent = null
        unregisterController()
    }

    fun play() {
        controller?.transportControls?.play()
    }

    fun refresh() {
        if (!started) return
        val manager = sessionManager ?: return
        runCatching {
            manager.getActiveSessions(registeredComponent)
        }.onSuccess { controllers ->
            updateController(controllers)
        }.onFailure {
            Log.d(TAG, "Unable to refresh media sessions", it)
        }
    }

    fun togglePlayPause() {
        val mediaController = controller ?: return
        val playing = mediaController.playbackState?.state == PlaybackState.STATE_PLAYING
        if (playing) {
            mediaController.transportControls.pause()
        } else {
            mediaController.transportControls.play()
        }
    }

    fun skipToPrevious() {
        controller?.transportControls?.skipToPrevious()
    }

    fun skipToNext() {
        controller?.transportControls?.skipToNext()
    }

    private fun registerSessions(
        manager: MediaSessionManager,
        listener: MediaSessionManager.OnActiveSessionsChangedListener,
        component: ComponentName?,
        allowRetry: Boolean
    ) {
        val sessions = runCatching { manager.getActiveSessions(component) }
        val controllers = sessions.getOrNull()
        if (controllers == null) {
            if (allowRetry) {
                handler.postDelayed({
                    if (started) {
                        registerSessions(manager, listener, component, allowRetry = false)
                    }
                }, 700L)
            } else {
                Log.w(TAG, "Unable to read media sessions", sessions.exceptionOrNull())
                AppLog.logW("MediaSessionMonitor 读取媒体会话失败，无法建立监听")
                publish(null)
            }
            return
        }
        runCatching {
            manager.addOnActiveSessionsChangedListener(listener, component)
        }.onFailure {
            Log.w(TAG, "Unable to add media session listener", it)
        }
        updateController(controllers)
    }

    private fun ensureNotificationListener(component: ComponentName): ComponentName {
        if (isNotificationListenerEnabled(component)) return component
        val notificationManager =
            appContext.getSystemService(NotificationManager::class.java)
        runCatching {
            notificationManager?.javaClass
                ?.getMethod(
                    "setNotificationListenerAccessGranted",
                    ComponentName::class.java,
                    Boolean::class.javaPrimitiveType
                )
                ?.invoke(notificationManager, component, true)
        }.onFailure {
            Log.d(TAG, "Unable to grant notification listener access", it)
        }
        val current = Settings.Secure.getString(
            appContext.contentResolver,
            "enabled_notification_listeners"
        ).orEmpty()
        val flat = component.flattenToString()
        if (current.split(':').none { it == flat }) {
            val updated = if (current.isBlank()) flat else "$current:$flat"
            runCatching {
                Settings.Secure.putString(
                    appContext.contentResolver,
                    "enabled_notification_listeners",
                    updated
                )
            }.onFailure {
                Log.w(TAG, "Unable to enable notification listener", it)
            }
            runCatching {
                Class.forName("android.service.notification.NotificationListenerService")
                    .getMethod("requestRebind", ComponentName::class.java)
                    .invoke(null, component)
            }.onFailure {
                Log.d(TAG, "Unable to rebind notification listener", it)
            }
        }
        return component
    }

    private fun isNotificationListenerEnabled(component: ComponentName): Boolean {
        val enabled = Settings.Secure.getString(
            appContext.contentResolver,
            "enabled_notification_listeners"
        ).orEmpty()
        return enabled.split(':').any { entry ->
            entry.isNotBlank() && ComponentName.unflattenFromString(entry) == component
        }
    }

    private fun updateController(controllers: List<MediaController>) {
        if (!started) return
        val selected = controllers.firstOrNull {
            it.playbackState?.state == PlaybackState.STATE_PLAYING
        } ?: controllers.firstOrNull { it.metadata != null }
            ?: controllers.firstOrNull()

        if (selected?.sessionToken == controller?.sessionToken) {
            publishState(selected)
            return
        }

        unregisterController()
        controller = selected
        if (selected != null) {
            AppLog.logI("MediaSessionMonitor 切换媒体会话，包名=${selected.packageName}")
            val mediaCallback = object : MediaController.Callback() {
                override fun onMetadataChanged(metadata: MediaMetadata?) {
                    if (controller?.sessionToken == selected.sessionToken) {
                        publishState(selected)
                    }
                }

                override fun onPlaybackStateChanged(state: PlaybackState?) {
                    if (controller?.sessionToken == selected.sessionToken) {
                        AppLog.logI(
                            "MediaSessionMonitor 播放状态变化 state=${state?.state} " +
                                    "包名=${selected.packageName}"
                        )
                        publishState(selected)
                    }
                }

                override fun onSessionDestroyed() {
                    if (controller?.sessionToken == selected.sessionToken) {
                        unregisterController()
                        publish(null)
                    }
                }
            }
            callback = mediaCallback
            selected.registerCallback(mediaCallback, handler)
        }
        publishState(selected)
    }

    private fun unregisterController() {
        val mediaController = controller
        val mediaCallback = callback
        if (mediaController != null && mediaCallback != null) {
            runCatching { mediaController.unregisterCallback(mediaCallback) }
        }
        controller = null
        callback = null
    }

    private fun publishState(mediaController: MediaController?) {
        if (mediaController == null) {
            publish(null)
            return
        }
        val metadata = mediaController.metadata
        val title = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)
            ?: metadata?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
            ?: ""
        val artist = metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?: metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
            ?: metadata?.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE)
        val artwork = metadata?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: metadata?.getBitmap(MediaMetadata.METADATA_KEY_ART)
            ?: metadata?.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
        if (title.isBlank() && artwork == null) {
            publish(null)
            return
        }
        val playbackState = mediaController.playbackState
        val sampledAt = SystemClock.elapsedRealtime()
        val isPlaying = playbackState?.state == PlaybackState.STATE_PLAYING
        val speed = playbackState?.playbackSpeed?.takeIf { it > 0f } ?: 1f
        val durationMs = metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
        var positionMs = playbackState?.position ?: 0L
        if (playbackState != null && playbackState.state == PlaybackState.STATE_PLAYING &&
            playbackState.lastPositionUpdateTime > 0L
        ) {
            val elapsed = sampledAt - playbackState.lastPositionUpdateTime
            if (elapsed in 1..60_000L) {
                positionMs += (elapsed * speed).toLong()
            }
        }
        if (durationMs > 0L) {
            positionMs = positionMs.coerceIn(0L, durationMs)
        }
        publish(
            MediaState(
                title = title,
                artist = artist,
                artwork = artwork,
                isPlaying = isPlaying,
                packageName = mediaController.packageName,
                lyrics = parseLyrics(metadata),
                positionMs = positionMs.coerceAtLeast(0L),
                durationMs = durationMs.coerceAtLeast(0L),
                playbackSpeed = speed,
                positionSampledAtElapsedMs = sampledAt
            )
        )
    }

    private fun parseLyrics(metadata: MediaMetadata?): List<LyricLine> {
        if (metadata == null) return emptyList()
        val keys = listOf(
            "lyrics", "LYRICS", "lrc", "LRC", "lyric", "LYRIC",
            "android.media.metadata.LYRICS", "android.media.metadata.LYRIC"
        )
        val raw = keys.firstNotNullOfOrNull { key ->
            metadata.getString(key)?.takeIf { it.isNotBlank() }
                ?: metadata.getText(key)?.toString()?.takeIf { it.isNotBlank() }
        }
        if (raw.isNullOrBlank()) return emptyList()
        return LrcParser.parse(raw, MAX_LYRIC_LINES)
    }

    private fun publish(state: MediaState?) {
        handler.post { onStateChanged(state) }
    }

    private companion object {
        const val TAG = "MediaSession"
        const val MAX_LYRIC_LINES = 300
    }
}
