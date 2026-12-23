package com.slickstream.cast

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import android.view.KeyEvent
import androidx.media3.cast.CastPlayer
import androidx.media3.cast.SessionAvailabilityListener
import com.google.android.gms.cast.framework.CastStateListener
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastState
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.slickstream.core.common.DeviceProfile
import dagger.hilt.android.qualifiers.ApplicationContext
import java.net.Inet4Address
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext

/**
 * Thin wrapper around [CastContext]. Loads the Cast framework in the background, and only on phones
 * with Google Play services (a TV never casts out), and selects the physical LAN interface for the
 * phone's Cast media bridge. Until the load finishes everything here reports "not connected".
 */
@Singleton
class CastManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val deviceProfile: DeviceProfile,
) {
    // CastPlayer.release() ends the SDK session, even with stopReceiver=false. Own one adapter
    // for the app lifetime so leaving a movie does not discard the TV chosen while browsing.
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private var sharedPlayer: CastPlayer? = null
    private var playbackOwner: Any? = null
    private val volumeKeys = CastVolumeKeys()

    data class Volume(val level: Float, val muted: Boolean)

    fun volumeSnapshot(): Volume? = runCatching {
        val session = castContext?.sessionManager?.currentCastSession ?: return null
        val media = session.remoteMediaClient?.mediaStatus
        Volume((session.volume * (media?.streamVolume ?: 1.0)).toFloat().coerceIn(0f, 1f),
            session.isMute || media?.isMute == true)
    }.getOrNull()

    /** Both the on-screen slider and hardware keys change the same combined receiver volume. */
    fun setVolume(volume: Float) {
        runCatching {
            val session = castContext?.sessionManager?.currentCastSession ?: return
            val level = volume.coerceIn(0f, 1f).toDouble()
            val deviceLevel = session.volume
            if (deviceLevel > 0.0 && level <= deviceLevel) {
                session.remoteMediaClient?.setStreamVolume(level / deviceLevel)
            } else {
                session.remoteMediaClient?.setStreamVolume(1.0)
                runCatching { session.volume = level }
            }
            session.remoteMediaClient?.setStreamMute(false)
            runCatching { session.setMute(false) }
            volumeKeys.volumeRequested(level.toFloat())
        }.onFailure { Log.w(TAG, "Cast volume command failed", it) }
    }

    fun setMuted(muted: Boolean) {
        runCatching {
            val session = castContext?.sessionManager?.currentCastSession ?: return
            session.remoteMediaClient?.setStreamMute(muted)
            runCatching { session.setMute(muted) }
        }.onFailure { Log.w(TAG, "Cast mute command failed", it) }
    }

    fun dispatchVolumeKey(event: KeyEvent): Boolean {
        if (event.keyCode != KeyEvent.KEYCODE_VOLUME_UP && event.keyCode != KeyEvent.KEYCODE_VOLUME_DOWN &&
            event.keyCode != KeyEvent.KEYCODE_VOLUME_MUTE) return false
        val session = castContext?.sessionManager?.currentCastSession
        // A selected TV alone must not steal local volume. Paused/buffering Cast media still counts.
        val receiver = session?.takeIf {
            playbackOwner != null && it.isConnected && it.remoteMediaClient?.hasMediaSession() == true
        }
        val volume = if (receiver != null) volumeSnapshot() else null
        return volumeKeys.handle(event.keyCode, event.action, event.repeatCount,
            receiver.takeIf { volume != null }, volume?.level ?: 0f,
            setVolume = ::setVolume, toggleMute = { setMuted(volume?.muted != true) })
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun acquirePlayer(owner: Any, listener: SessionAvailabilityListener): CastPlayer? {
        val ctx = castContext ?: return null
        val player = sharedPlayer ?: CastPlayer(ctx, CastMediaItemConverter()).also { sharedPlayer = it }
        playbackOwner = owner
        player.setSessionAvailabilityListener(listener)
        return player
    }

    /** Stop this video's media before its HTTP bridge closes, but keep the selected TV connected. */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun detachPlayer(owner: Any, stopMedia: Boolean) {
        if (playbackOwner !== owner) return
        playbackOwner = null
        sharedPlayer?.setSessionAvailabilityListener(null)
        if (stopMedia) runCatching { castContext?.sessionManager?.currentCastSession?.remoteMediaClient?.stop() }
    }

    fun connectionSnapshot(): CastConnectionState {
        val ctx = castContext ?: return CastConnectionState(available = !loadFailed)
        return CastConnectionState(
            connected = ctx.castState == CastState.CONNECTED,
            connecting = ctx.castState == CastState.CONNECTING,
            deviceName = ctx.sessionManager.currentCastSession?.castDevice?.friendlyName,
        )
    }

    /** Collected on main; listen even before any player exists. Discovery starts with the chooser. */
    val connection: Flow<CastConnectionState> = callbackFlow {
        awaitContext()
        trySend(connectionSnapshot())
        // After a failed load this waits for a later tap on the Cast button to succeed.
        val ctx = loadedContext.filterNotNull().first()
        val listener = CastStateListener { trySend(connectionSnapshot()) }
        ctx.addCastStateListener(listener)
        trySend(connectionSnapshot())
        awaitClose { ctx.removeCastStateListener(listener) }
    }

    /** Null until [awaitContext] has loaded it, and for good when Cast is unavailable on this device. */
    val castContext: CastContext? get() = loadedContext.value

    private val loadedContext = MutableStateFlow<CastContext?>(null)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var loading: Deferred<CastContext?>? = null

    /** On a TV there is nothing to load, so Cast is unavailable from the start. */
    @Volatile
    private var loadFailed = deviceProfile.isTv

    /**
     * The Cast framework, loading it on first use. Call on the main thread; the slow part (pulling the
     * Cast module out of Play services) runs on a background thread. Null when unavailable; asking again
     * tries again, since the user may have just updated Play services.
     */
    suspend fun awaitContext(): CastContext? {
        castContext?.let { return it }
        if (deviceProfile.isTv) return null
        val load = loading?.takeIf { it.isActive } ?: scope.async { loadContext() }.also { loading = it }
        return load.await()
    }

    private suspend fun loadContext(): CastContext? {
        val loaded = try {
            val playServices = withContext(Dispatchers.IO) {
                GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(context)
            }
            if (playServices == ConnectionResult.SUCCESS) {
                CastContext.getSharedInstance(context, Dispatchers.IO.asExecutor()).await()
            } else null
        } catch (t: Throwable) {
            Log.w(TAG, "Cast unavailable", t)
            null
        }
        loadedContext.value = loaded
        loadFailed = loaded == null
        return loaded
    }

    val isAvailable: Boolean get() = castContext != null

    fun isConnected(): Boolean =
        castContext?.castState == CastState.CONNECTED

    /** End the current Cast session (Stop Casting). Must run on the main thread (callers do). */
    fun stopCasting(stopReceiver: Boolean = true) {
        runCatching { castContext?.sessionManager?.endCurrentSession(stopReceiver) }
            .onFailure { Log.w(TAG, "endCurrentSession failed", it) }
    }

    fun startHosting() {
        CastStreamingService.start(context)
    }

    fun stopHosting() {
        CastStreamingService.stop(context)
    }

    /** Pick the physical LAN, never a cellular/VPN address that the receiver cannot reach. */
    fun lanAddress(): String? = try {
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        connectivity.allNetworks.asSequence()
            .filter { network ->
                val caps = connectivity.getNetworkCapabilities(network)
                caps != null && !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                    (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
            }
            .flatMap { connectivity.getLinkProperties(it)?.linkAddresses.orEmpty().asSequence() }
            .map { it.address }
            .firstOrNull { it is Inet4Address && !it.isLoopbackAddress && !it.isLinkLocalAddress }
            ?.hostAddress
    } catch (t: Throwable) {
        Log.w(TAG, "LAN address unavailable", t)
        null
    }

    private companion object {
        const val TAG = "CastManager"
    }
}
