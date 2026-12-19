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
        detectionDiffFile: File? = null,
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
                    detectionDiffFile?.takeIf { it.isFile }?.let { addFile(zip, "yolo11n-vs-yolo26n-diff.csv", it) }
                    zip.putNextEntry(ZipEntry("README.txt"))
                    zip.write(("DroneGCS Test Lab diagnostic archive\n" +
                        "report.txt: summary and test outcomes\n" +
                        "full-session.log: complete persistent application log\n" +
                        "telemetry.jsonl: timestamped one-second device telemetry samples\n" +
                        "yolo11n-vs-yolo26n-diff.csv: per-frame detections found by only one of the two models, when generated\n")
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

    private fun addDirectory(zip: ZipOutputStream, entryRoot: String, directory: File) {
        if (!directory.isDirectory) return
        directory.walkTopDown().filter { it.isFile }.sortedBy { it.absolutePath }.forEach { file ->
            val relative = file.relativeTo(directory).invariantSeparatorsPath
            zip.putNextEntry(ZipEntry("$entryRoot/$relative"))
            FileInputStream(file).use { input -> input.copyTo(zip) }
            zip.closeEntry()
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
