package ru.dronegcs

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import java.io.BufferedWriter
import java.io.OutputStreamWriter
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.Executors

/**
 * Optional, bounded-rate application diagnostics written to the public Download/DroneGCS folder.
 * All MediaStore and file I/O runs on one background executor; callers never wait for disk I/O.
 */
object AppFileLogger {
    private const val TAG = "DroneGCSFileLog"
    private const val PREFS = "app_diagnostics"
    private const val PREF_ENABLED = "file_logging_enabled"
    private val RELATIVE_DIR = "${Environment.DIRECTORY_DOWNLOADS}/DroneGCS/"
    private const val MAX_FILE_BYTES = 4L * 1024L * 1024L
    private const val RETENTION_DAYS = 7L
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "dronegcs-file-log").apply { isDaemon = true }
    }
    private val lock = Any()
    @Volatile private var enabled = false
    @Volatile private var initialized = false
    private var appContext: Context? = null
    private var writer: BufferedWriter? = null
    private var currentUri: Uri? = null
    private var currentDate: LocalDate? = null
    private var currentPart = 0
    private var currentBytes = 0L

    fun isEnabled(context: Context): Boolean {
        synchronized(lock) {
            if (!initialized) {
                appContext = context.applicationContext
                enabled = preferences(context).getBoolean(PREF_ENABLED, false)
                initialized = true
                val app = appContext!!
                // A process killed while a MediaStore stream is open cannot clear IS_PENDING.
                // Recover those rows before opening today's active log.
                executor.execute { recoverPendingFiles(app) }
                if (enabled) executor.execute { openWriterIfNeeded() }
            }
            return enabled
        }
    }

    fun setEnabled(context: Context, value: Boolean) {
        val app = context.applicationContext
        synchronized(lock) {
            appContext = app
            initialized = true
            enabled = value
            preferences(app).edit().putBoolean(PREF_ENABLED, value).apply()
            if (value) {
                executor.execute {
                    openWriterIfNeeded()
                    writeLine("INFO", "file_logging_enabled", "directory=$RELATIVE_DIR")
                }
            } else {
                executor.execute {
                    writeLine("INFO", "file_logging_disabled", "")
                    closeCurrentFile()
                }
            }
        }
    }

    fun log(context: Context, event: String, details: String = "", level: String = "INFO") {
        if (!isEnabled(context)) return
        val safeEvent = sanitize(event)
        val safeDetails = sanitize(details)
        executor.execute {
            writeLine(level.uppercase(), safeEvent, safeDetails)
        }
    }

    private fun writeLine(level: String, event: String, details: String) {
        try {
            openWriterIfNeeded()
            if (writer == null) return
            val date = LocalDate.now()
            val line = "${java.time.Instant.now()} ${level} ${event}" +
                if (details.isBlank()) "" else " | ${details}"
            val bytes = (line + "\n").toByteArray(Charsets.UTF_8).size.toLong()
            if (currentDate != date || currentBytes + bytes > MAX_FILE_BYTES) {
                closeCurrentFile()
                if (currentDate != date) currentPart = 0 else currentPart++
                openWriterIfNeeded()
            }
            val active = writer ?: return
            active.write(line)
            active.newLine()
            active.flush()
            currentBytes += bytes
        } catch (error: Throwable) {
            Log.e(TAG, "Unable to write diagnostics event", error)
            closeCurrentFile()
        }
    }

    private fun recoverPendingFiles(context: Context) {
        val resolver = context.contentResolver
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
        )
        val pending = mutableListOf<Pair<Uri, String>>()
        try {
            resolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                projection,
                "${MediaStore.MediaColumns.RELATIVE_PATH}=? AND ${MediaStore.MediaColumns.IS_PENDING}=1",
                arrayOf(RELATIVE_DIR),
                null,
            )?.use { cursor ->
                val idColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val nameColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                while (cursor.moveToNext()) {
                    pending += Uri.withAppendedPath(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        cursor.getLong(idColumn).toString(),
                    ) to cursor.getString(nameColumn)
                }
            }

            pending.forEach { (uri, name) ->
                runCatching {
                    // Preserve the partial log and mark why it ended without a normal close.
                    resolver.openOutputStream(uri, "wa")?.use { stream ->
                        stream.write(
                            ("\n# RECOVERED after unclean shutdown at ${java.time.Instant.now()}\n")
                                .toByteArray(Charsets.UTF_8)
                        )
                    }
                    val updated = resolver.update(
                        uri,
                        ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
                        null,
                        null,
                    )
                    if (updated > 0) {
                        Log.w(TAG, "Recovered pending diagnostics file: $name")
                    } else {
                        Log.e(TAG, "Pending diagnostics file was not finalized: $name")
                    }
                }.onFailure { error ->
                    Log.e(TAG, "Unable to recover pending diagnostics file: $name", error)
                }
            }
        } catch (error: Throwable) {
            Log.e(TAG, "Unable to scan pending diagnostics files", error)
        }
    }

    private fun openWriterIfNeeded() {
        if (!enabled || writer != null) return
        val context = appContext ?: return
        val today = LocalDate.now()
        if (currentDate != today) currentPart = 0
        currentDate = today
        val resolver = context.contentResolver
        val name = buildString {
            append("dronegcs-")
            append(today.format(DateTimeFormatter.ISO_LOCAL_DATE))
            if (currentPart > 0) append("-part${currentPart + 1}")
            append(".log.txt")
        }
        try {
            val existing = findExisting(resolver, name)
            if (existing != null) {
                currentUri = existing
                val stream = resolver.openOutputStream(existing, "wa")
                    ?: error("MediaStore returned no output stream")
                writer = BufferedWriter(OutputStreamWriter(stream, Charsets.UTF_8))
                currentBytes = querySize(resolver, existing)
            } else {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, RELATIVE_DIR)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: error("MediaStore insert returned null")
                currentUri = uri
                val stream = resolver.openOutputStream(uri, "w")
                    ?: error("MediaStore returned no output stream")
                writer = BufferedWriter(OutputStreamWriter(stream, Charsets.UTF_8))
                currentBytes = 0L
            }
            pruneOldFiles(context)
        } catch (error: Throwable) {
            Log.e(TAG, "Unable to open diagnostics file in $RELATIVE_DIR", error)
            closeCurrentFile()
        }
    }

    private fun closeCurrentFile() {
        try {
            writer?.flush()
            writer?.close()
        } catch (error: Throwable) {
            Log.w(TAG, "Error closing diagnostics writer", error)
        }
        writer = null
        currentUri?.let { uri ->
            try {
                appContext?.contentResolver?.update(
                    uri,
                    ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
                    null,
                    null,
                )
            } catch (error: Throwable) {
                Log.w(TAG, "Unable to finalize diagnostics file", error)
            }
        }
        currentUri = null
        currentBytes = 0L
    }

    private fun findExisting(resolver: android.content.ContentResolver, name: String): Uri? {
        val projection = arrayOf(MediaStore.MediaColumns._ID)
        val selection = "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.RELATIVE_PATH}=?"
        resolver.query(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            projection,
            selection,
            arrayOf(name, RELATIVE_DIR),
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                return Uri.withAppendedPath(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    cursor.getLong(0).toString(),
                )
            }
        }
        return null
    }

    private fun querySize(resolver: android.content.ContentResolver, uri: Uri): Long {
        resolver.query(uri, arrayOf(MediaStore.MediaColumns.SIZE), null, null, null)?.use {
            if (it.moveToFirst()) return it.getLong(0)
        }
        return 0L
    }

    private fun pruneOldFiles(context: Context) {
        val cutoff = LocalDate.now().minusDays(RETENTION_DAYS)
            .atStartOfDay(ZoneId.systemDefault()).toEpochSecond()
        val resolver = context.contentResolver
        val projection = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DATE_MODIFIED)
        resolver.query(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            projection,
            "${MediaStore.MediaColumns.RELATIVE_PATH}=? AND ${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?",
            arrayOf(RELATIVE_DIR, "dronegcs-%"),
            null,
        )?.use { cursor ->
            val idColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
            val dateColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)
            while (cursor.moveToNext()) {
                if (cursor.getLong(dateColumn) < cutoff) {
                    val uri = Uri.withAppendedPath(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        cursor.getLong(idColumn).toString(),
                    )
                    runCatching { resolver.delete(uri, null, null) }
                }
            }
        }
    }

    private fun sanitize(value: String): String =
        value.replace('\n', ' ').replace('\r', ' ').take(2000)

    private fun preferences(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
