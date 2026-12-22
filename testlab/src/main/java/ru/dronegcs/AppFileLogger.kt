package ru.dronegcs

import android.content.Context
import android.os.Environment
import android.util.Log
import java.io.File
import java.util.concurrent.Executors
import java.util.logging.FileHandler
import java.util.logging.Level
import java.util.logging.Logger
import java.util.logging.SimpleFormatter

/**
 * Optional application diagnostics written by the JDK logging FileHandler.
 * Writes are queued so camera and UI threads never wait for disk I/O.
 */
object AppFileLogger {
    private const val TAG = "DroneGCSFileLog"
    private const val PREFS = "app_diagnostics"
    private const val PREF_ENABLED = "file_logging_enabled"
    private const val MAX_FILE_BYTES = 4 * 1024 * 1024
    private const val FILE_COUNT = 3

    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "dronegcs-file-log").apply { isDaemon = true }
    }
    private val lock = Any()
    @Volatile private var enabled = false
    @Volatile private var initialized = false
    private var appContext: Context? = null
    private var fileLogger: Logger? = null
    private var fileHandler: FileHandler? = null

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
                    writeLine(Level.INFO, "file_logging_enabled", "file=${logDirectory(context)}")
                } else {
                    writeLine(Level.INFO, "file_logging_disabled", "")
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
        val message = if (details.isBlank()) event else "$event | $details"
        executor.execute { writeLine(severity, event, message) }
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
            handler.formatter = SimpleFormatter()
            handler.level = Level.ALL
            logger.addHandler(handler)
            fileLogger = logger
            fileHandler = handler
            Log.i(TAG, "Diagnostics file logging started: $directory")
        } catch (error: Throwable) {
            Log.e(TAG, "Unable to open diagnostics log file", error)
            closeLogger()
        }
    }

    private fun closeLogger() {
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
