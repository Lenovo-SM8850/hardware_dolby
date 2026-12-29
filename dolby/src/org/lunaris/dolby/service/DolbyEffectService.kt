/*
 * SPDX-FileCopyrightText: 2026 kenway214
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lunaris.dolby.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import org.lunaris.dolby.DolbyConstants
import org.lunaris.dolby.data.DeviceStateManager
import org.lunaris.dolby.data.DolbyRepository

class DolbyEffectService : Service() {

    private val audioManager by lazy { getSystemService(AudioManager::class.java) }
    private val dolbyPrefs: SharedPreferences by lazy {
        getSharedPreferences("dolby_prefs", Context.MODE_PRIVATE)
    }
    private val isDeviceStateMemoryEnabled: Boolean
        get() = dolbyPrefs.getBoolean(DolbyConstants.PREF_DEVICE_STATE_MEMORY, false)
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var repository: DolbyRepository
    private lateinit var deviceStateManager: DeviceStateManager
    private var previousActiveDevice: AudioDeviceInfo? = null
    private var hadActivePlayback = false
    private var applyRetryAttempt = 0
    private var applyRetryPending = false
    private var destroyed = false
    private val applyRetry = Runnable {
        applyRetryPending = false
        applySavedStateOrRetry()
    }

    private fun cancelApplyRetry() {
        handler.removeCallbacks(applyRetry)
        applyRetryPending = false
        applyRetryAttempt = 0
    }

    private fun applySavedStateOrRetry() {
        if (destroyed) return
        if (repository.applySavedState()) {
            cancelApplyRetry()
        } else if (!applyRetryPending) {
            if (applyRetryAttempt < APPLY_RETRY_DELAYS.size) {
                val delay = APPLY_RETRY_DELAYS[applyRetryAttempt++]
                applyRetryPending = true
                handler.postDelayed(applyRetry, delay)
            } else {
                Log.w(TAG, "Saved state restore retries exhausted")
                applyRetryAttempt = 0
            }
        }
    }

    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<AudioDeviceInfo>) {
            Log.d(TAG, "Devices added: ${addedDevices.map { it.debugString() }}")
            handleDeviceChange()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<AudioDeviceInfo>) {
            Log.d(TAG, "Devices removed: ${removedDevices.map { it.debugString() }}")
            handleDeviceChange()
        }
    }

    private val playbackCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
            val isActive = configs?.any { it.isActive } == true
            val playbackStarted = isActive && !hadActivePlayback
            hadActivePlayback = isActive
            if (getCurrentOutputDevice()?.id != previousActiveDevice?.id) {
                handleDeviceChange()
            } else if (playbackStarted) {
                applySavedStateOrRetry()
            }
        }
    }

    // The effect of the old audio server is gone. Playback that was active then may not be
    // reported as started again, so do not wait for that.
    private val audioServerCallback = object : AudioManager.AudioServerStateCallback() {
        override fun onAudioServerUp() {
            Log.i(TAG, "Audio server restarted, applying saved state")
            cancelApplyRetry()
            applySavedStateOrRetry()
        }
    }

    override fun onCreate() {
        super.onCreate()
        repository = DolbyRepository(this)
        deviceStateManager = DeviceStateManager(this)

        restoreCurrentDeviceState()

        audioManager.registerAudioDeviceCallback(audioDeviceCallback, handler)
        audioManager.registerAudioPlaybackCallback(playbackCallback, handler)
        audioManager.setAudioServerStateCallback(mainExecutor, audioServerCallback)
        instance = this
        Log.d(TAG, "Dolby effect service created")
    }

    private fun restoreCurrentDeviceState() {
        val currentDevice = getCurrentOutputDevice()

        if (currentDevice != null) {
            previousActiveDevice = currentDevice
            repository.updateSpeakerState()

            if (isDeviceStateMemoryEnabled) {
                val key = deviceStateManager.deviceKey(currentDevice)
                Log.d(TAG, "Restoring snapshot for current device: $key")
                val restored = deviceStateManager.restoreSnapshot(key, repository)
                if (!restored) {
                    applySavedStateOrRetry()
                }
            } else {
                applySavedStateOrRetry()
            }
        } else {
            repository.updateSpeakerState()
            applySavedStateOrRetry()
            previousActiveDevice = null
        }
    }

    private fun handleDeviceChange() {
        val newDevice = getCurrentOutputDevice()
        val oldDevice = previousActiveDevice

        if (oldDevice?.id == newDevice?.id) {
            repository.updateSpeakerState()
            return
        }

        if (oldDevice != null && isDeviceStateMemoryEnabled) {
            val oldKey = deviceStateManager.deviceKey(oldDevice)
            Log.d(TAG, "Saving snapshot for previous device: $oldKey")
            deviceStateManager.saveSnapshot(oldKey, repository)
        }

        repository.updateSpeakerState()

        if (newDevice != null) {
            val newKey = deviceStateManager.deviceKey(newDevice)
            if (isDeviceStateMemoryEnabled) {
                Log.d(TAG, "Restoring snapshot for new device: $newKey")
                val restored = deviceStateManager.restoreSnapshot(newKey, repository)
                if (!restored) {
                    Log.d(TAG, "First time device, applying saved state as base")
                    applySavedStateOrRetry()
                }
            } else {
                Log.d(TAG, "Device state memory disabled, applying saved state")
                applySavedStateOrRetry()
            }
            previousActiveDevice = newDevice
        } else {
            applySavedStateOrRetry()
            previousActiveDevice = null
        }
    }

    private fun getCurrentOutputDevice(): AudioDeviceInfo? {
        val routedDevice = try {
            audioManager
                .getDevicesForAttributes(ATTRIBUTES_MEDIA)
                .firstOrNull()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to get active media route", e)
            null
        } ?: return null

        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val routedAddress = routedDevice.address.orEmpty()

        return outputs.firstOrNull { device ->
            device.isSink &&
                device.type == routedDevice.type &&
                (routedAddress.isEmpty() || device.address == routedAddress)
        } ?: outputs.firstOrNull { device ->
            device.isSink && device.type == routedDevice.type
        }.also { device ->
            if (device == null) {
                Log.w(
                    TAG,
                    "Unable to map active media route: " +
                        "type=${routedDevice.type}, address=${routedDevice.address}"
                )
            }
        }
    }

    private fun AudioDeviceInfo.debugString(): String =
        "name=$productName,type=$type,id=$id,address=$address,isSink=$isSink"

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        applySavedStateOrRetry()
        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        instance = null
        destroyed = true
        cancelApplyRetry()
        if (isDeviceStateMemoryEnabled) {
            previousActiveDevice?.let { device ->
                val key = deviceStateManager.deviceKey(device)
                deviceStateManager.saveSnapshot(key, repository)
            }
        }
        audioManager.unregisterAudioDeviceCallback(audioDeviceCallback)
        audioManager.unregisterAudioPlaybackCallback(playbackCallback)
        audioManager.clearAudioServerStateCallback()
        repository.close()
        handler.removeCallbacksAndMessages(null)
        Log.d(TAG, "Dolby effect service destroyed")
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "DolbyEffectService"
        private val APPLY_RETRY_DELAYS = longArrayOf(200, 500, 1000, 2000)

        private val ATTRIBUTES_MEDIA = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()

        // The running service; set and read on the main thread.
        private var instance: DolbyEffectService? = null

        /** Key of the output device whose state is active, null without one. Main thread only. */
        internal fun getActiveDeviceKey(): String? = instance?.run {
            previousActiveDevice?.let { deviceStateManager.deviceKey(it) }
        }

        /** Follows saved settings that were replaced as a whole. Main thread only. */
        internal fun onSettingsReplaced(context: Context, enabled: Boolean) {
            val service = instance
            val prefs = context.getSharedPreferences("dolby_prefs", Context.MODE_PRIVATE)
            if (!enabled && !prefs.getBoolean(DolbyConstants.PREF_DEVICE_STATE_MEMORY, false)) {
                stop(context)
            } else if (service == null) {
                start(context)
            } else {
                service.cancelApplyRetry()
                service.repository.updateSpeakerState()
                service.applySavedStateOrRetry()
            }
        }

        fun start(context: Context) {
            val intent = Intent(context, DolbyEffectService::class.java)
            context.startService(intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, DolbyEffectService::class.java)
            context.stopService(intent)
        }
    }
}
