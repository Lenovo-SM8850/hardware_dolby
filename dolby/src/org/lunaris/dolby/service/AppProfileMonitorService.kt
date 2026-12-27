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
import android.content.SharedPreferences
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
    private var lastProfileChangeTime: Long = 0
    private val playbackStartTimes = HashMap<Int, Long>()
    private var playbackCallbackRegistered = false
    private var appliedPackage: String? = null
    private var appliedProfile = -1
    // The target whose app profile was replaced by hand; not applied again until the target changes.
    private var overriddenPackage: String? = null

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<AudioDeviceInfo>) {
            onOutputDevicesChanged()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<AudioDeviceInfo>) {
            onOutputDevicesChanged()
        }

        // In headphone-only mode, connecting headphones applies an app profile and disconnecting
        // them restores the original one.
        private fun onOutputDevicesChanged() {
            if (!isMonitoring) return
            val prefs = getSharedPreferences("dolby_prefs", Context.MODE_PRIVATE)
            if (prefs.getBoolean(AppProfileManager.PREF_HEADPHONE_ONLY, false)) {
                scheduleEvaluation()
            }
        }
    }

    // Held here, as preferences keep their listeners only weakly.
    private val appProfilesListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        // An app added, removed or given another profile can change the target.
        if (isMonitoring) {
            scheduleEvaluation()
        }
    }

    private val headphoneOnlyListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        // Filtered by key: the evaluation writes other keys of this file itself.
        if (isMonitoring && key == AppProfileManager.PREF_HEADPHONE_ONLY) {
            scheduleEvaluation()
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
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Also before a stop, so an app profile left by a killed or failed run is restored.
        recoverAppliedProfile()
        when (intent?.action) {
            ACTION_STOP_MONITORING -> {
                stopMonitoring()
                stopSelf(startId)
            }
            else -> {
                // Also for a start: it can arrive after a restore turned monitoring off.
                if (AppProfileManager.isMonitoringEnabled(this)) {
                    startMonitoring()
                } else {
                    stopSelf()
                }
            }
        }
        return START_STICKY
    }

    /** Reloads the app profile this monitor applied and the profile it replaced, if saved. */
    private fun recoverAppliedProfile() {
        if (appliedProfile >= 0) return

        val prefs = getSharedPreferences("dolby_prefs", Context.MODE_PRIVATE)
        val original = prefs.getInt(PREF_ORIGINAL_PROFILE, -1)
        val applied = prefs.getInt(PREF_APPLIED_PROFILE, -1)
        if (original >= 0 && applied >= 0) {
            originalProfile = original
            // A switch cut short before it took leaves the app profile it replaced active.
            val replaced = prefs.getInt(PREF_REPLACED_PROFILE, -1)
            appliedProfile = if (replaced >= 0 && readCurrentProfile() == replaced) replaced else applied
            DolbyConstants.dlog(TAG, "Recovered app profile $appliedProfile over original profile $original")
        } else if (original >= 0 || applied >= 0) {
            // Without the applied profile, a profile changed by hand cannot be told apart.
            Log.w(TAG, "Dropping incomplete app profile state (original=$original, applied=$applied)")
            clearAppliedProfile()
        }
    }

    private fun clearAppliedProfile() {
        appliedPackage = null
        appliedProfile = -1
        originalProfile = -1
        getSharedPreferences("dolby_prefs", Context.MODE_PRIVATE).edit()
            .remove(PREF_ORIGINAL_PROFILE)
            .remove(PREF_APPLIED_PROFILE)
            .remove(PREF_REPLACED_PROFILE)
            .apply()
    }

    /**
     * Restores the original profile while the app profile this monitor applied is still active.
     * The saved state is cleared unless restoring fails, so the next start retries it.
     */
    private fun restoreOriginalProfile() {
        val currentProfile = readCurrentProfile()
        if (currentProfile != appliedProfile) {
            DolbyConstants.dlog(TAG, "Profile $currentProfile replaced app profile $appliedProfile, not restoring")
        } else if (currentProfile != originalProfile) {
            DolbyConstants.dlog(TAG, "Restoring original profile $originalProfile (current: $currentProfile)")
            lastProfileChangeTime = System.currentTimeMillis()
            dolbyRepository.setCurrentProfile(originalProfile)
            val restored = readCurrentProfile()
            if (restored != originalProfile) {
                Log.w(TAG, "Restoring original profile $originalProfile failed (current: $restored)")
                return
            }
        } else {
            DolbyConstants.dlog(TAG, "Already on original profile $originalProfile, no change needed")
        }
        clearAppliedProfile()
    }

    /** The saved profile, else the effect's own one while no profile was ever selected. */
    private fun readCurrentProfile(): Int {
        val prefs = getSharedPreferences("dolby_prefs", Context.MODE_PRIVATE)
        return prefs.getString(DolbyConstants.PREF_PROFILE, null)?.toIntOrNull()
            ?: dolbyRepository.getCurrentProfile()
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
                // A recovered app profile is evaluated even with nothing playing, to restore it.
                if (playbackStartTimes.isNotEmpty() || appliedProfile >= 0) {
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
            getSharedPreferences("app_profiles", Context.MODE_PRIVATE)
                .registerOnSharedPreferenceChangeListener(appProfilesListener)
            getSharedPreferences("dolby_prefs", Context.MODE_PRIVATE)
                .registerOnSharedPreferenceChangeListener(headphoneOnlyListener)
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
        getSharedPreferences("app_profiles", Context.MODE_PRIVATE)
            .unregisterOnSharedPreferenceChangeListener(appProfilesListener)
        getSharedPreferences("dolby_prefs", Context.MODE_PRIVATE)
            .unregisterOnSharedPreferenceChangeListener(headphoneOnlyListener)
        playbackCallbackRegistered = false
    }

    private fun stopMonitoring() {
        stopCallbacks()

        if (appliedProfile >= 0) {
            restoreOriginalProfile()
        }
        // A failed restore stays saved; the next start reloads it.
        forgetState()
    }

    private fun forgetState() {
        appliedPackage = null
        appliedProfile = -1
        originalProfile = -1
        overriddenPackage = null
        lastPackageName.set(null)
    }

    private fun stopCallbacks() {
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

            synchronized(this) {
                pendingSwitchRunnable?.let { switchHandler.removeCallbacks(it) }
                pendingSwitchRunnable = null
            }
            
            DolbyConstants.dlog(TAG, "Stopped monitoring foreground app")
        }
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
        val headphoneOnlyMode = prefs.getBoolean(AppProfileManager.PREF_HEADPHONE_ONLY, false)

        // Without headphones, only an applied app profile is left to restore.
        if (headphoneOnlyMode && !isHeadphoneConnected() && appliedProfile < 0) {
            DolbyConstants.dlog(TAG, "Headphone-only mode enabled but no headphones connected, skipping profile switch")
            return
        }

        synchronized(this) {
            pendingSwitchRunnable?.let { switchHandler.removeCallbacks(it) }

            pendingSwitchRunnable = Runnable {
                synchronized(this) {
                    try {
                        if (isInCall()) {
                            DolbyConstants.dlog(TAG, "Call in progress, leaving the profile unchanged")
                            return@Runnable
                        }

                        // Read again: the mode can be turned on while a switch is pending.
                        if (prefs.getBoolean(AppProfileManager.PREF_HEADPHONE_ONLY, false) && !isHeadphoneConnected()) {
                            if (appliedProfile < 0) {
                                DolbyConstants.dlog(TAG, "Headphones disconnected, aborting profile switch")
                            } else {
                                DolbyConstants.dlog(TAG, "Headphones disconnected, restoring the original profile")
                                restoreOriginalProfile()
                            }
                            return@Runnable
                        }

                        val packageName = resolveTargetPackage()
                        val assignedProfile = if (packageName != null) appProfileManager.getAppProfile(packageName) else -1
                        val currentProfile = readCurrentProfile()
                        if (packageName != overriddenPackage) {
                            overriddenPackage = null
                        }

                        if (packageName != null && assignedProfile >= 0) {
                            if (packageName == overriddenPackage) {
                                DolbyConstants.dlog(TAG, "Profile for $packageName was changed by hand, not switching")
                                return@Runnable
                            }
                            if (packageName == appliedPackage && currentProfile != appliedProfile) {
                                // Changed by hand while the same app stays the target: that choice stays.
                                DolbyConstants.dlog(TAG, "Profile $currentProfile replaced app profile $appliedProfile for $packageName, not switching")
                                clearAppliedProfile()
                                overriddenPackage = packageName
                                return@Runnable
                            }
                            if (packageName == appliedPackage && currentProfile == assignedProfile) {
                                DolbyConstants.dlog(TAG, "Profile $assignedProfile for $packageName already active")
                                return@Runnable
                            }

                            val showToasts = prefs.getBoolean(AppProfileManager.PREF_SHOW_TOASTS, true)
                            val packageChanged = packageName != appliedPackage
                            DolbyConstants.dlog(TAG, "Switching to profile $assignedProfile for $packageName")
                            lastProfileChangeTime = System.currentTimeMillis()
                            val previousPackage = appliedPackage
                            val previousApplied = appliedProfile
                            val previousOriginal = originalProfile
                            // A profile changed by hand since the last app profile is the new original.
                            if (appliedProfile < 0 || currentProfile != appliedProfile) {
                                originalProfile = currentProfile
                            }
                            appliedPackage = packageName
                            appliedProfile = assignedProfile
                            // Saved before switching, so a killed monitor can restore it on restart.
                            prefs.edit()
                                .putInt(PREF_ORIGINAL_PROFILE, originalProfile)
                                .putInt(PREF_APPLIED_PROFILE, assignedProfile)
                                .putInt(PREF_REPLACED_PROFILE, previousApplied)
                                .commit()
                            dolbyRepository.setCurrentProfile(assignedProfile)
                            val switched = readCurrentProfile()
                            if (switched != assignedProfile) {
                                // Put the state from before back, so a later restore keeps the original.
                                Log.w(TAG, "Switching to profile $assignedProfile for $packageName failed (current: $switched)")
                                appliedPackage = previousPackage
                                appliedProfile = previousApplied
                                originalProfile = previousOriginal
                                val editor = prefs.edit()
                                if (previousApplied >= 0) {
                                    editor.putInt(PREF_ORIGINAL_PROFILE, previousOriginal)
                                        .putInt(PREF_APPLIED_PROFILE, previousApplied)
                                } else {
                                    editor.remove(PREF_ORIGINAL_PROFILE).remove(PREF_APPLIED_PROFILE)
                                }
                                editor.remove(PREF_REPLACED_PROFILE).commit()
                                return@Runnable
                            }
                            prefs.edit().remove(PREF_REPLACED_PROFILE).apply()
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
                            if (appliedProfile < 0) {
                                DolbyConstants.dlog(TAG, "No app profile in use, nothing to restore")
                                return@Runnable
                            }
                            restoreOriginalProfile()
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
        instance = null
        DolbyConstants.dlog(TAG, "Service destroyed")
        stopMonitoring()
        dolbyRepository.close()
    }

    companion object {
        private const val TAG = "AppProfileMonitor"
        private const val SWITCH_DELAY = 300L

        private const val PREF_ORIGINAL_PROFILE = "app_profile_original_profile"
        private const val PREF_APPLIED_PROFILE = "app_profile_applied_profile"
        // The app profile a switch replaces, until the switch took.
        private const val PREF_REPLACED_PROFILE = "app_profile_replaced_profile"

        const val ACTION_START_MONITORING = "org.lunaris.dolby.START_MONITORING"
        const val ACTION_STOP_MONITORING = "org.lunaris.dolby.STOP_MONITORING"

        // The running service; set and read on the main thread.
        private var instance: AppProfileMonitorService? = null

        /** The user's profile while an app profile replaces it, else null. */
        internal fun getReplacedProfile(context: Context): Int? {
            val prefs = context.getSharedPreferences("dolby_prefs", Context.MODE_PRIVATE)
            val original = prefs.getInt(PREF_ORIGINAL_PROFILE, -1)
            val applied = prefs.getInt(PREF_APPLIED_PROFILE, -1)
            if (original < 0 || applied < 0) return null
            // A profile changed by hand since then is the user's own.
            val current = prefs.getString(DolbyConstants.PREF_PROFILE, null)?.toIntOrNull()
            return original.takeIf { current == applied || current == prefs.getInt(PREF_REPLACED_PROFILE, -1) }
        }

        /**
         * Stops switching without restoring the original profile, as all saved settings are about
         * to be replaced. Main thread only; [resumeAfterRestore] has to follow.
         */
        internal fun suspendForRestore() {
            instance?.run {
                stopCallbacks()
                forgetState()
            }
        }

        internal fun resumeAfterRestore(context: Context) {
            if (AppProfileManager.isMonitoringEnabled(context)) {
                startMonitoring(context)
            } else if (instance != null) {
                stopMonitoring(context)
            }
        }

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
