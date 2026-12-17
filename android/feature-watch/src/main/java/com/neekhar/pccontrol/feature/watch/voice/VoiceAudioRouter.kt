package com.neekhar.pccontrol.feature.watch.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.RequiresApi

/**
 * Manages Android [AudioManager] voice communication mode, audio focus, and routing across
 * Bluetooth headset, wired headset, speakerphone, and earpiece (API 31+ `setCommunicationDevice`
 * with API 30 legacy fallback). Restores original audio state cleanly on [deactivate].
 */
class VoiceAudioRouter(
    context: Context,
    private val onRoutesChanged: (active: VoiceAudioRoute, available: List<VoiceAudioRoute>) -> Unit,
) {
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private val lock = Any()
    private var active = false
    private var previousMode: Int = AudioManager.MODE_NORMAL
    private var previousSpeakerOn: Boolean = false
    private var focusRequest: AudioFocusRequest? = null
    private var currentRoute: VoiceAudioRoute = VoiceAudioRoute.SPEAKER
    private var availableRoutes: List<VoiceAudioRoute> = listOf(VoiceAudioRoute.SPEAKER, VoiceAudioRoute.EARPIECE)

    private var commDeviceListener: Any? = null

    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            handleDevicesChanged(addedDevices)
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            handleDevicesChanged(null)
        }
    }

    fun activate() {
        synchronized(lock) {
            if (active) return
            active = true
            previousMode = audioManager.mode
            @Suppress("DEPRECATION")
            previousSpeakerOn = audioManager.isSpeakerphoneOn

            requestVoiceFocusLocked()
            runCatching {
                audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            }.onFailure { Log.w(TAG, "Failed to enter MODE_IN_COMMUNICATION", it) }

            runCatching {
                audioManager.registerAudioDeviceCallback(audioDeviceCallback, mainHandler)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                registerCommDeviceListenerApi31Locked()
            }

            availableRoutes = detectAvailableRoutesLocked()
            val preferred = when {
                VoiceAudioRoute.BLUETOOTH in availableRoutes -> VoiceAudioRoute.BLUETOOTH
                VoiceAudioRoute.WIRED_HEADSET in availableRoutes -> VoiceAudioRoute.WIRED_HEADSET
                VoiceAudioRoute.SPEAKER in availableRoutes -> VoiceAudioRoute.SPEAKER
                else -> availableRoutes.firstOrNull() ?: VoiceAudioRoute.EARPIECE
            }
            applyRouteLocked(preferred)
        }
        notifyRoutes()
    }

    fun setRoute(route: VoiceAudioRoute) {
        synchronized(lock) {
            if (!active) return
            availableRoutes = detectAvailableRoutesLocked()
            val target = if (route in availableRoutes) route else availableRoutes.firstOrNull() ?: route
            applyRouteLocked(target)
        }
        notifyRoutes()
    }

    fun cycleRoute(): VoiceAudioRoute {
        val next: VoiceAudioRoute
        synchronized(lock) {
            availableRoutes = detectAvailableRoutesLocked()
            next = VoiceProtocol.nextRoute(currentRoute, availableRoutes)
            if (active) {
                applyRouteLocked(next)
            } else {
                currentRoute = next
            }
        }
        notifyRoutes()
        return next
    }

    fun deactivate() {
        synchronized(lock) {
            if (!active) return
            active = false

            runCatching { audioManager.unregisterAudioDeviceCallback(audioDeviceCallback) }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                unregisterCommDeviceListenerApi31Locked()
                runCatching { audioManager.clearCommunicationDevice() }
            } else {
                @Suppress("DEPRECATION")
                runCatching {
                    audioManager.stopBluetoothSco()
                    audioManager.isBluetoothScoOn = false
                    audioManager.isSpeakerphoneOn = previousSpeakerOn
                }
            }

            runCatching {
                audioManager.mode = previousMode
            }.onFailure { Log.w(TAG, "Failed to restore audio mode", it) }

            focusRequest?.let { req ->
                runCatching { audioManager.abandonAudioFocusRequest(req) }
            }
            focusRequest = null
        }
    }

    private fun notifyRoutes() {
        val (route, routes) = synchronized(lock) { currentRoute to availableRoutes }
        onRoutesChanged(route, routes)
    }

    private fun handleDevicesChanged(addedDevices: Array<out AudioDeviceInfo>?) {
        synchronized(lock) {
            if (!active) return
            val prevRoutes = availableRoutes
            val nextRoutes = detectAvailableRoutesLocked()
            availableRoutes = nextRoutes

            val newlyAddedBt = addedDevices?.any { isBluetoothCommType(it.type) } == true &&
                VoiceAudioRoute.BLUETOOTH !in prevRoutes &&
                VoiceAudioRoute.BLUETOOTH in nextRoutes
            val newlyAddedWired = addedDevices?.any { isWiredHeadsetType(it.type) } == true &&
                VoiceAudioRoute.WIRED_HEADSET !in prevRoutes &&
                VoiceAudioRoute.WIRED_HEADSET in nextRoutes

            when {
                newlyAddedBt -> applyRouteLocked(VoiceAudioRoute.BLUETOOTH)
                newlyAddedWired -> applyRouteLocked(VoiceAudioRoute.WIRED_HEADSET)
                currentRoute !in nextRoutes -> {
                    val fallback = when {
                        VoiceAudioRoute.BLUETOOTH in nextRoutes -> VoiceAudioRoute.BLUETOOTH
                        VoiceAudioRoute.WIRED_HEADSET in nextRoutes -> VoiceAudioRoute.WIRED_HEADSET
                        VoiceAudioRoute.SPEAKER in nextRoutes -> VoiceAudioRoute.SPEAKER
                        else -> VoiceAudioRoute.EARPIECE
                    }
                    applyRouteLocked(fallback)
                }
            }
        }
        notifyRoutes()
    }

    private fun requestVoiceFocusLocked() {
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(attrs)
            .setAcceptsDelayedFocusGain(false)
            .setOnAudioFocusChangeListener { /* Keep voice alive even on transient focus ducks */ }
            .build()
        focusRequest = req
        runCatching { audioManager.requestAudioFocus(req) }
            .onFailure { Log.w(TAG, "Audio focus request failed", it) }
    }

    private fun detectAvailableRoutesLocked(): List<VoiceAudioRoute> {
        val routes = mutableListOf<VoiceAudioRoute>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val devices = runCatching { audioManager.availableCommunicationDevices }.getOrDefault(emptyList())
            if (devices.any { isBluetoothCommType(it.type) }) routes.add(VoiceAudioRoute.BLUETOOTH)
            if (devices.any { isWiredHeadsetType(it.type) }) routes.add(VoiceAudioRoute.WIRED_HEADSET)
            if (devices.any { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }) routes.add(VoiceAudioRoute.SPEAKER)
            if (devices.any { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }) routes.add(VoiceAudioRoute.EARPIECE)
        } else {
            val outputs = runCatching {
                audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList()
            }.getOrDefault(emptyList())
            if (outputs.any { isBluetoothCommType(it.type) }) routes.add(VoiceAudioRoute.BLUETOOTH)
            if (outputs.any { isWiredHeadsetType(it.type) }) routes.add(VoiceAudioRoute.WIRED_HEADSET)
            routes.add(VoiceAudioRoute.SPEAKER)
            if (outputs.any { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }) {
                routes.add(VoiceAudioRoute.EARPIECE)
            }
        }
        if (routes.isEmpty()) {
            routes.add(VoiceAudioRoute.SPEAKER)
            routes.add(VoiceAudioRoute.EARPIECE)
        }
        return routes.distinct()
    }

    private fun applyRouteLocked(route: VoiceAudioRoute) {
        currentRoute = route
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            applyRouteApi31Locked(route)
        } else {
            applyRouteLegacyLocked(route)
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun applyRouteApi31Locked(route: VoiceAudioRoute) {
        val devices = runCatching { audioManager.availableCommunicationDevices }.getOrDefault(emptyList())
        val targetDevice = when (route) {
            VoiceAudioRoute.BLUETOOTH -> devices.firstOrNull { isBluetoothCommType(it.type) }
            VoiceAudioRoute.WIRED_HEADSET -> devices.firstOrNull { isWiredHeadsetType(it.type) }
            VoiceAudioRoute.SPEAKER -> devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            VoiceAudioRoute.EARPIECE -> devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }
        }
        if (targetDevice != null) {
            val ok = runCatching { audioManager.setCommunicationDevice(targetDevice) }.getOrDefault(false)
            if (!ok) {
                Log.w(TAG, "setCommunicationDevice returned false for $route (${targetDevice.type})")
            }
        } else {
            runCatching { audioManager.clearCommunicationDevice() }
        }
    }

    @Suppress("DEPRECATION")
    private fun applyRouteLegacyLocked(route: VoiceAudioRoute) {
        runCatching {
            when (route) {
                VoiceAudioRoute.BLUETOOTH -> {
                    audioManager.isSpeakerphoneOn = false
                    audioManager.startBluetoothSco()
                    audioManager.isBluetoothScoOn = true
                }
                VoiceAudioRoute.WIRED_HEADSET -> {
                    audioManager.stopBluetoothSco()
                    audioManager.isBluetoothScoOn = false
                    audioManager.isSpeakerphoneOn = false
                }
                VoiceAudioRoute.SPEAKER -> {
                    audioManager.stopBluetoothSco()
                    audioManager.isBluetoothScoOn = false
                    audioManager.isSpeakerphoneOn = true
                }
                VoiceAudioRoute.EARPIECE -> {
                    audioManager.stopBluetoothSco()
                    audioManager.isBluetoothScoOn = false
                    audioManager.isSpeakerphoneOn = false
                }
            }
        }.onFailure { Log.w(TAG, "Legacy audio routing failed for $route", it) }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun registerCommDeviceListenerApi31Locked() {
        val listener = AudioManager.OnCommunicationDeviceChangedListener { device ->
            val mapped = device?.let { mapDeviceToRoute(it.type) } ?: return@OnCommunicationDeviceChangedListener
            val changed = synchronized(lock) {
                if (!active) return@OnCommunicationDeviceChangedListener
                availableRoutes = detectAvailableRoutesLocked()
                if (currentRoute != mapped) {
                    currentRoute = mapped
                    true
                } else {
                    false
                }
            }
            if (changed) notifyRoutes()
        }
        commDeviceListener = listener
        runCatching {
            audioManager.addOnCommunicationDeviceChangedListener(appContext.mainExecutor, listener)
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun unregisterCommDeviceListenerApi31Locked() {
        val listener = commDeviceListener as? AudioManager.OnCommunicationDeviceChangedListener ?: return
        commDeviceListener = null
        runCatching { audioManager.removeOnCommunicationDeviceChangedListener(listener) }
    }

    private fun isBluetoothCommType(type: Int): Boolean =
        type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && type == AudioDeviceInfo.TYPE_BLE_HEADSET) ||
            type == AudioDeviceInfo.TYPE_HEARING_AID

    private fun isWiredHeadsetType(type: Int): Boolean =
        type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
            type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
            type == AudioDeviceInfo.TYPE_USB_HEADSET

    private fun mapDeviceToRoute(type: Int): VoiceAudioRoute? = when {
        isBluetoothCommType(type) -> VoiceAudioRoute.BLUETOOTH
        isWiredHeadsetType(type) -> VoiceAudioRoute.WIRED_HEADSET
        type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> VoiceAudioRoute.SPEAKER
        type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> VoiceAudioRoute.EARPIECE
        else -> null
    }

    companion object {
        private const val TAG = "VoiceAudioRouter"
    }
}
