package com.sven.cardesk.media

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.util.Log

class MediaSessionMonitor(
    context: Context,
    private val onStateChanged: (MediaState?) -> Unit
) {

    data class MediaState(
        val title: String,
        val artist: String?,
        val artwork: Bitmap?,
        val isPlaying: Boolean
    )

    private val appContext = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())
    private val sessionManager =
        appContext.getSystemService(MediaSessionManager::class.java)
    private var controller: MediaController? = null
    private var callback: MediaController.Callback? = null
    private var activeSessionsListener: MediaSessionManager.OnActiveSessionsChangedListener? = null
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
        val component = if (hasMediaControl) null else notificationListener
        runCatching {
            manager.addOnActiveSessionsChangedListener(listener, component)
            updateController(manager.getActiveSessions(component))
        }.onFailure {
            Log.w(TAG, "Unable to listen to media sessions", it)
            publish(null)
        }
    }

    fun stop() {
        if (!started) return
        started = false
        activeSessionsListener?.let { listener ->
            runCatching { sessionManager?.removeOnActiveSessionsChangedListener(listener) }
        }
        activeSessionsListener = null
        unregisterController()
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
            val mediaCallback = object : MediaController.Callback() {
                override fun onMetadataChanged(metadata: MediaMetadata?) {
                    if (controller?.sessionToken == selected.sessionToken) {
                        publishState(selected)
                    }
                }

                override fun onPlaybackStateChanged(state: PlaybackState?) {
                    if (controller?.sessionToken == selected.sessionToken) {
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
        publish(
            MediaState(
                title = title,
                artist = artist,
                artwork = artwork,
                isPlaying = mediaController.playbackState?.state == PlaybackState.STATE_PLAYING
            )
        )
    }

    private fun publish(state: MediaState?) {
        handler.post { onStateChanged(state) }
    }

    private companion object {
        const val TAG = "MediaSession"
    }
}
