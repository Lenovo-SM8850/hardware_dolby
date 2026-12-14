/*
 * Copyright (C) 2024-2025 Lunaris AOSP
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lunaris.dolby.service

import android.app.ActivityManager
import android.app.ActivityTaskManager
import android.app.Service
import android.app.TaskStackListener
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import org.lunaris.dolby.DolbyConstants
import org.lunaris.dolby.R
import org.lunaris.dolby.data.AppProfileManager
import org.lunaris.dolby.data.DolbyRepository
import org.lunaris.dolby.utils.ToastHelper
import java.util.concurrent.atomic.AtomicReference

class AppProfileMonitorService : Service() {

    private val switchHandler = Handler(Looper.getMainLooper())
    private lateinit var appProfileManager: AppProfileManager
    private lateinit var dolbyRepository: DolbyRepository
    private lateinit var audioManager: AudioManager
    private val lastPackageName = AtomicReference<String?>(null)
    private var originalProfile: Int = -1
    private var isMonitoring = false
    private var pendingSwitchRunnable: Runnable? = null
    private var hasOriginalProfile = false
    private var lastProfileChangeTime: Long = 0
    private val playbackStartTimes = HashMap<Int, Long>()
    private var playbackCallbackRegistered = false
    private var appliedPackage: String? = null
    private var appliedProfile = -1

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<AudioDeviceInfo>) {
            // Evaluations are skipped without headphones in headphone-only mode, so catch up.
            if (!isMonitoring) return
            val prefs = getSharedPreferences("dolby_prefs", Context.MODE_PRIVATE)
            if (prefs.getBoolean("app_profile_headphone_only", false)) {
                scheduleEvaluation()
            }
        }
    }

    private val modeChangedListener = AudioManager.OnModeChangedListener { _ ->
        // A call ends without a playback change, so catch up on the mode change.
        if (isMonitoring) {
            scheduleEvaluation()
        }
    }

    private val playbackCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
            if (!isMonitoring) return
            val before = HashSet(playbackStartTimes.keys)
            updatePlayback(configs.orEmpty())
            if (before != playbackStartTimes.keys) {
                scheduleEvaluation()
            }
        }
    }

    private val taskStackListener = object : TaskStackListener() {
        override fun onTaskMovedToFront(taskInfo: ActivityManager.RunningTaskInfo) {
            val pkg = taskInfo.topActivity?.packageName ?: return
            switchHandler.post { handleForegroundPackage(pkg) }
        }

        override fun onTaskStackChanged() {
            switchHandler.post { checkCurrentTopApp() }
        }
    }

    override fun onCreate() {
        super.onCreate()
        appProfileManager = AppProfileManager(this)
        dolbyRepository = DolbyRepository(this)
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_MONITORING -> {
                captureOriginalProfile()
                startMonitoring()
            }
            ACTION_STOP_MONITORING -> {
                stopMonitoring()
                stopSelf(startId)
            }
            else -> {
                if (AppProfileManager.isMonitoringEnabled(this)) {
                    captureOriginalProfile()
                    startMonitoring()
                } else {
                    stopSelf()
                }
            }
        }
        return START_STICKY
    }

    private fun captureOriginalProfile() {
        if (hasOriginalProfile) return

        val prefs = getSharedPreferences("dolby_prefs", Context.MODE_PRIVATE)
        val persisted = prefs.getInt(PREF_ORIGINAL_PROFILE, -1)
        if (persisted >= 0) {
            originalProfile = persisted
            DolbyConstants.dlog(TAG, "Recovered original profile from prefs: $originalProfile")
        } else {
            originalProfile = prefs.getString(DolbyConstants.PREF_PROFILE, "0")?.toIntOrNull() ?: 0
            prefs.edit().putInt(PREF_ORIGINAL_PROFILE, originalProfile).apply()
            DolbyConstants.dlog(TAG, "Captured original profile: $originalProfile")
        }
        hasOriginalProfile = true
    }

    private fun startMonitoring() {
        if (!isMonitoring) {
            try {
                ActivityTaskManager.getService().registerTaskStackListener(taskStackListener)
                isMonitoring = true
                DolbyConstants.dlog(TAG, "Started event-driven monitoring (original profile: $originalProfile)")
                checkCurrentTopApp()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to register TaskStackListener", e)
            }
        }
        // Outside the check above, so a later start retries callbacks that failed to register.
        if (isMonitoring && !playbackCallbackRegistered && registerPlaybackCallbacks()) {
            try {
                updatePlayback(audioManager.activePlaybackConfigurations)
                if (playbackStartTimes.isNotEmpty()) {
                    scheduleEvaluation()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to read active playback", e)
            }
        }
    }

    /** Registers all callbacks, or none of them if one fails. */
    private fun registerPlaybackCallbacks(): Boolean {
        return try {
            audioManager.registerAudioPlaybackCallback(playbackCallback, switchHandler)
            audioManager.registerAudioDeviceCallback(deviceCallback, switchHandler)
            audioManager.addOnModeChangedListener(mainExecutor, modeChangedListener)
            playbackCallbackRegistered = true
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to register playback callbacks", e)
            unregisterPlaybackCallbacks()
            false
        }
    }

    private fun unregisterPlaybackCallbacks() {
        // One by one: after a failed registration, some of them are not registered.
        runCatching { audioManager.unregisterAudioPlaybackCallback(playbackCallback) }
        runCatching { audioManager.unregisterAudioDeviceCallback(deviceCallback) }
        runCatching { audioManager.removeOnModeChangedListener(modeChangedListener) }
        playbackCallbackRegistered = false
    }

    private fun stopMonitoring() {
        getSharedPreferences("dolby_prefs", Context.MODE_PRIVATE)
            .edit().remove(PREF_ORIGINAL_PROFILE).apply()

        if (isMonitoring) {
            isMonitoring = false
            try {
                ActivityTaskManager.getService().unregisterTaskStackListener(taskStackListener)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to unregister TaskStackListener", e)
            }

            if (playbackCallbackRegistered) {
                unregisterPlaybackCallbacks()
            }
            playbackStartTimes.clear()
            appliedPackage = null
            appliedProfile = -1

            synchronized(this) {
                pendingSwitchRunnable?.let { switchHandler.removeCallbacks(it) }
                pendingSwitchRunnable = null
            }
            
            if (hasOriginalProfile && originalProfile >= 0) {
                DolbyConstants.dlog(TAG, "Restoring original profile: $originalProfile")
                dolbyRepository.setCurrentProfile(originalProfile)
                
                val prefs = getSharedPreferences("dolby_prefs", Context.MODE_PRIVATE)
                val currentProfile = prefs.getString(DolbyConstants.PREF_PROFILE, "0")?.toIntOrNull() ?: 0
                if (currentProfile != originalProfile) {
                    DolbyConstants.dlog(TAG, "WARNING: Profile restoration mismatch! Expected: $originalProfile, Got: $currentProfile")
                } else {
                    DolbyConstants.dlog(TAG, "Profile restored successfully")
                }
            } else {
                DolbyConstants.dlog(TAG, "No valid original profile to restore (hasOriginal=$hasOriginalProfile, profile=$originalProfile)")
            }
            
            DolbyConstants.dlog(TAG, "Stopped monitoring foreground app")
        }

        hasOriginalProfile = false
        originalProfile = -1
        lastPackageName.set(null)
    }

    private fun isHeadphoneConnected(): Boolean {
        return try {
            val devices = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            devices.any { device ->
                device.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                device.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                device.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                device.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                device.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                device.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                device.type == AudioDeviceInfo.TYPE_BLE_SPEAKER
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error checking headphone connection", e)
            false
        }
    }

    private fun isInCall(): Boolean {
        return when (audioManager.mode) {
            AudioManager.MODE_IN_CALL,
            AudioManager.MODE_IN_COMMUNICATION,
            AudioManager.MODE_RINGTONE,
            AudioManager.MODE_CALL_SCREENING -> true
            else -> false
        }
    }

    private fun checkCurrentTopApp() {
        if (!isMonitoring) return
        val pkg = getForegroundPackage() ?: return
        handleForegroundPackage(pkg)
    }

    private fun handleForegroundPackage(packageName: String) {
        if (!isMonitoring) return
        try {
            // Track the foreground app even without headphones; scheduleEvaluation() applies the
            // headphone-only condition.
            val previousPackage = lastPackageName.getAndSet(packageName)
            if (packageName == previousPackage) {
                return
            }
            
            DolbyConstants.dlog(TAG, "Foreground app changed: $previousPackage -> $packageName")
            
            scheduleEvaluation()

        } catch (e: Exception) {
            Log.e(TAG, "Error checking foreground app", e)
        }
    }

    private fun updatePlayback(configs: List<AudioPlaybackConfiguration>) {
        val now = SystemClock.elapsedRealtime()
        val activeUids = HashSet<Int>()
        for (config in configs) {
            if (!config.isActive) continue
            val usage = config.audioAttributes.usage
            if (usage != AudioAttributes.USAGE_MEDIA &&
                usage != AudioAttributes.USAGE_GAME &&
                usage != AudioAttributes.USAGE_UNKNOWN) continue
            val uid = config.clientUid
            if (uid < 0) {
                Log.w(TAG, "Playback client uid unavailable, MODIFY_AUDIO_ROUTING missing?")
                continue
            }
            activeUids.add(uid)
        }
        playbackStartTimes.keys.retainAll(activeUids)
        for (uid in activeUids) {
            if (!playbackStartTimes.containsKey(uid)) playbackStartTimes[uid] = now
        }
    }

    /**
     * The package whose profile should apply: an app with an assigned profile that is playing audio
     * (the foreground one, else the one that started playing last), otherwise the foreground app
     * if it has an assigned profile, otherwise none.
     */
    private fun resolveTargetPackage(): String? {
        val foreground = lastPackageName.get()
        var playing: String? = null
        var playingSince = Long.MIN_VALUE
        for ((uid, startTime) in playbackStartTimes) {
            val packages = packageManager.getPackagesForUid(uid) ?: continue
            for (candidate in packages) {
                if (appProfileManager.getAppProfile(candidate) < 0) continue
                if (candidate == foreground) return candidate
                // Equal start times (players found at startup) fall back to package name order.
                if (startTime > playingSince ||
                    (startTime == playingSince && candidate < playing!!)) {
                    playing = candidate
                    playingSince = startTime
                }
            }
        }
        if (playing != null) return playing
        if (foreground != null && appProfileManager.getAppProfile(foreground) >= 0) return foreground
        return null
    }

    private fun scheduleEvaluation() {
        val prefs = getSharedPreferences("dolby_prefs", Context.MODE_PRIVATE)
        val headphoneOnlyMode = prefs.getBoolean("app_profile_headphone_only", false)

        if (headphoneOnlyMode && !isHeadphoneConnected()) {
            DolbyConstants.dlog(TAG, "Headphone-only mode enabled but no headphones connected, skipping profile switch")
            return
        }

        synchronized(this) {
            pendingSwitchRunnable?.let { switchHandler.removeCallbacks(it) }

            pendingSwitchRunnable = Runnable {
                synchronized(this) {
                    try {
                        if (headphoneOnlyMode && !isHeadphoneConnected()) {
                            DolbyConstants.dlog(TAG, "Headphones disconnected, aborting profile switch")
                            return@Runnable
                        }

                        if (isInCall()) {
                            DolbyConstants.dlog(TAG, "Call in progress, leaving the profile unchanged")
                            return@Runnable
                        }

                        val packageName = resolveTargetPackage()
                        val assignedProfile = if (packageName != null) appProfileManager.getAppProfile(packageName) else -1
                        val currentProfile = prefs.getString(DolbyConstants.PREF_PROFILE, "0")?.toIntOrNull() ?: 0

                        if (packageName != null && assignedProfile >= 0) {
                            if (packageName == appliedPackage && currentProfile == assignedProfile) {
                                DolbyConstants.dlog(TAG, "Profile $assignedProfile for $packageName already active")
                                return@Runnable
                            }

                            val showToasts = prefs.getBoolean("app_profile_show_toasts", true)
                            val packageChanged = packageName != appliedPackage
                            DolbyConstants.dlog(TAG, "Switching to profile $assignedProfile for $packageName")
                            lastProfileChangeTime = System.currentTimeMillis()
                            appliedPackage = packageName
                            appliedProfile = assignedProfile
                            dolbyRepository.setCurrentProfile(assignedProfile)
                            DolbyConstants.dlog(TAG, "App profile active - original profile remains: $originalProfile")

                            if (showToasts && packageChanged) {
                                val profileName = getProfileName(assignedProfile)
                                val appName = getAppName(packageName)
                                ToastHelper.showToast(
                                    this@AppProfileMonitorService,
                                    getString(R.string.app_profile_switch_toast, profileName, appName)
                                )
                            }
                        } else {
                            if (appliedPackage == null) {
                                DolbyConstants.dlog(TAG, "No app profile in use, nothing to restore")
                                return@Runnable
                            }
                            val applied = appliedProfile
                            appliedPackage = null
                            appliedProfile = -1
                            if (currentProfile != applied) {
                                // The profile was changed after the app profile was applied.
                                DolbyConstants.dlog(TAG, "Profile $currentProfile replaced app profile $applied, not restoring")
                            } else if (hasOriginalProfile && originalProfile >= 0) {
                                if (currentProfile != originalProfile) {
                                    DolbyConstants.dlog(TAG, "Restoring original profile $originalProfile (current: $currentProfile)")
                                    lastProfileChangeTime = System.currentTimeMillis()
                                    dolbyRepository.setCurrentProfile(originalProfile)
                                } else {
                                    DolbyConstants.dlog(TAG, "Already on original profile $originalProfile, no change needed")
                                }
                            } else {
                                DolbyConstants.dlog(TAG, "No original profile to restore (hasOriginal=$hasOriginalProfile, profile=$originalProfile)")
                            }
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Error switching profile", e)
                    } finally {
                        pendingSwitchRunnable = null
                    }
                }
            }

            switchHandler.postDelayed(pendingSwitchRunnable!!, SWITCH_DELAY)
        }
    }

    private fun getForegroundPackage(): String? {
        return try {
            ActivityTaskManager.getService().focusedRootTaskInfo?.topActivity?.packageName
        } catch (e: Exception) {
            Log.w(TAG, "Failed to query focused root task", e)
            null
        }
    }
    
    private fun getProfileName(profile: Int): String {
        val profiles = resources.getStringArray(R.array.dolby_profile_entries)
        val profileValues = resources.getStringArray(R.array.dolby_profile_values)
        
        return try {
            val index = profileValues.indexOfFirst { it.toInt() == profile }
            if (index >= 0) profiles[index] else getString(R.string.dolby_unknown)
        } catch (e: Exception) {
            getString(R.string.dolby_unknown)
        }
    }
    
    private fun getAppName(packageName: String): String {
        return try {
            val appInfo = packageManager.getApplicationInfo(packageName, 0)
            packageManager.getApplicationLabel(appInfo).toString()
        } catch (e: Exception) {
            packageName
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        super.onDestroy()
        DolbyConstants.dlog(TAG, "Service destroyed")
        stopMonitoring()
        dolbyRepository.close()
        hasOriginalProfile = false
    }

    companion object {
        private const val TAG = "AppProfileMonitor"
        private const val SWITCH_DELAY = 300L

        private const val PREF_ORIGINAL_PROFILE = "app_profile_original_profile"

        const val ACTION_START_MONITORING = "org.lunaris.dolby.START_MONITORING"
        const val ACTION_STOP_MONITORING = "org.lunaris.dolby.STOP_MONITORING"

        fun startMonitoring(context: Context) {
            val intent = Intent(context, AppProfileMonitorService::class.java).apply {
                action = ACTION_START_MONITORING
            }
            context.startService(intent)
        }

        fun stopMonitoring(context: Context) {
            val intent = Intent(context, AppProfileMonitorService::class.java).apply {
                action = ACTION_STOP_MONITORING
            }
            context.startService(intent)
        }
    }
}
