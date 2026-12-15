package com.hyperairplay.sync

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.Settings
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean

class LatencySyncProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor {
        val snap = LatencySyncState.get()
        val cursor = MatrixCursor(
            arrayOf(COL_LATENCY_MS, COL_OUTPUT_LATENCY_MS, COL_STREAM_MODE, COL_ACTIVE)
        )
        cursor.addRow(
            arrayOf(
                snap.timestampOffsetMs,
                snap.outputLatencyMs,
                snap.streamMode,
                if (snap.active) 1 else 0
            )
        )
        return cursor
    }

    override fun getType(uri: Uri): String = "vnd.android.cursor.item/vnd.hyperairplay.sync"
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    companion object {
        private const val TAG = "HyperAirPlay-SyncProv"
        const val AUTHORITY = "com.hyperairplay.sync"
        val CONTENT_URI: Uri = Uri.parse("content://$AUTHORITY/latency")
        const val ACTION_LATENCY_UPDATE = "com.hyperairplay.ACTION_LATENCY_UPDATE"
        const val ACTION_AUDIO_FLUSH = "com.hyperairplay.ACTION_AUDIO_FLUSH"
        const val GLOBAL_KEY_LATENCY_MS = "hyperairplay_latency_ms"
        const val GLOBAL_KEY_OUTPUT_LATENCY_MS = "hyperairplay_output_latency_ms"
        const val GLOBAL_KEY_ACTIVE = "hyperairplay_sync_active"
        const val COL_LATENCY_MS = "latency_ms"
        const val COL_OUTPUT_LATENCY_MS = "output_latency_ms"
        const val COL_STREAM_MODE = "stream_mode"
        const val COL_ACTIVE = "active"

        private val loggedSettingsWriteDenied = AtomicBoolean(false)

        fun notifyUpdated(context: Context) {
            val snap = LatencySyncState.get()
            runCatching {
                context.contentResolver.notifyChange(CONTENT_URI, null)
            }
            writeGlobalSyncSettings(
                context = context,
                active = snap.active,
                timestampOffsetMs = snap.timestampOffsetMs,
                outputLatencyMs = snap.outputLatencyMs,
                logDeniedOnce = true
            )
            runCatching {
                val intent = Intent(ACTION_LATENCY_UPDATE).apply {
                    putExtra(COL_LATENCY_MS, snap.timestampOffsetMs)
                    putExtra(COL_OUTPUT_LATENCY_MS, snap.outputLatencyMs)
                    putExtra(COL_STREAM_MODE, snap.streamMode)
                    putExtra(COL_ACTIVE, if (snap.active) 1 else 0)
                }
                context.sendBroadcast(intent)
            }
        }

        /**
         * Writes latency sync values into Settings.Global. Succeeds unconditionally when invoked
         * from privileged com.milink.service (which holds WRITE_SECURE_SETTINGS) or if granted
         * to com.hyperairplay via adb pm grant.
         */
        fun writeGlobalSyncSettings(
            context: Context,
            active: Boolean,
            timestampOffsetMs: Long,
            outputLatencyMs: Long,
            logDeniedOnce: Boolean = false
        ): Boolean {
            val tsVal = if (active) timestampOffsetMs.coerceAtLeast(0L) else 0L
            val outVal = if (active) outputLatencyMs.coerceAtLeast(0L) else 0L
            val activeInt = if (active) 1 else 0
            return runCatching {
                val cr = context.contentResolver
                if (active) {
                    Settings.Global.putLong(cr, GLOBAL_KEY_LATENCY_MS, tsVal)
                    Settings.Global.putLong(cr, GLOBAL_KEY_OUTPUT_LATENCY_MS, outVal)
                    Settings.Global.putInt(cr, GLOBAL_KEY_ACTIVE, 1)
                } else {
                    Settings.Global.putInt(cr, GLOBAL_KEY_ACTIVE, 0)
                    Settings.Global.putLong(cr, GLOBAL_KEY_LATENCY_MS, 0L)
                    Settings.Global.putLong(cr, GLOBAL_KEY_OUTPUT_LATENCY_MS, 0L)
                }
                true
            }.getOrElse { err ->
                if (logDeniedOnce && loggedSettingsWriteDenied.compareAndSet(false, true)) {
                    Log.w(TAG, "Settings.Global write skipped in ${context.packageName} (${err.javaClass.simpleName}); relying on com.milink.service bridge")
                }
                false
            }
        }

        fun clearGlobalSyncSettings(context: Context) {
            writeGlobalSyncSettings(
                context = context,
                active = false,
                timestampOffsetMs = 0L,
                outputLatencyMs = 0L,
                logDeniedOnce = false
            )
        }
    }
}
