package expo.modules.mediasession

import expo.modules.kotlin.modules.Module
import expo.modules.kotlin.modules.ModuleDefinition
import android.content.ComponentName
import android.content.Intent
import android.provider.Settings
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.media.session.PlaybackState
import android.util.Log

class MediaSessionModule : Module() {
    companion object {
        private const val TAG = "MediaSessionModule"
        private const val MAX_SEEK_POSITION = 86400000L // 24 hours max bounds
    }

    override fun definition() = ModuleDefinition {
        Name("MediaSession")

        Events("onMediaChanged")

        Function("requestPermission") {
            try {
                // On Android 11+ (API 30+), try opening directly to this app's notification listener toggle
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val directIntent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS).apply {
                        val component = ComponentName(context, MediaSessionService::class.java).flattenToString()
                        putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, component)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    if (directIntent.resolveActivity(context.packageManager) != null) {
                        context.startActivity(directIntent)
                        return@Function
                    }
                }

                val intent = Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS")
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (intent.resolveActivity(context.packageManager) != null) {
                    context.startActivity(intent)
                } else {
                    Log.w(TAG, "Notification listener settings activity not found on device")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start notification listener settings", e)
            }
        }

        Function("hasPermission") {
            val packageName = context.packageName
            try {
                val enabledPackages = androidx.core.app.NotificationManagerCompat.getEnabledListenerPackages(context)
                if (enabledPackages.contains(packageName)) {
                    return@Function true
                }
            } catch (_: Throwable) {
                // Fallback to Settings.Secure below
            }

            try {
                val flat = Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners")
                    ?: return@Function false
                val names = flat.split(":")
                for (name in names) {
                    val component = ComponentName.unflattenFromString(name)
                    if (component != null && component.packageName == packageName) {
                        return@Function true
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Error checking enabled_notification_listeners", e)
            }
            return@Function false
        }

        Function("play") {
            safeTransportAction { it.play() }
        }

        Function("pause") {
            safeTransportAction { it.pause() }
        }

        Function("skipNext") {
            safeTransportAction { it.skipToNext() }
        }

        Function("skipPrevious") {
            safeTransportAction { it.skipToPrevious() }
        }

        Function("seekTo") { position: Long ->
            if (position in 0L..MAX_SEEK_POSITION) {
                safeTransportAction { controls ->
                    val duration = try {
                        MediaSessionService.activeController?.metadata?.getLong(android.media.MediaMetadata.METADATA_KEY_DURATION) ?: -1L
                    } catch (_: Exception) { -1L }
                    val targetPos = if (duration > 0L) {
                        position.coerceIn(0L, duration)
                    } else {
                        position
                    }
                    controls.seekTo(targetPos)
                }
            }
        }

        Function("getState") {
            val controller = MediaSessionService.activeController ?: return@Function null
            
            val pkg: String
            val metadata: android.media.MediaMetadata?
            val state: PlaybackState?

            try {
                pkg = controller.packageName ?: ""
                metadata = controller.metadata
                state = controller.playbackState
            } catch (e: android.os.DeadObjectException) {
                Log.w(TAG, "MediaController is dead during getState, clearing reference")
                MediaSessionService.clearActiveControllerIf(controller)
                return@Function null
            } catch (e: Exception) {
                Log.w(TAG, "Error querying controller in getState", e)
                return@Function null
            }
            
            val stateString = when (state?.state) {
                PlaybackState.STATE_PLAYING -> "playing"
                PlaybackState.STATE_PAUSED -> "paused"
                PlaybackState.STATE_STOPPED -> "stopped"
                PlaybackState.STATE_BUFFERING -> "buffering"
                else -> "unknown"
            }

            val rawTitle = metadata?.getString(android.media.MediaMetadata.METADATA_KEY_TITLE)
            val rawArtist = metadata?.getString(android.media.MediaMetadata.METADATA_KEY_ARTIST)
                ?: metadata?.getString(android.media.MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
            val rawAlbum = metadata?.getString(android.media.MediaMetadata.METADATA_KEY_ALBUM)

            val title = (rawTitle ?: "").take(1000)
            val artist = (rawArtist ?: "").take(1000)
            val album = (rawAlbum ?: "").take(1000)
            val rawDuration = metadata?.getLong(android.media.MediaMetadata.METADATA_KEY_DURATION) ?: 0L
            val duration = rawDuration.coerceAtLeast(0L)

            // Extrapolate position in real-time based on elapsed realtime clock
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

            // Fast non-blocking lookup for cached artwork to keep getState() instant and avoid UI thread jank
            val artworkUri = try {
                ArtworkHelper.getCachedArtworkUri(pkg, metadata, context.cacheDir)
            } catch (e: Exception) {
                Log.e(TAG, "Error resolving cached artwork in getState", e)
                null
            }

            val result = mutableMapOf<String, Any?>(
                "package" to pkg,
                "title" to title,
                "artist" to artist,
                "album" to album,
                "state" to stateString,
                "position" to position,
                "duration" to duration,
                "timestamp" to System.currentTimeMillis()
            )

            if (artworkUri != null) {
                result["artworkUri"] = artworkUri
            }

            result
        }

        OnStartObserving {
            MediaEventManager.setListener { bundle ->
                try {
                    sendEvent("onMediaChanged", bundleToMap(bundle))
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to send onMediaChanged event to JS runtime", e)
                }
            }
        }

        OnStopObserving {
            MediaEventManager.setListener(null)
        }
    }

    private fun safeTransportAction(action: (android.media.session.MediaController.TransportControls) -> Unit) {
        val controller = MediaSessionService.activeController ?: return
        try {
            val controls = controller.transportControls
            if (controls != null) {
                action(controls)
            }
        } catch (e: android.os.DeadObjectException) {
            Log.w(TAG, "MediaController is dead or process terminated, clearing reference", e)
            MediaSessionService.clearActiveControllerIf(controller)
        } catch (e: SecurityException) {
            Log.w(TAG, "SecurityException calling transport control", e)
        } catch (e: Exception) {
            Log.e(TAG, "Unexpected error calling transport control", e)
        }
    }

    private fun bundleToMap(bundle: Bundle): Map<String, Any?> {
        val map = mutableMapOf<String, Any?>()
        for (key in bundle.keySet()) {
            map[key] = bundle.get(key)
        }
        return map
    }

    private val context
        get() = requireNotNull(appContext.reactContext) { "React Application Context is null" }
}