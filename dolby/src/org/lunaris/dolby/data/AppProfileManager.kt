/*
 * Copyright (C) 2024-2025 Lunaris AOSP
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lunaris.dolby.data

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import org.lunaris.dolby.DolbyConstants
import org.lunaris.dolby.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class AppInfo(
    val packageName: String,
    val appName: String,
    val icon: Drawable?,
    val assignedProfile: Int = -1
)

class AppProfileManager(private val context: Context) {
    
    private val prefs = context.getSharedPreferences("app_profiles", Context.MODE_PRIVATE)
    private val packageManager = context.packageManager

    init {
        seedDefaultProfiles(context, prefs)
    }

    suspend fun getInstalledApps(): List<AppInfo> = withContext(Dispatchers.IO) {
        try {
            val mainIntent = Intent(Intent.ACTION_MAIN, null).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
            }
            
            val resolveInfos = packageManager.queryIntentActivities(mainIntent, 0)
            val assignedProfiles = getAppsWithProfiles()
            
            resolveInfos
                .distinctBy { it.activityInfo.packageName }
                .map { resolveInfo ->
                    val packageName = resolveInfo.activityInfo.packageName
                    AppInfo(
                        packageName = packageName,
                        appName = resolveInfo.loadLabel(packageManager).toString(),
                        icon = resolveInfo.loadIcon(packageManager),
                        assignedProfile = assignedProfiles[packageName] ?: -1
                    )
                }
                .sortedBy { it.appName }
        } catch (e: Exception) {
            emptyList()
        }
    }
    
    fun getAppProfile(packageName: String): Int {
        return prefs.getInt(packageName, -1)
    }
    
    fun setAppProfile(packageName: String, profile: Int) {
        prefs.edit().putInt(packageName, profile).apply()
    }
    
    fun removeAppProfile(packageName: String) {
        prefs.edit().remove(packageName).apply()
    }
    
    fun getAppsWithProfiles(): Map<String, Int> {
        return prefs.all.mapNotNull { (key, value) ->
            if (value is Int) key to value else null
        }.toMap()
    }
    
    fun clearAllAppProfiles() {
        prefs.edit().clear().apply()
    }

    companion object {
        private const val TAG = "AppProfileManager"
        private const val PREF_FILE_MAIN = "dolby_prefs"
        internal const val PREF_DEFAULTS_LOADED = "defaults_loaded"
        const val PREF_MONITORING_ENABLED = "app_profile_monitoring_enabled"
        const val PREF_HEADPHONE_ONLY = "app_profile_headphone_only"
        const val PREF_SHOW_TOASTS = "app_profile_show_toasts"

        private val seedLock = Any()

        /** Parses the package:profileId items of config_defaultAppProfiles, skipping malformed ones. */
        private fun readDefaultProfiles(context: Context): Map<String, Int> {
            val result = LinkedHashMap<String, Int>()
            for (item in context.resources.getStringArray(R.array.config_defaultAppProfiles)) {
                val separator = item.lastIndexOf(':')
                val packageName = if (separator > 0) item.substring(0, separator).trim() else ""
                val profile = if (separator > 0) item.substring(separator + 1).trim().toIntOrNull() else null
                if (packageName.isEmpty() || packageName.any { it.isWhitespace() } ||
                    profile == null || profile < 0) {
                    DolbyConstants.dlog(TAG, "Skipping malformed default app profile: \"$item\"")
                    continue
                }
                result[packageName] = profile
            }
            return result
        }

        private fun hasDefaultProfiles(context: Context): Boolean {
            return context.resources.getStringArray(R.array.config_defaultAppProfiles).isNotEmpty()
        }

        /**
         * Writes the default app profiles once. The marker lives in the main preferences, which
         * clearAllAppProfiles() leaves alone, so later removals and "clear all" stay.
         */
        private fun seedDefaultProfiles(context: Context, profiles: SharedPreferences) {
            synchronized(seedLock) {
                val main = context.getSharedPreferences(PREF_FILE_MAIN, Context.MODE_PRIVATE)
                if (main.getBoolean(PREF_DEFAULTS_LOADED, false)) return

                val defaults = readDefaultProfiles(context)
                // Without defaults, leave the marker unset so a later update can add them.
                if (defaults.isEmpty()) return

                val editor = profiles.edit()
                for ((packageName, profile) in defaults) {
                    if (!profiles.contains(packageName)) editor.putInt(packageName, profile)
                }
                // Without the profiles on disk, leave the marker unset so the next start retries.
                if (!editor.commit()) return
                main.edit().putBoolean(PREF_DEFAULTS_LOADED, true).commit()
            }
        }

        /**
         * Whether app profile switching is on. Without a saved choice it is on when default app
         * profiles exist, unless device state memory, which excludes it, is on.
         */
        fun isMonitoringEnabled(context: Context): Boolean {
            val main = context.getSharedPreferences(PREF_FILE_MAIN, Context.MODE_PRIVATE)
            val default = hasDefaultProfiles(context) &&
                !main.getBoolean(DolbyConstants.PREF_DEVICE_STATE_MEMORY, false)
            return main.getBoolean(PREF_MONITORING_ENABLED, default)
        }
    }
}
