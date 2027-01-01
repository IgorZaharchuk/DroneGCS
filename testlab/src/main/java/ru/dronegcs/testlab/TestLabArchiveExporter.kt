package ru.dronegcs.testlab

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.net.Uri
import ru.dronegcs.AppFileLogger
import java.io.File
import java.io.FileInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal object TestLabArchiveExporter {
    /**
     * Exports the same diagnostic ZIP from the home screen, without requiring
     * the user to open the full Test Lab runner. Uses the existing session files
     * and AppFileLogger snapshot; no second archive format or logger is created.
     */
    fun exportHomeSnapshot(context: Context): Uri {
        val report = buildString {
            appendLine("DroneGCS diagnostic snapshot")
            appendLine("reportSchemaVersion=2")
            appendLine("appVersion=${runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull()}")
            appendLine("device=${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("android=${Build.VERSION.RELEASE} API ${Build.VERSION.SDK_INT}")
            appendLine("abis=${Build.SUPPORTED_ABIS.joinToString()}")
            appendLine("cpuCores=${Runtime.getRuntime().availableProcessors()}")
            appendLine("timestamp=${java.util.Date()}")
            appendLine()
            appendLine("Exported from the DroneGCS home screen. Full Test Lab session results are included when available.")
        }
        return export(
            context = context,
            report = report,
            logFile = File(context.filesDir, "testlab-session.log"),
            telemetryFile = File(context.filesDir, "testlab-telemetry.jsonl"),
            trackerCsvFile = File(context.filesDir, "ultralytics-tracker-video.csv"),
            gmcCsvFile = File(context.filesDir, "gmc-lk-microbenchmark.csv"),
            gmcMotionCsvFile = File(context.filesDir, "gmc-camera-motion-benchmark.csv"),
        )
    }

    fun export(
        context: Context,
        report: String,
        logFile: File,
        telemetryFile: File,
        trackerCsvFile: File? = null,
        gmcCsvFile: File? = null,
        gmcMotionCsvFile: File? = null,
    ): Uri {
        val resolver = context.contentResolver
        val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US)
            .format(java.util.Date())
        val displayName = "DroneGCS-TestLab-$stamp.zip"
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, displayName)
            put(MediaStore.Downloads.MIME_TYPE, "application/zip")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/DroneGCS")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
        }
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val uri = resolver.insert(collection, values)
            ?: throw IllegalStateException("MediaStore refused to create Downloads archive")
        try {
            resolver.openOutputStream(uri, "w")?.use { raw ->
                ZipOutputStream(raw.buffered()).use { zip ->
                    zip.putNextEntry(ZipEntry("report.txt"))
                    zip.write(report.toByteArray(Charsets.UTF_8))
                    zip.closeEntry()
                    addFile(zip, "full-session.log", logFile)
                    addFile(zip, "telemetry.jsonl", telemetryFile)
                    addFile(zip, "surfaceflinger-dump.txt", File(context.filesDir, "surfaceflinger-dump.txt"))
                    AppFileLogger.writeArchiveEntries(context, zip)
                    trackerCsvFile?.takeIf { it.isFile }?.let { addFile(zip, "ultralytics-tracker-video.csv", it) }
                    gmcCsvFile?.takeIf { it.isFile }?.let { addFile(zip, "gmc-lk-microbenchmark.csv", it) }
                    gmcMotionCsvFile?.takeIf { it.isFile }?.let { addFile(zip, "gmc-camera-motion-benchmark.csv", it) }
                    zip.putNextEntry(ZipEntry("README.txt"))
                    zip.write(("DroneGCS Test Lab diagnostic archive\n" +
                        "report.txt: summary and test outcomes\n" +
                        "full-session.log: complete persistent application log\n" +
                        "telemetry.jsonl: timestamped one-second device identity, CPU/GPU/HTP, memory, temperatures, battery, thermal and RootCore telemetry samples\n" +
                        "app-live-logs/: flushed rotating AppFileLogger logs, including UVC/phone/file-video source, decoder, model fingerprint, adaptive cadence, YOLO/GMC/HTP/tracker/overlay and error events when recording is enabled\n" +
                        "track-history.csv: per-result detections with source, timestamps, IDs, classes, confidence and normalized/pixel coordinates; present when file logging is enabled\nultralytics-tracker-video.csv: tracker observations and per-stage timings, when generated\n" +
                        "gmc-lk-microbenchmark.csv: LK variant timings and flow-parity metrics, when generated\n" +
                        "gmc-camera-motion-benchmark.csv: synthetic virtual-camera motion, ground-truth warp and RANSAC metrics, when generated\n")
                        .toByteArray(Charsets.UTF_8))
                    zip.closeEntry()
                }
            } ?: throw IllegalStateException("Cannot open Downloads output stream")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val published = ContentValues().apply {
                    put(MediaStore.Downloads.IS_PENDING, 0)
                }
                resolver.update(uri, published, null, null)
            }
            return uri
        } catch (error: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw error
        }
    }

    private fun addFile(zip: ZipOutputStream, name: String, file: File) {
        zip.putNextEntry(ZipEntry(name))
        if (file.isFile) {
            FileInputStream(file).use { input -> input.copyTo(zip) }
        } else {
            zip.write("No data collected yet\n".toByteArray(Charsets.UTF_8))
        }
        zip.closeEntry()
    }
}
