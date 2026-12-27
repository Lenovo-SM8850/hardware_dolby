/*
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lunaris.dolby.data

import android.content.Context
import android.util.AtomicFile
import android.util.Log
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.lunaris.dolby.DolbyConstants
import org.lunaris.dolby.R
import org.lunaris.dolby.service.AppProfileMonitorService
import org.lunaris.dolby.service.DolbyEffectService
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream

/**
 * Backs up and restores everything the user set in the app. The saved preferences are what counts:
 * the effect only holds a copy of them, and vendor values the user never changed are not saved.
 *
 * The preferences are read and replaced on the main thread, where the services, the tile and the
 * receivers run, while [settingsDispatcher] is held, where the screens load and change them. So
 * nothing sees or writes a half restored state.
 */
class SettingsBackupManager(context: Context) {

    private val context = context.applicationContext ?: context

    /** The backup file with the current settings. */
    suspend fun backup(): ByteArray {
        val limits = readLimits()
        val files = withSettings {
            checkNoInterruptedRestore()
            val files = readFiles().toMutableMap()
            val main = files[SettingsBackupFormat.FILE_MAIN].orEmpty()
            // An app profile in use is not the user's choice of profile.
            AppProfileMonitorService.getReplacedProfile(context)?.let {
                files[SettingsBackupFormat.FILE_MAIN] = main + (DolbyConstants.PREF_PROFILE to it.toString())
            }
            // The snapshot of the device in use is otherwise saved only when the device changes.
            val device = DolbyEffectService.getActiveDeviceKey()
            if (device != null && main[DolbyConstants.PREF_DEVICE_STATE_MEMORY] == true) {
                val profile = readProfile(main) ?: DolbyRepository.DEFAULT_PROFILE
                files[SettingsBackupFormat.PREFIX_DEVICE + device] = DeviceStateManager(context).snapshotOf(
                    enabled = readEnabled(main),
                    profile = profile,
                    overrides = files[SettingsBackupFormat.PREFIX_PROFILE + profile].orEmpty()
                )
            }
            files
        }
        val bytes = withContext(Dispatchers.Default) {
            SettingsBackupFormat.write(files, limits).toByteArray()
        }
        // It could not be restored.
        if (bytes.size > MAX_FILE_SIZE) throw IOException("Settings too large")
        return bytes
    }

    /**
     * Replaces all settings with those of a backup and returns how many entries were left out.
     * If it throws, the settings are the ones from before.
     */
    suspend fun restore(input: InputStream): Int {
        val limits = readLimits()
        val bytes = withContext(Dispatchers.IO) { readBytes(input) }
        val contents = withContext(Dispatchers.Default) {
            SettingsBackupFormat.read(String(bytes, Charsets.UTF_8), limits)
        }
        withSettings { replaceSettings(withActiveSnapshot(contents.files)) }
        return contents.skipped
    }

    private suspend fun <T> withSettings(action: () -> T): T = withContext(settingsDispatcher) {
        // Blocks instead of suspending, which would let other work run on the dispatcher.
        runBlocking(Dispatchers.Main) { action() }
    }

    /**
     * With device state memory on, the snapshot of the device in use is what the app would load
     * next, so it becomes the active state. Otherwise the state saved in [files] is that.
     */
    private fun withActiveSnapshot(files: PreferenceFiles): PreferenceFiles {
        val main = files[SettingsBackupFormat.FILE_MAIN].orEmpty()
        if (main[DolbyConstants.PREF_DEVICE_STATE_MEMORY] != true) return files
        val device = DolbyEffectService.getActiveDeviceKey() ?: return files
        val snapshot = files[SettingsBackupFormat.PREFIX_DEVICE + device] ?: return files
        val manager = DeviceStateManager(context)
        val profile = snapshot[DeviceStateManager.KEY_PROFILE] as? Int ?: return files
        val enabled = snapshot[DeviceStateManager.KEY_DOLBY_ENABLED] as? Boolean ?: readEnabled(main)
        return files + mapOf(
            SettingsBackupFormat.FILE_MAIN to main + mapOf(
                DolbyConstants.PREF_ENABLE to enabled,
                DolbyConstants.PREF_PROFILE to profile.toString()
            ),
            SettingsBackupFormat.PREFIX_PROFILE + profile to manager.overridesOf(snapshot)
        )
    }

    private fun replaceSettings(files: PreferenceFiles) {
        checkNoInterruptedRestore()
        DolbyRepository(context).use { repository ->
            val previous = readFiles()
            writeJournal(previous)
            AppProfileMonitorService.suspendForRestore()
            try {
                // The main file goes last: its listeners load the rest and the effect.
                writeFiles(files - SettingsBackupFormat.FILE_MAIN, previous.keys)
                applyToEffect(files, repository)
                writeFile(SettingsBackupFormat.FILE_MAIN, files[SettingsBackupFormat.FILE_MAIN].orEmpty())
                // Left behind, it would undo this restore at the next start.
                if (!deleteJournal(context)) throw IOException("Could not delete the journal")
            } catch (e: Exception) {
                Log.e(TAG, "Restore failed, going back to the previous settings", e)
                rollBack(previous, files.keys, repository)
                throw e
            }
            // The settings are in place from here on, so a failure below is not one of the restore.
            try {
                // Adds the default app profiles if the backup is from before they were added.
                AppProfileManager(context)
                DolbyEffectService.onSettingsReplaced(context, repository.getSavedDolbyEnabled())
                AppProfileMonitorService.resumeAfterRestore(context)
            } catch (e: Exception) {
                Log.e(TAG, "Could not start the services after the restore", e)
            }
        }
        _restoreCount.value++
    }

    private fun rollBack(previous: PreferenceFiles, written: Set<String>, repository: DolbyRepository) {
        if (writeBack(context, previous, written)) deleteJournal(context)
        try {
            applyToEffect(previous, repository)
        } catch (e: Exception) {
            Log.e(TAG, "Could not apply the previous settings", e)
            // The service retries for a while.
            DolbyEffectService.start(context)
        }
        AppProfileMonitorService.resumeAfterRestore(context)
        _restoreCount.value++
    }

    private fun applyToEffect(files: PreferenceFiles, repository: DolbyRepository) {
        val main = files[SettingsBackupFormat.FILE_MAIN].orEmpty()
        if (!repository.applyReplacedState(readEnabled(main), readProfile(main))) {
            throw IOException("The effect did not take the settings")
        }
    }

    private fun readEnabled(main: Map<String, Any>): Boolean =
        main[DolbyConstants.PREF_ENABLE] as? Boolean
            ?: context.resources.getBoolean(R.bool.config_dolby_default_enabled)

    private fun readProfile(main: Map<String, Any>): Int? =
        (main[DolbyConstants.PREF_PROFILE] as? String)?.toIntOrNull()

    private fun readLimits(): SettingsLimits {
        val resources = context.resources
        fun values(array: Int) = resources.getStringArray(array).map { it.toInt() }.toSet()
        return SettingsLimits(
            profiles = values(R.array.dolby_profile_values),
            ieqPresets = values(R.array.dolby_ieq_values),
            bassCurves = values(R.array.dolby_bass_curve_values),
            stereoWidening = resources.getInteger(R.integer.stereo_widening_min)..
                resources.getInteger(R.integer.stereo_widening_max),
            dialogueAmount = resources.getInteger(R.integer.dialogue_enhancer_min)..
                resources.getInteger(R.integer.dialogue_enhancer_max)
        )
    }

    /** All preference files with settings, each with everything in it. */
    private fun readFiles(): PreferenceFiles {
        val names = LinkedHashSet<String>()
        names += FIXED_FILES
        context.resources.getStringArray(R.array.dolby_profile_values)
            .mapTo(names) { SettingsBackupFormat.PREFIX_PROFILE + it }
        DeviceStateManager(context).getAllDeviceKeys()
            .mapTo(names) { SettingsBackupFormat.PREFIX_DEVICE + it }
        return names.associateWith { name ->
            val values = LinkedHashMap<String, Any>()
            context.getSharedPreferences(name, Context.MODE_PRIVATE).all.forEach { (key, value) ->
                if (value != null) values[key] = value
            }
            values
        }
    }

    /** Writes [files] and empties those of [others] that are not among them. */
    private fun writeFiles(files: PreferenceFiles, others: Set<String>) {
        for ((name, values) in files) writeFile(name, values)
        for (name in others - files.keys - SettingsBackupFormat.FILE_MAIN) writeFile(name, emptyMap())
    }

    private fun writeFile(name: String, values: Map<String, Any>) = writeFile(context, name, values)

    private fun writeJournal(files: PreferenceFiles) {
        val json = JSONObject()
        for ((name, values) in files) json.put(name, JSONObject(values))
        val file = journal(context)
        val stream = file.startWrite()
        try {
            stream.write(json.toString().toByteArray())
        } catch (e: IOException) {
            file.failWrite(stream)
            throw e
        }
        file.finishWrite(stream)
        // finishWrite() only logs a failure.
        val written = try {
            String(file.readFully(), Charsets.UTF_8) == json.toString()
        } catch (e: IOException) {
            false
        }
        if (!written) {
            deleteJournal(context)
            throw IOException("Could not write the journal")
        }
    }

    /** The journal of a rollback that could not finish has the last good settings. */
    private fun checkNoInterruptedRestore() {
        if (!recoverInterruptedRestore(context)) throw IOException("Previous restore is not undone")
    }

    private fun readBytes(input: InputStream): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) return output.toByteArray()
            if (output.size() + count > MAX_FILE_SIZE) throw InvalidBackupException("file too large")
            output.write(buffer, 0, count)
        }
    }

    companion object {
        private const val TAG = "SettingsBackupManager"
        private const val JOURNAL = "restore_journal.json"

        // Settings are a few kilobytes; this leaves room for thousands of presets.
        private const val MAX_FILE_SIZE = 4 * 1024 * 1024

        private val FIXED_FILES = listOf(
            SettingsBackupFormat.FILE_MAIN,
            SettingsBackupFormat.FILE_APP_PROFILES,
            SettingsBackupFormat.FILE_AUTOEQ,
            DolbyConstants.PREF_FILE_PRESETS
        )

        /** Where the screens load and change the settings, one after another. */
        val settingsDispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1)

        private val _restoreCount = MutableStateFlow(0)

        /** Changes when all settings were replaced, for screens that keep a copy of them. */
        val restoreCount: StateFlow<Int> = _restoreCount.asStateFlow()

        private fun journal(context: Context) = AtomicFile(File(context.noBackupFilesDir, JOURNAL))

        private fun deleteJournal(context: Context): Boolean {
            val journal = journal(context)
            journal.delete()
            return !journal.baseFile.exists()
        }

        /** Removes and puts key by key, as listeners are not told the keys of a cleared file. */
        private fun writeFile(context: Context, name: String, values: Map<String, Any>) {
            val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)
            val editor = prefs.edit()
            for (key in prefs.all.keys - values.keys) editor.remove(key)
            for ((key, value) in values) {
                when (value) {
                    is Boolean -> editor.putBoolean(key, value)
                    is Int -> editor.putInt(key, value)
                    is String -> editor.putString(key, value)
                    else -> throw IOException("Unexpected type of $key in $name")
                }
            }
            if (!editor.commit()) throw IOException("Could not write $name")
        }

        /**
         * Writes [previous] and empties the other files in [written], the main one last. Goes on
         * after a failure, so as much as possible is back; the journal has to stay then.
         */
        private fun writeBack(context: Context, previous: PreferenceFiles, written: Set<String>): Boolean {
            var complete = true
            val names = (previous.keys + written - SettingsBackupFormat.FILE_MAIN) +
                SettingsBackupFormat.FILE_MAIN
            for (name in names) {
                try {
                    writeFile(context, name, previous[name].orEmpty())
                } catch (e: Exception) {
                    Log.e(TAG, "Could not write back $name", e)
                    complete = false
                }
            }
            return complete
        }

        /**
         * Puts the previous settings back if a restore did not end, and returns whether none is
         * left unfinished. Called before anything in the process reads the settings.
         */
        fun recoverInterruptedRestore(context: Context): Boolean {
            val journal = journal(context)
            if (!journal.baseFile.exists()) return true
            return try {
                Log.w(TAG, "Restore was interrupted, going back to the previous settings")
                val json = JSONObject(String(journal.readFully(), Charsets.UTF_8))
                val previous = json.keys().asSequence().associateWith { name ->
                    val values = json.getJSONObject(name)
                    values.keys().asSequence().associateWith { values.get(it) }
                }
                val written = DeviceStateManager(context).getAllDeviceKeys()
                    .map { SettingsBackupFormat.PREFIX_DEVICE + it }.toSet()
                val complete = writeBack(context, previous, written)
                complete && deleteJournal(context)
            } catch (e: Exception) {
                Log.e(TAG, "Could not go back to the previous settings", e)
                false
            }
        }
    }
}
