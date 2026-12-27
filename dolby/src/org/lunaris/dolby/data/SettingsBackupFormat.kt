/*
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lunaris.dolby.data

import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import org.lunaris.dolby.DolbyConstants
import org.lunaris.dolby.domain.models.BandMode

/** Preference file name to its keys and values. */
internal typealias PreferenceFiles = Map<String, Map<String, Any>>

/** Checks the type of a value, then returns what to restore, or null to leave it out. */
private typealias Rule = (Any) -> Any?

/** What this device offers; a value outside of it is clamped or left out on restore. */
internal class SettingsLimits(
    val profiles: Set<Int>,
    val ieqPresets: Set<Int>,
    val bassCurves: Set<Int>,
    val stereoWidening: IntRange,
    val dialogueAmount: IntRange
)

internal class InvalidBackupException(
    message: String,
    val newerVersion: Boolean = false,
    cause: Throwable? = null
) : Exception(message, cause)

/** [files] of a checked backup; [skipped] counts entries this device does not support. */
internal class BackupContents(val files: PreferenceFiles, val skipped: Int)

/**
 * The backup file: one JSON object with a section per group of preference files, holding their keys
 * and values as they are saved. A key that was never set is absent, so it returns to its default.
 */
internal object SettingsBackupFormat {

    const val FILE_MAIN = "dolby_prefs"
    const val FILE_APP_PROFILES = "app_profiles"
    const val FILE_AUTOEQ = "autoeq_prefs"
    const val PREFIX_PROFILE = "profile_"
    const val PREFIX_DEVICE = "device_state_"

    /** The last AutoEQ profile applied, marked as such in the list. */
    private const val PREF_AUTOEQ_ID = "last_applied_id"

    private const val TAG = "SettingsBackupFormat"
    private const val FORMAT = "org.lunaris.dolby.settings"
    private const val VERSION = 1

    private const val KEY_FORMAT = "format"
    private const val KEY_VERSION = "version"
    private const val SECTION_MAIN = "settings"
    private const val SECTION_PROFILES = "profiles"
    private const val SECTION_PRESETS = "presets"
    private const val SECTION_APP_PROFILES = "app_profiles"
    private const val SECTION_DEVICES = "devices"
    private const val SECTION_AUTOEQ = "autoeq"

    private const val MAX_TEXT_LENGTH = 1024
    private const val MAX_GAIN = 150
    private const val BAND_COUNT = 20

    /** Each device has a file of its own. */
    private const val MAX_DEVICES = 200
    private val LEVEL_RANGE = 0..100

    private val DEVICE_KEY = Regex("[A-Za-z0-9_.-]{1,128}")
    private val PACKAGE_NAME = Regex("[A-Za-z0-9_.]{1,255}")

    private fun invalid(message: String): Nothing = throw InvalidBackupException(message)

    private fun int(value: Any): Int = value as? Int ?: invalid("not an integer")

    private fun string(value: Any): String {
        val text = value as? String ?: invalid("not a string")
        if (text.length > MAX_TEXT_LENGTH) invalid("string too long")
        return text
    }

    private val boolean: Rule = { it as? Boolean ?: invalid("not a boolean") }

    private fun clamped(range: IntRange): Rule = { int(it).coerceIn(range) }

    private fun oneOf(values: Set<Int>): Rule = { value -> int(value).takeIf { it in values } }

    private fun oneOfText(values: Set<Int>): Rule = { value ->
        val number = string(value).toIntOrNull() ?: invalid("not a number")
        number.takeIf { it in values }?.toString()
    }

    private fun gains(text: String, counts: Set<Int>): String {
        val gains = text.split(",").map { it.toIntOrNull() ?: invalid("malformed gains") }
        if (gains.size !in counts) invalid("wrong number of gains")
        return gains.joinToString(",") { it.coerceIn(-MAX_GAIN, MAX_GAIN).toString() }
    }

    private val profileGains: Rule = { gains(string(it), setOf(BAND_COUNT)) }

    private val bandModes = BandMode.values().map { it.value }

    /** All 20 gains and the band mode they were saved in; old versions saved only the gains. */
    private val preset: Rule = { value ->
        val parts = string(value).split("|")
        if (parts.size > 2 || (parts.size == 2 && parts[1] !in bandModes)) invalid("malformed preset")
        val counts = if (parts.size == 2) setOf(BAND_COUNT) else setOf(10, BAND_COUNT)
        (listOf(gains(parts[0], counts)) + parts.drop(1)).joinToString("|")
    }

    private fun mainRules(limits: SettingsLimits): Map<String, Rule> = mapOf(
        DolbyConstants.PREF_ENABLE to boolean,
        DolbyConstants.PREF_PROFILE to oneOfText(limits.profiles),
        DolbyConstants.PREF_BAND_MODE to { value -> string(value).takeIf { it in bandModes } },
        DolbyConstants.PREF_DEVICE_STATE_MEMORY to boolean,
        AppProfileManager.PREF_MONITORING_ENABLED to boolean,
        AppProfileManager.PREF_HEADPHONE_ONLY to boolean,
        AppProfileManager.PREF_SHOW_TOASTS to boolean,
        // Goes with the app profiles: without it the default ones would be added again.
        AppProfileManager.PREF_DEFAULTS_LOADED to boolean
    )

    private fun profileRules(limits: SettingsLimits): Map<String, Rule> = mapOf(
        DolbyConstants.PREF_PRESET to profileGains,
        DolbyConstants.PREF_IEQ to oneOfText(limits.ieqPresets),
        DolbyConstants.PREF_HP_VIRTUALIZER to boolean,
        DolbyConstants.PREF_SPK_VIRTUALIZER to boolean,
        DolbyConstants.PREF_STEREO_WIDENING to clamped(limits.stereoWidening),
        DolbyConstants.PREF_DIALOGUE to boolean,
        DolbyConstants.PREF_DIALOGUE_AMOUNT to clamped(limits.dialogueAmount),
        DolbyConstants.PREF_BASS to boolean,
        DolbyConstants.PREF_BASS_LEVEL to clamped(LEVEL_RANGE),
        DolbyConstants.PREF_BASS_CURVE to oneOf(limits.bassCurves),
        DolbyConstants.PREF_MID to boolean,
        DolbyConstants.PREF_MID_LEVEL to clamped(LEVEL_RANGE),
        DolbyConstants.PREF_TREBLE to boolean,
        DolbyConstants.PREF_TREBLE_LEVEL to clamped(LEVEL_RANGE),
        DolbyConstants.PREF_VOLUME to boolean
    )

    private fun deviceRules(limits: SettingsLimits): Map<String, Rule> = mapOf(
        DeviceStateManager.KEY_VERSION to { value -> int(value) },
        DeviceStateManager.KEY_DOLBY_ENABLED to boolean,
        DeviceStateManager.KEY_PROFILE to oneOf(limits.profiles),
        DeviceStateManager.KEY_IEQ to oneOf(limits.ieqPresets),
        DeviceStateManager.KEY_HP_VIRT to boolean,
        DeviceStateManager.KEY_SPK_VIRT to boolean,
        DeviceStateManager.KEY_DIALOGUE to boolean,
        DeviceStateManager.KEY_DIALOGUE_AMT to clamped(limits.dialogueAmount),
        DeviceStateManager.KEY_BASS_ENABLED to boolean,
        DeviceStateManager.KEY_BASS_LEVEL to clamped(LEVEL_RANGE),
        DeviceStateManager.KEY_BASS_CURVE to oneOf(limits.bassCurves),
        DeviceStateManager.KEY_TREBLE_ENABLED to boolean,
        DeviceStateManager.KEY_TREBLE_LEVEL to clamped(LEVEL_RANGE),
        DeviceStateManager.KEY_MID_ENABLED to boolean,
        DeviceStateManager.KEY_MID_LEVEL to clamped(LEVEL_RANGE),
        DeviceStateManager.KEY_VOLUME to boolean,
        DeviceStateManager.KEY_STEREO to clamped(limits.stereoWidening),
        DeviceStateManager.KEY_EQ_BAND_COUNT to { value ->
            if (int(value) != BAND_COUNT) invalid("wrong band count")
            value
        },
        DeviceStateManager.KEY_EQ_GAINS to profileGains
    )

    private val autoEqRules: Map<String, Rule> = mapOf(PREF_AUTOEQ_ID to { value -> string(value) })

    /** Writes the settings among [files]; other files and keys, such as one-time state, are left out. */
    fun write(files: PreferenceFiles, limits: SettingsLimits): String {
        val profiles = JSONObject()
        val devices = JSONObject()
        for ((file, values) in files) {
            if (file.startsWith(PREFIX_PROFILE)) {
                profiles.put(file.removePrefix(PREFIX_PROFILE), pick(values, profileRules(limits)))
            } else if (file.startsWith(PREFIX_DEVICE) &&
                values[DeviceStateManager.KEY_VERSION] == DeviceStateManager.SNAPSHOT_VERSION) {
                devices.put(file.removePrefix(PREFIX_DEVICE), pick(values, deviceRules(limits)))
            }
        }
        if (devices.length() > MAX_DEVICES) invalid("too many devices")
        val presets = files[DolbyConstants.PREF_FILE_PRESETS].orEmpty()
        val appProfiles = files[FILE_APP_PROFILES].orEmpty()
        return JSONObject()
            .put(KEY_FORMAT, FORMAT)
            .put(KEY_VERSION, VERSION)
            .put(SECTION_MAIN, pick(files[FILE_MAIN].orEmpty(), mainRules(limits)))
            .put(SECTION_PROFILES, profiles)
            .put(SECTION_PRESETS, pick(presets, presets.mapValues { preset }))
            .put(SECTION_APP_PROFILES, pick(appProfiles, appProfiles.mapValues { oneOf(limits.profiles) }))
            .put(SECTION_DEVICES, devices)
            .put(SECTION_AUTOEQ, pick(files[FILE_AUTOEQ].orEmpty(), autoEqRules))
            .toString(2)
    }

    private fun pick(values: Map<String, Any>, rules: Map<String, Rule>): JSONObject {
        val json = JSONObject()
        for ((key, rule) in rules) {
            val value = values[key] ?: continue
            // One value the app itself cannot read must not make the whole backup unreadable.
            try {
                rule(value)?.let { json.put(key, it) }
            } catch (e: InvalidBackupException) {
                DolbyConstants.dlog(TAG, "Leaving out $key: ${e.message}")
            }
        }
        return json
    }

    /** Checks all of [text] and returns the preference files it stands for. */
    fun read(text: String, limits: SettingsLimits): BackupContents {
        val root = try {
            val tokener = JSONTokener(text)
            val value = tokener.nextValue() as? JSONObject ?: invalid("not a JSON object")
            if (tokener.nextClean() != '\u0000') invalid("data after the end")
            value
        } catch (e: JSONException) {
            throw InvalidBackupException("not JSON", cause = e)
        } catch (e: StackOverflowError) {
            throw InvalidBackupException("nested too deeply", cause = e)
        }
        if (root.opt(KEY_FORMAT) != FORMAT) invalid("not a Dolby settings backup")
        val version = root.opt(KEY_VERSION) as? Int ?: invalid("no version")
        if (version < 1) invalid("bad version $version")
        if (version > VERSION) {
            throw InvalidBackupException("version $version is newer than $VERSION", newerVersion = true)
        }
        return Reader(limits).read(root)
    }

    private class Reader(private val limits: SettingsLimits) {
        private val files = LinkedHashMap<String, Map<String, Any>>()
        private var skipped = 0

        fun read(root: JSONObject): BackupContents {
            if (!root.has(SECTION_MAIN)) invalid("no settings")
            val main = known(section(root, SECTION_MAIN), mainRules(limits))
            // The app keeps one of them off, and turning on the device memory wins there.
            if (main[DolbyConstants.PREF_DEVICE_STATE_MEMORY] == true &&
                main[AppProfileManager.PREF_MONITORING_ENABLED] == true) {
                main[AppProfileManager.PREF_MONITORING_ENABLED] = false
                skipped++
            }
            files[FILE_MAIN] = main

            val profileRules = profileRules(limits)
            for ((name, json) in objects(section(root, SECTION_PROFILES))) {
                val profile = name.toIntOrNull() ?: invalid("bad profile")
                val values = known(json, profileRules)
                if (profile in limits.profiles) files["$PREFIX_PROFILE$profile"] = values else skipped++
            }

            files[DolbyConstants.PREF_FILE_PRESETS] = all(section(root, SECTION_PRESETS), preset) {
                it.isNotEmpty() && it.length <= MAX_TEXT_LENGTH
            }
            files[FILE_APP_PROFILES] =
                all(section(root, SECTION_APP_PROFILES), oneOf(limits.profiles), PACKAGE_NAME::matches)

            val deviceRules = deviceRules(limits)
            val devices = objects(section(root, SECTION_DEVICES))
            if (devices.size > MAX_DEVICES) invalid("too many devices")
            for ((device, json) in devices) {
                if (!DEVICE_KEY.matches(device)) invalid("bad device")
                val values = known(json, deviceRules)
                // Without its profile, the other values of a snapshot have nothing to apply to.
                if (values[DeviceStateManager.KEY_VERSION] == DeviceStateManager.SNAPSHOT_VERSION &&
                    values.containsKey(DeviceStateManager.KEY_PROFILE)) {
                    files["$PREFIX_DEVICE$device"] = values
                } else {
                    skipped++
                }
            }

            files[FILE_AUTOEQ] = known(section(root, SECTION_AUTOEQ), autoEqRules)
            return BackupContents(files, skipped)
        }

        private fun section(root: JSONObject, name: String): JSONObject {
            if (!root.has(name)) return JSONObject()
            return root.get(name) as? JSONObject ?: invalid("$name is not an object")
        }

        private fun objects(json: JSONObject): Map<String, JSONObject> =
            json.keys().asSequence().associateWith {
                json.get(it) as? JSONObject ?: invalid("not an object")
            }

        /** The keys of [json] that have a rule; others come from another version and are ignored. */
        private fun known(json: JSONObject, rules: Map<String, Rule>): MutableMap<String, Any> {
            val result = LinkedHashMap<String, Any>()
            for ((key, rule) in rules) {
                if (json.has(key)) add(result, key, json.get(key), rule)
            }
            return result
        }

        private fun all(json: JSONObject, rule: Rule, isValidName: (String) -> Boolean): Map<String, Any> {
            val result = LinkedHashMap<String, Any>()
            for (name in json.keys()) {
                if (!isValidName(name)) invalid("bad name")
                add(result, name, json.get(name), rule)
            }
            return result
        }

        private fun add(result: MutableMap<String, Any>, key: String, value: Any, rule: Rule) {
            val checked = rule(value)
            if (checked != null) result[key] = checked else skipped++
        }
    }
}
