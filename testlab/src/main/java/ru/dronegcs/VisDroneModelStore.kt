package ru.dronegcs

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

/**
 * Private Test Lab model staging. The model is imported by the user and is
 * never bundled into Git, CI artifacts, or either APK.
 */
internal object VisDroneModelStore {
    const val EXPECTED_SHA256 =
        "9c58174a1abf03d81ad504d7b78163fe96b5289e06793d5402db75b09c19d2b8"
    private const val MODEL_NAME = "yolo26s_visdrone_1024.tflite"
    private const val MAX_MODEL_BYTES = 64L * 1024L * 1024L

    fun modelFile(context: Context): File =
        File(File(context.filesDir, "models/visdrone"), MODEL_NAME)

    fun importModel(context: Context, uri: Uri): File {
        val target = modelFile(context)
        val parent = target.parentFile ?: error("Model destination has no parent directory")
        check(parent.exists() || parent.mkdirs()) { "Unable to create private VisDrone model directory" }
        val temporary = File(parent, "$MODEL_NAME.importing")
        val backup = File(parent, "$MODEL_NAME.previous")
        temporary.delete()
        backup.delete()

        val digest = MessageDigest.getInstance("SHA-256")
        var totalBytes = 0L
        try {
            val input = requireNotNull(context.contentResolver.openInputStream(uri)) {
                "Unable to open selected model file"
            }
            input.use { source ->
                FileOutputStream(temporary).use { destination ->
                    val buffer = ByteArray(1024 * 1024)
                    while (true) {
                        val count = source.read(buffer)
                        if (count < 0) break
                        totalBytes += count
                        require(totalBytes <= MAX_MODEL_BYTES) { "Selected file exceeds the 64 MiB model limit" }
                        digest.update(buffer, 0, count)
                        destination.write(buffer, 0, count)
                    }
                    destination.fd.sync()
                }
            }
            require(totalBytes > 0L) { "Selected model file is empty" }
            val actualSha = digest.digest().joinToString("") {
                "%02x".format(it.toInt() and 0xff)
            }
            require(actualSha == EXPECTED_SHA256) {
                "Model SHA-256 mismatch. Expected $EXPECTED_SHA256, got $actualSha"
            }

            if (target.exists()) {
                check(target.renameTo(backup)) { "Unable to preserve the previously imported model" }
            }
            if (!temporary.renameTo(target)) {
                if (backup.exists()) backup.renameTo(target)
                error("Unable to activate the imported VisDrone model")
            }
            backup.delete()
            return target
        } catch (error: Throwable) {
            temporary.delete()
            if (!target.exists() && backup.exists()) backup.renameTo(target)
            throw error
        }
    }
}
