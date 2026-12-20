package ru.dronegcs.testlab

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.net.Uri
import java.io.File
import java.io.FileInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal object TestLabArchiveExporter {
    fun export(
        context: Context,
        report: String,
        logFile: File,
        telemetryFile: File,
        trackerCsvFile: File? = null,
        gmcSortCsvFiles: List<File> = emptyList(),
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
                    trackerCsvFile?.takeIf { it.isFile }?.let { addFile(zip, "ultralytics-tracker-video.csv", it) }
                    gmcSortCsvFiles.filter { it.isFile && it.extension.equals("csv", ignoreCase = true) }
                        .distinctBy { it.name }.sortedBy { it.name }
                        .forEach { addFile(zip, it.name, it) }
                    zip.putNextEntry(ZipEntry("README.txt"))
                    zip.write(("DroneGCS Test Lab diagnostic archive\n" +
                        "report.txt: summary and test outcomes\n" +
                        "full-session.log: complete persistent application log\n" +
                        "telemetry.jsonl: timestamped one-second device telemetry samples\n" +
                        "ultralytics-tracker-video.csv: full-video three-profile tracker observations, source PTS/CRC32, boxes and per-stage timings, when generated\n" +
                        "gmc-sort-ablation-*.csv: per-run GMC sort A/B frame timings, source CRC32, flow CRC32 and GPU stage timings; all retained runs are included when generated\n" +
                        "gmc-lk-ablation-*.csv: per-run LK reduction A/B timings, source CRC32, flow endpoint parity and GPU stage timings; all retained runs are included when generated\n")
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
