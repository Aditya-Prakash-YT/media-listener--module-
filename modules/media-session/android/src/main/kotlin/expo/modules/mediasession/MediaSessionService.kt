package expo.modules.mediasession

import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.util.Log

import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

class MediaSessionService : NotificationListenerService() {
    private var sessionManager: MediaSessionManager? = null
    // Key by MediaSession.Token for reliable identity and hashcode semantics
    private val controllerCallbacks = mutableMapOf<MediaSession.Token, Pair<MediaController, MediaController.Callback>>()
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var executorService: ExecutorService? = null

    companion object {
        private const val TAG = "MediaSessionService"
        private const val MAX_STRING_LENGTH = 1000

        @Volatile
        private var _activeController: MediaController? = null

        val activeController: MediaController?
            get() = _activeController

        @Synchronized
        fun setActiveController(controller: MediaController?) {
            _activeController = controller
        }

        /**
         * Clears activeController if it matches the dead controller.
         * Thread-safe check-and-clear prevents subsequent commands from repeatedly invoking a dead Binder proxy.
         */
        @Synchronized
        fun clearActiveControllerIf(controller: MediaController?) {
            if (controller != null && _activeController == controller) {
                _activeController = null
            }
        }

        private fun sanitizeString(str: String?): String {
            if (str == null) return ""
            return str.take(MAX_STRING_LENGTH)
        }
    }

    /**
     * Lazily creates or recovers the single-thread background executor.
     * Prevents RejectedExecutionException if Android reconnects/re-binds the service
     * within the same application process lifetime.
     */
    private fun getExecutor(): ExecutorService {
        val current = executorService
        if (current != null && !current.isShutdown && !current.isTerminated) {
            return current
        }
        return synchronized(this) {
            val existing = executorService
            if (existing != null && !existing.isShutdown && !existing.isTerminated) {
                existing
            } else {
                val newExec = Executors.newSingleThreadExecutor { runnable ->
                    Thread(runnable, "MediaSessionWorker").apply {
                        isDaemon = true
                    }
                }
                executorService = newExec
                newExec
            }
        }
    }

    private val sessionsListener = MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
        mainHandler.post {
            onSessionsChanged(controllers)
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        Log.d(TAG, "Listener connected")
        
        sessionManager = getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager
        val componentName = ComponentName(this, MediaSessionService::class.java)
        
        try {
            sessionManager?.addOnActiveSessionsChangedListener(sessionsListener, componentName)
            val controllers = sessionManager?.getActiveSessions(componentName)
            onSessionsChanged(controllers)
        } catch (e: Exception) {
            Log.e(TAG, "Error initializing active session listener", e)
        }
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        Log.d(TAG, "Listener disconnected")
        cleanupListeners()
    }

    private fun cleanupListeners() {
        try {
            sessionManager?.removeOnActiveSessionsChangedListener(sessionsListener)
        } catch (_: Exception) {}

        val entries = controllerCallbacks.values.toList()
        entries.forEach { (controller, callback) ->
            try {
                controller.unregisterCallback(callback)
            } catch (_: Exception) {}
        }
        controllerCallbacks.clear()
        setActiveController(null)
    }

    private fun onSessionsChanged(controllers: List<MediaController>?) {
        Log.d(TAG, "Sessions changed: ${controllers?.size ?: 0} active")
        
        val currentTokens = controllers?.mapNotNull {
            try { it.sessionToken } catch (_: Exception) { null }
        }?.toSet() ?: emptySet()

        // Clear activeController if its session is no longer in current sessions
        if (activeController != null) {
            val activeToken = try { activeController?.sessionToken } catch (_: Exception) { null }
            if (activeToken == null || activeToken !in currentTokens) {
                setActiveController(null)
            }
        }
        
        // Remove callbacks for sessions that are no longer active
        val toRemove = controllerCallbacks.keys.filter { token -> token !in currentTokens }
        toRemove.forEach { token ->
            controllerCallbacks.remove(token)?.let { (controller, callback) ->
                try {
                    controller.unregisterCallback(callback)
                } catch (_: Exception) {}
            }
        }
        
        // Register callback for newly discovered sessions
        controllers?.forEach { controller ->
            val token = try { controller.sessionToken } catch (_: Exception) { null }
            if (token != null && !controllerCallbacks.containsKey(token)) {
                registerControllerCallback(controller, token)
            }
        }
        
        // Prioritize any controller that is actively playing.
        // If none is playing, retain activeController if still in the list, or fall back to the first available controller.
        // This ensures activeController is bound even if all players are paused, allowing play() to resume playback.
        val playingController = controllers?.firstOrNull {
            try {
                it.playbackState?.state == PlaybackState.STATE_PLAYING
            } catch (_: Exception) { false }
        }

        val chosenController = playingController
            ?: controllers?.firstOrNull { it.sessionToken == activeController?.sessionToken }
            ?: controllers?.firstOrNull()

        chosenController?.let { controller ->
            try {
                setActiveController(controller)
                emitMediaState(controller)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to query state for chosen controller", e)
            }
        }
    }

    private fun registerControllerCallback(controller: MediaController, token: MediaSession.Token) {
        val callback = object : MediaController.Callback() {
            override fun onMetadataChanged(metadata: MediaMetadata?) {
                Log.d(TAG, "Metadata changed for ${try { controller.packageName } catch (_: Exception) { "unknown" }}")
                emitMediaState(controller)
            }

            override fun onPlaybackStateChanged(state: PlaybackState?) {
                val pkg = try { controller.packageName } catch (_: Exception) { "unknown" }
                Log.d(TAG, "Playback state changed: ${state?.state} for $pkg")
                if (state?.state == PlaybackState.STATE_PLAYING || activeController == null) {
                    setActiveController(controller)
                }
                emitMediaState(controller)
            }
        }

        try {
            controller.registerCallback(callback, mainHandler)
            controllerCallbacks[token] = Pair(controller, callback)
            Log.d(TAG, "Registered callback for ${try { controller.packageName } catch (_: Exception) { "unknown" }}")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to register callback for controller", e)
        }
    }

    private fun emitMediaState(controller: MediaController) {
        // Defensively capture state snapshot on main thread
        val pkg: String
        val metadata: MediaMetadata?
        val state: PlaybackState?

        try {
            pkg = controller.packageName ?: ""
            metadata = controller.metadata
            state = controller.playbackState
        } catch (e: android.os.DeadObjectException) {
            Log.w(TAG, "MediaController is dead during state capture, clearing reference")
            clearActiveControllerIf(controller)
            return
        } catch (e: Exception) {
            Log.w(TAG, "Error capturing controller state snapshot", e)
            return
        }

        val stateString = when (state?.state) {
            PlaybackState.STATE_PLAYING -> "playing"
            PlaybackState.STATE_PAUSED -> "paused"
            PlaybackState.STATE_STOPPED -> "stopped"
            PlaybackState.STATE_BUFFERING -> "buffering"
            else -> "unknown"
        }

        // Sanitize string inputs to defend against oversized or malicious metadata payloads
        val rawTitle = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)
        val rawArtist = metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?: metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
        val rawAlbum = metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM)

        val title = sanitizeString(rawTitle)
        val artist = sanitizeString(rawArtist)
        val album = sanitizeString(rawAlbum)
        val rawDuration = metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
        val duration = rawDuration.coerceAtLeast(0L)

        // Accurately extrapolate current position based on elapsed realtime since last update
        val rawPosition = state?.let { s ->
            var pos = s.position
            if (s.state == PlaybackState.STATE_PLAYING && s.lastPositionUpdateTime > 0L) {
                val delta = SystemClock.elapsedRealtime() - s.lastPositionUpdateTime
                val speed = if (s.playbackSpeed > 0f) s.playbackSpeed else 1.0f
                pos += (delta * speed).toLong()
            }
            pos
        } ?: 0L

        val position = if (duration > 0L) {
            rawPosition.coerceIn(0L, duration)
        } else {
            rawPosition.coerceAtLeast(0L)
        }

        try {
            getExecutor().execute {
                try {
                    // Disk I/O and JPEG compression safely performed in background on captured snapshot
                    val artworkUri = ArtworkHelper.resolveArtworkUri(pkg, metadata, cacheDir)

                    val bundle = Bundle().apply {
                        putString("package", pkg)
                        putString("title", title)
                        putString("artist", artist)
                        putString("album", album)
                        putString("state", stateString)
                        putString("artworkUri", artworkUri)
                        putLong("position", position)
                        putLong("duration", duration)
                        putLong("timestamp", System.currentTimeMillis())
                    }

                    MediaEventManager.emitEvent(bundle)
                } catch (t: Throwable) {
                    Log.e(TAG, "Error resolving artwork or emitting state in background", t)
                }
            }
        } catch (e: RejectedExecutionException) {
            Log.w(TAG, "Background executor rejected task (shutting down)", e)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        cleanupListeners()
        synchronized(this) {
            try {
                executorService?.shutdown()
            } catch (e: Exception) {
                Log.e(TAG, "Error shutting down backgroundExecutor", e)
            } finally {
                executorService = null
            }
        }
    }
}