package ru.dronegcs

import android.content.Context
import android.net.Uri
import org.json.JSONObject
import ru.dronegcs.ai.yolo.Yolo26nHybridProfile
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.ZipInputStream

/**
 * Private Test Lab model staging.
 *
 * The active detector accepts only the calibrated W8A8 package. The FP32
 * artifact is retained separately as a reference and is never an automatic
 * inference fallback.
 */
internal object HybridModelStore {
    const val EXPECTED_SHA256 =
        "9c58174a1abf03d81ad504d7b78163fe96b5289e06793d5402db75b09c19d2b8"
    const val EXPECTED_CHECKPOINT_SHA256 = Yolo26nHybridProfile.SOURCE_CHECKPOINT_SHA256
    const val W8A8_PROFILE = Yolo26nHybridProfile.W8A8_PROFILE_ID
    private const val W8A8_MODEL_NAME = "dronegcs_yolo26n_hybrid_10class_1024_w8a8.tflite"
    private const val FP32_MODEL_NAME = "yolo26n_hybrid_10class_fp32_reference.tflite"
    private const val MANIFEST_NAME = "$W8A8_MODEL_NAME.json"
    private const val MAX_MODEL_BYTES = 64L * 1024L * 1024L
    private const val MAX_MANIFEST_BYTES = 2L * 1024L * 1024L
    private const val MAX_CALIBRATION_BYTES = 2L * 1024L * 1024L
    private const val EXPECTED_HYBRID_MODEL_SHA256 =
        "4c4b23909c3052a7596280fab2f735c5f00c26dcdf6a5902a74cfdadcc1d9feb"

    fun modelFile(context: Context): File =
        File(modelDirectory(context), W8A8_MODEL_NAME)

    fun modelManifestFile(context: Context): File =
        File(modelDirectory(context), MANIFEST_NAME)

    fun referenceModelFile(context: Context): File =
        File(modelDirectory(context), FP32_MODEL_NAME)

    fun hasW8a8Model(context: Context): Boolean =
        modelFile(context).isFile && modelManifestFile(context).isFile

    fun hasFp32Reference(context: Context): Boolean =
        referenceModelFile(context).isFile

    /**
     * Installs the CI-bundled W8A8 package on first launch.
     * Returns null when this APK has no bundled model or a verified model is
     * already installed. The same strict ZIP/manifest validation as manual
     * import is used; FP32 is never installed as an inference fallback.
     */
    fun installBundledW8a8(context: Context): File? {
        if (hasW8a8Model(context)) return null
        val bundledNames = context.assets.list("hybrid") ?: return null
        if ("w8a8-package.zip" !in bundledNames) return null
        val parent = modelDirectory(context)
        check(parent.exists() || parent.mkdirs()) {
            "Unable to create private Hybrid model directory"
        }
        context.assets.open("hybrid/w8a8-package.zip").buffered().use { source ->
            return importW8a8Package(parent, source)
        }
    }

    fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { source ->
            val buffer = ByteArray(1024 * 1024)
            while (true) {
                val count = source.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().toHex()
    }

    fun profile(file: File): String =
        if (file.name == W8A8_MODEL_NAME) "YOLO26N_HYBRID_W8A8" else "FP32_REFERENCE"

    fun importModel(context: Context, uri: Uri): File {
        val parent = modelDirectory(context)
        check(parent.exists() || parent.mkdirs()) {
            "Unable to create private Hybrid model directory"
        }
        val raw = requireNotNull(context.contentResolver.openInputStream(uri)) {
            "Unable to open selected model file"
        }
        BufferedInputStream(raw).use { source ->
            source.mark(4)
            val first = source.read()
            val second = source.read()
            source.reset()
            return if (first == 0x50 && second == 0x4b) {
                importW8a8Package(parent, source)
            } else {
                importFp32Reference(parent, source)
            }
        }
    }

    private fun importFp32Reference(parent: File, source: InputStream): File {
        val target = File(parent, FP32_MODEL_NAME)
        val temporary = File(parent, "$FP32_MODEL_NAME.importing")
        val backup = File(parent, "$FP32_MODEL_NAME.previous")
        temporary.delete()
        backup.delete()
        try {
            val size = copyBounded(source, temporary, MAX_MODEL_BYTES)
            require(size > 0L) { "Selected FP32 reference model is empty" }
            val actualSha = sha256(temporary)
            require(actualSha == EXPECTED_SHA256) {
                "FP32 reference SHA-256 mismatch. Expected $EXPECTED_SHA256, got $actualSha"
            }
            if (target.exists()) {
                check(target.renameTo(backup)) {
                    "Unable to preserve the previously imported FP32 reference"
                }
            }
            if (!temporary.renameTo(target)) {
                if (backup.exists()) backup.renameTo(target)
                error("Unable to activate the FP32 reference model")
            }
            backup.delete()
            return target
        } catch (error: Throwable) {
            temporary.delete()
            if (!target.exists() && backup.exists()) backup.renameTo(target)
            throw error
        }
    }

    private fun importW8a8Package(parent: File, source: InputStream): File {
        val target = File(parent, W8A8_MODEL_NAME)
        val manifestTarget = File(parent, MANIFEST_NAME)
        val temporary = File(parent, "$W8A8_MODEL_NAME.importing")
        val manifestTemporary = File(parent, "$MANIFEST_NAME.importing")
        val calibrationTemporary = File(parent, "calibration_manifest.json.importing")
        val backup = File(parent, "$W8A8_MODEL_NAME.previous")
        val manifestBackup = File(parent, "$MANIFEST_NAME.previous")
        temporary.delete()
        manifestTemporary.delete()
        calibrationTemporary.delete()
        backup.delete()
        manifestBackup.delete()

        var modelEntrySeen = false
        var manifestEntrySeen = false
        var calibrationEntrySeen = false
        var modelBackedUp = false
        var manifestBackedUp = false
        var newModelInstalled = false
        var newManifestInstalled = false
        try {
            ZipInputStream(source).use { archive ->
                while (true) {
                    val entry = archive.nextEntry ?: break
                    require(!entry.isDirectory) { "W8A8 package must not contain directory entries" }
                    when (entry.name) {
                        "model.tflite", W8A8_MODEL_NAME -> {
                            require(!modelEntrySeen) { "Duplicate model payload in W8A8 package" }
                            modelEntrySeen = true
                            copyBounded(archive, temporary, MAX_MODEL_BYTES)
                        }
                        "manifest.json", MANIFEST_NAME -> {
                            require(!manifestEntrySeen) { "Duplicate model sidecar in W8A8 package" }
                            manifestEntrySeen = true
                            copyBounded(archive, manifestTemporary, MAX_MANIFEST_BYTES)
                        }
                        "calibration_manifest.json" -> {
                            require(!calibrationEntrySeen) { "Duplicate calibration manifest in W8A8 package" }
                            calibrationEntrySeen = true
                            copyBounded(archive, calibrationTemporary, MAX_CALIBRATION_BYTES)
                        }
                        else -> error("Unexpected W8A8 package entry: ${entry.name}")
                    }
                    archive.closeEntry()
                }
            }
            require(modelEntrySeen && manifestEntrySeen) {
                "W8A8 package must contain exactly model.tflite and manifest.json"
            }
            require(temporary.isFile && temporary.length() > 0L) {
                "W8A8 model payload is empty"
            }
            require(manifestTemporary.isFile && manifestTemporary.length() > 0L) {
                "W8A8 manifest is empty"
            }
            validateW8a8Manifest(temporary, manifestTemporary)
            if (calibrationEntrySeen) {
                val sidecar = JSONObject(manifestTemporary.readText(Charsets.UTF_8))
                val quantization = sidecar.getJSONObject("quantization")
                require(quantization.optString("calibration_manifest_sha256") == sha256(calibrationTemporary)) {
                    "Embedded calibration manifest SHA-256 does not match the model sidecar"
                }
                val calibration = JSONObject(calibrationTemporary.readText(Charsets.UTF_8))
                require(calibration.optString("dataset_profile") == "user-drive-video-calibration-v1" &&
                    calibration.optInt("frame_count", 0) >= 300
                ) { "Embedded Hybrid calibration manifest does not match the pinned profile" }
            }

            if (target.exists()) {
                check(target.renameTo(backup)) { "Unable to preserve the previous W8A8 model" }
                modelBackedUp = true
            }
            if (manifestTarget.exists()) {
                check(manifestTarget.renameTo(manifestBackup)) {
                    "Unable to preserve the previous W8A8 manifest"
                }
                manifestBackedUp = true
            }
            if (!temporary.renameTo(target)) {
                error("Unable to activate the W8A8 model")
            }
            newModelInstalled = true
            if (!manifestTemporary.renameTo(manifestTarget)) {
                error("Unable to activate the W8A8 model manifest")
            }
            newManifestInstalled = true
            backup.delete()
            manifestBackup.delete()
            calibrationTemporary.delete()
            return target
        } catch (error: Throwable) {
            temporary.delete()
            manifestTemporary.delete()
            calibrationTemporary.delete()
            if (newModelInstalled) target.delete()
            if (newManifestInstalled) manifestTarget.delete()
            if (modelBackedUp && backup.exists()) backup.renameTo(target)
            if (manifestBackedUp && manifestBackup.exists()) manifestBackup.renameTo(manifestTarget)
            throw error
        }
    }

    private fun validateW8a8Manifest(model: File, manifestFile: File) {
        val manifest = JSONObject(manifestFile.readText(Charsets.UTF_8))
        require(manifest.optString("profile") == W8A8_PROFILE) {
            "Unexpected YOLO26n Hybrid profile: ${manifest.optString("profile")}"
        }
        require(manifest.optString("precision") == "w8a8") {
            "Imported package is not W8A8"
        }
        require(manifest.optString("checkpoint_sha256") == EXPECTED_CHECKPOINT_SHA256) {
            "W8A8 package checkpoint SHA-256 does not match the pinned YOLO26n Hybrid checkpoint"
        }
        require(manifest.optString("model_sha256") == EXPECTED_HYBRID_MODEL_SHA256 &&
            manifest.optString("model_sha256") == sha256(model)
        ) { "W8A8 model SHA-256 does not match the pinned Hybrid artifact" }
        require(manifest.optString("exported_at_utc").isNotBlank()) {
            "W8A8 manifest has no export timestamp"
        }

        val toolchain = manifest.getJSONObject("toolchain")
        require(toolchain.optString("ultralytics") == "8.4.90")
        require(toolchain.optString("litert_torch") == "0.12.0")
        require(toolchain.optString("ai_edge_litert") == "2.5.0")
        require(toolchain.optString("litert_quantizer") == "0.13.0")

        val quantization = manifest.getJSONObject("quantization")
        require(quantization.optString("scheme") == "static_wi8_ai8") {
            "Hybrid model must use static INT8 weights + INT8 activations"
        }
        require(quantization.optInt("internal_int8_tensor_count", 0) > 0) {
            "W8A8 graph contains no recorded internal INT8 tensors"
        }
        require(quantization.optString("graph_boundary_dtype") == "float32") {
            "W8A8 graph boundary must remain FP32 for the native HTP ABI"
        }
        require(quantization.optInt("calibration_frame_count", 0) >= 300) {
            "Hybrid W8A8 calibration must contain at least 300 frames"
        }
        require(quantization.optString("calibration_manifest_sha256").matches(Regex("[0-9a-f]{64}"))) {
            "Hybrid calibration manifest SHA-256 is missing or invalid"
        }
        require(quantization.optString("calibration_dataset_profile") == "user-drive-video-calibration-v1") {
            "Unexpected Hybrid calibration dataset profile"
        }

        val input = manifest.getJSONObject("input")
        require(input.optString("dtype") == "float32")
        requireShape(input.getJSONArray("shape"), intArrayOf(1, 3, 1024, 1024), "input")

        val outputs = manifest.getJSONObject("outputs")
        val detections = outputs.getJSONObject("detections")
        require(detections.optString("dtype") == "float32")
        requireShape(detections.getJSONArray("shape"), intArrayOf(1, 14, 21_504), "detections")
        val detectionContract = outputs.getJSONObject("detections_contract")
        require(detectionContract.optString("box_units") == "normalized_0_1")
        require(detectionContract.optString("box_format") == "xyxy")
        require(detectionContract.optString("scores") == "sigmoid probabilities")

        val p3 = outputs.getJSONObject("p3")
        require(p3.optString("dtype") == "float32")
        requireShape(p3.getJSONArray("shape"), intArrayOf(1, 64, 128, 128), "P3")
        val p3Contract = outputs.getJSONObject("p3_contract")
        require(p3Contract.optInt("stride", -1) == 8)
        require(p3Contract.optInt("channels", -1) == 64)
    }

    private fun requireShape(actual: org.json.JSONArray, expected: IntArray, label: String) {
        require(actual.length() == expected.size) { "Unexpected $label tensor rank" }
        for (index in expected.indices) {
            require(actual.getInt(index) == expected[index]) {
                "Unexpected $label tensor shape: $actual"
            }
        }
    }

    private fun copyBounded(input: InputStream, target: File, maximumBytes: Long): Long {
        var total = 0L
        FileOutputStream(target).use { output ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                require(total <= maximumBytes) {
                    "Imported file exceeds the ${maximumBytes / (1024 * 1024)} MiB limit"
                }
                output.write(buffer, 0, count)
            }
            output.fd.sync()
        }
        return total
    }

    private fun modelDirectory(context: Context): File =
        File(context.filesDir, "models/hybrid")

    private fun ByteArray.toHex(): String = joinToString("") {
        "%02x".format(it.toInt() and 0xff)
    }
}
