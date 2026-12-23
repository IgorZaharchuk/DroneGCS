package ru.dronegcs

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.io.FileInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.logging.FileHandler
import java.util.logging.Level
import java.util.logging.Logger
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Compact, asynchronous diagnostics.
 *
 * The bounded rotating source log remains app-private. A current snapshot is
 * published to Download/DroneGCS/dronegcs-live.log through MediaStore, so it
 * is visible in the user's Downloads folder without broad storage permission.
 */
object AppFileLogger {
    private const val TAG = "DroneGCSFileLog"
    private const val PREFS = "app_diagnostics"
    private const val PREF_ENABLED = "file_logging_enabled"
    private const val PREF_DOWNLOAD_URI = "download_log_uri"
    private const val MAX_FILE_BYTES = 8 * 1024 * 1024
    private const val FILE_COUNT = 4
    private const val DOWNLOAD_NAME = "dronegcs-live.log"
    private val DOWNLOAD_NAMES = listOf("dronegcs-live.log", "dronegcs-1.log", "dronegcs-2.log", "dronegcs-3.log")

    private val executor: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "dronegcs-file-log").apply { isDaemon = true }
        }
    private val lock = Any()
    @Volatile private var enabled = false
    @Volatile private var initialized = false
    private var appContext: Context? = null
    private var fileLogger: Logger? = null
    private var fileHandler: FileHandler? = null
    private var snapshotTask: ScheduledFuture<*>? = null

    fun isEnabled(context: Context): Boolean {
        synchronized(lock) {
            if (!initialized) {
                appContext = context.applicationContext
                enabled = preferences(context).getBoolean(PREF_ENABLED, false)
                initialized = true
                if (enabled) executor.execute { openLoggerIfNeeded() }
            }
            return enabled
        }
    }

    fun setEnabled(context: Context, value: Boolean) {
        synchronized(lock) {
            appContext = context.applicationContext
            initialized = true
            enabled = value
            preferences(context).edit().putBoolean(PREF_ENABLED, value).apply()
            executor.execute {
                if (value) {
                    openLoggerIfNeeded()
                    writeLine(Level.INFO, "logging", "enabled; destination=Download/DroneGCS/$DOWNLOAD_NAME")
                    publishSnapshot()
                } else {
                    writeLine(Level.INFO, "logging", "disabled")
                    publishSnapshot()
                    closeLogger()
                }
            }
        }
    }

    fun log(context: Context, event: String, details: String = "", level: String = "INFO") {
        if (!isEnabled(context)) return
        val severity = when (level.uppercase()) {
            "WARN", "WARNING" -> Level.WARNING
            "ERROR", "SEVERE" -> Level.SEVERE
            "DEBUG", "FINE" -> Level.FINE
            else -> Level.INFO
        }
        val cleanDetails = details.replace('\n', ' ').replace('\r', ' ')
        val message = if (cleanDetails.isBlank()) event else "$event | $cleanDetails"
        executor.execute { writeLine(severity, event, message) }
    }

    /**
     * Adds the existing rotating live diagnostics to a Test Lab archive.
     * The flush and file reads run on the logger's single writer executor, so
     * the ZIP sees a consistent, flushed snapshot without introducing another logger.
     */
    fun writeArchiveEntries(context: Context, zip: ZipOutputStream) {
        isEnabled(context)
        executor.submit {
            fileHandler?.flush()
            val directory = logDirectory(context)
            var copied = 0
            for (index in 0 until FILE_COUNT) {
                val source = File(directory, "dronegcs-$index.log")
                if (!source.isFile) continue
                zip.putNextEntry(ZipEntry("app-live-logs/${DOWNLOAD_NAMES[index]}"))
                FileInputStream(source).use { input -> input.copyTo(zip) }
                zip.closeEntry()
                copied++
            }
            zip.putNextEntry(ZipEntry("app-live-logs/README.txt"))
            val state = if (enabled) "enabled" else "disabled"
            zip.write("Existing AppFileLogger snapshot; recording=$state; files=$copied. These are the same rotating logs published to Download/DroneGCS.\n".toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }.get(15, TimeUnit.SECONDS)
    }

    private fun writeLine(level: Level, event: String, message: String) {
        try {
            openLoggerIfNeeded()
            fileLogger?.log(level, message)
        } catch (error: Throwable) {
            Log.e(TAG, "Unable to write diagnostics event: $event", error)
        }
    }

    private fun openLoggerIfNeeded() {
        if (!enabled || fileHandler != null) return
        val context = appContext ?: return
        try {
            val directory = logDirectory(context)
            check(directory.exists() || directory.mkdirs()) {
                "Unable to create diagnostics directory: $directory"
            }
            val logger = Logger.getLogger("ru.dronegcs.file")
            logger.useParentHandlers = false
            logger.level = Level.ALL
            val handler = FileHandler(
                File(directory, "dronegcs-%g.log").absolutePath,
                MAX_FILE_BYTES,
                FILE_COUNT,
                true,
            )
            handler.formatter = object : java.util.logging.Formatter() {
                private val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
                override fun format(record: java.util.logging.LogRecord): String =
                    "${timestamp.format(Date(record.millis))} ${record.level.name} ${record.message}\n"
            }
            handler.level = Level.ALL
            logger.addHandler(handler)
            fileLogger = logger
            fileHandler = handler
            snapshotTask = executor.scheduleWithFixedDelay(
                { publishSnapshot() }, 15, 15, TimeUnit.SECONDS,
            )
            Log.i(TAG, "Diagnostics enabled; live snapshot target=Download/DroneGCS/$DOWNLOAD_NAME")
        } catch (error: Throwable) {
            Log.e(TAG, "Unable to open diagnostics log file", error)
            closeLogger()
        }
    }

    private fun publishSnapshot() {
        val context = appContext ?: return
        val handler = fileHandler ?: return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        try {
            handler.flush()
            val directory = logDirectory(context)
            val prefs = preferences(context)
            val legacyUri = prefs.getString(PREF_DOWNLOAD_URI, null)
            if (legacyUri != null && prefs.getString("$PREF_DOWNLOAD_URI.0", null) == null) {
                prefs.edit().putString("$PREF_DOWNLOAD_URI.0", legacyUri)
                    .remove(PREF_DOWNLOAD_URI).apply()
            }
            for (index in 0 until FILE_COUNT) {
                val source = File(directory, "dronegcs-$index.log")
                val preferenceKey = "$PREF_DOWNLOAD_URI.$index"
                val savedUri = prefs.getString(preferenceKey, null)?.let(Uri::parse)
                if (!source.isFile) {
                    if (savedUri != null) {
                        runCatching { context.contentResolver.delete(savedUri, null, null) }
                        prefs.edit().remove(preferenceKey).apply()
                    }
                    continue
                }
                var uri = savedUri
                if (uri == null || !canWrite(context, uri)) {
                    uri = createDownloadLog(context, DOWNLOAD_NAMES[index])
                    prefs.edit().putString(preferenceKey, uri.toString()).apply()
                }
                context.contentResolver.openOutputStream(uri, "wt")?.use { output ->
                    FileInputStream(source).use { input -> input.copyTo(output) }
                } ?: error("Unable to publish ${source.name} to Downloads")
            }
        } catch (error: Throwable) {
            Log.e(TAG, "Unable to publish diagnostic logs to Download/DroneGCS", error)
        }
    }

    private fun canWrite(context: Context, uri: Uri): Boolean =
        runCatching {
            context.contentResolver.openOutputStream(uri, "wa")?.use { true } ?: false
        }.getOrDefault(false)

    private fun createDownloadLog(context: Context, displayName: String): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, displayName)
            put(MediaStore.Downloads.MIME_TYPE, "text/plain")
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/DroneGCS")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: error("MediaStore refused Download/DroneGCS log")
        context.contentResolver.update(uri, ContentValues().apply {
            put(MediaStore.Downloads.IS_PENDING, 0)
        }, null, null)
        return uri
    }

    private fun closeLogger() {
        snapshotTask?.cancel(false)
        snapshotTask = null
        fileHandler?.let { handler ->
            try {
                fileLogger?.removeHandler(handler)
                handler.close()
            } catch (error: Throwable) {
                Log.w(TAG, "Unable to close diagnostics log handler", error)
            }
        }
        fileHandler = null
        fileLogger = null
    }

    private fun logDirectory(context: Context): File {
        val base = context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS)
            ?: context.filesDir
        return File(base, "DroneGCS/logs")
    }

    private fun preferences(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
