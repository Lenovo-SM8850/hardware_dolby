/*
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lunaris.dolby.provider

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.UserHandle
import android.util.Log
import kotlinx.coroutines.runBlocking
import org.lunaris.dolby.data.SettingsBackupManager
import java.io.File

/** Hands all settings of the app to the system's app data backup as one file, and takes them back. */
class DataBackupProvider : ContentProvider() {

    override fun onCreate(): Boolean {
        // Providers start before the services and receivers of the process.
        context?.let { SettingsBackupManager.recoverInterruptedRestore(it) }
        return true
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        if (UserHandle.getAppId(Binder.getCallingUid()) != Process.SYSTEM_UID) {
            throw SecurityException("Only the system can back up the settings")
        }
        return try {
            val context = requireNotNull(context)
            when (method) {
                METHOD_STATUS -> Bundle().apply {
                    putBoolean(KEY_AUTHENTICATE, false)
                    putBoolean(KEY_AVAILABLE, true)
                }
                METHOD_BACKUP -> backup(context)
                METHOD_RESTORE -> restore(context, extras)
                else -> error("Unknown method")
            }
        } catch (e: Exception) {
            Log.e(TAG, "$method failed", e)
            error(e.message ?: e.javaClass.simpleName)
        }
    }

    private fun error(message: String) = Bundle().apply { putString(KEY_ERROR, message) }

    private fun backup(context: Context): Bundle {
        val bytes = runBlocking { SettingsBackupManager(context).backup() }
        val file = File.createTempFile("backup", null, context.cacheDir)
        try {
            file.writeBytes(bytes)
            val descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            return Bundle().apply { putParcelable(KEY_FILE, descriptor) }
        } finally {
            file.delete()
        }
    }

    private fun restore(context: Context, extras: Bundle?): Bundle {
        val descriptor = extras?.getParcelable(KEY_FILE, ParcelFileDescriptor::class.java)
            ?: return error("No file")
        val skipped = ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { input ->
            runBlocking { SettingsBackupManager(context).restore(input) }
        }
        return Bundle().apply { putInt(KEY_FAILED, skipped) }
    }

    override fun query(
        uri: Uri,
        projection: Array<String>?,
        selection: String?,
        selectionArgs: Array<String>?,
        sortOrder: String?
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<String>?
    ): Int = 0

    companion object {
        private const val TAG = "DataBackupProvider"

        private const val METHOD_STATUS = "status"
        private const val METHOD_BACKUP = "backup"
        private const val METHOD_RESTORE = "restore"

        private const val KEY_AUTHENTICATE = "authenticate"
        private const val KEY_AVAILABLE = "available"
        private const val KEY_FILE = "file"
        private const val KEY_FAILED = "failed"
        private const val KEY_ERROR = "error"
    }
}
