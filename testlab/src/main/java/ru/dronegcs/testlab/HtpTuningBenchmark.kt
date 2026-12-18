package ru.dronegcs.testlab

import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import ru.dronegcs.ai.backend.litert.Yolo11CocoLabels
import ru.dronegcs.ai.core.Detection
import ru.dronegcs.ai.preprocess.LetterboxTransform
import ru.dronegcs.ai.preprocess.VulkanYuvPreprocessor
import ru.dronegcs.ai.yolo.YoloBoxFormat
import ru.dronegcs.ai.yolo.YoloCoordinateUnits
import ru.dronegcs.ai.yolo.YoloDecoder
import ru.dronegcs.ai.yolo.YoloDecoderConfig
import ru.dronegcs.ai.yolo.YoloOutputLayout
import ru.dronegcs.ai.yolo.YoloOutputTensor
import ru.dronegcs.ai.yolo.YoloScoreActivation
import ru.dronegcs.ai.yolo.YoloScoreFormat
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.roundToInt

/**
 * HTP tuning experiments live entirely in Test Lab. Each profile gets a fresh
 * LiteRT environment and CompiledModel; no production detector/session is reused.
 *
 * Inputs are preprocessed by the existing Vulkan YUV path to FP32 and then
 * written through LiteRT TensorBuffer. This intentionally measures model/HTP
 * options, not the production FastRPC one-copy contract.
 */
internal object HtpTuningBenchmark {
    private const val INPUT_SIZE = 960
    private const val WARMUP = 30
    private const val MEASURED = 960
    private const val CLASS_COUNT = 80
    private const val PAD = 114f / 255f

    private data class Profile(
        val id: String,
        val description: String,
        val modelAsset: String = "yolo11n-960.tflite",
        val options: CompiledModel.QualcommOptions? = null,
    )

    private data class Sample(
        val preprocessMs: Double,
        val writeMs: Double,
        val runMs: Double,
        val readMs: Double,
        val decodeMs: Double,
        val nativeRunMs: Double,
        val detections: List<Detection>,
    )

    private data class Quality(val precision: Double, val recall: Double, val meanConfidenceDelta: Double)

    private data class Summary(
        val profile: Profile,
        val compileMs: Double,
        val samples: List<Sample>,
        val fileBytes: Long,
        val thermalStart: Int,
        val thermalEnd: Int,
        val sourceTiming: String,
    )

    private val decoder = YoloDecoder(
        YoloDecoderConfig(
            classCount = CLASS_COUNT,
            classNames = Yolo11CocoLabels.names,
            outputLayout = YoloOutputLayout.CHANNELS_FIRST,
            boxFormat = YoloBoxFormat.CENTER_XY_WIDTH_HEIGHT,
            scoreFormat = YoloScoreFormat.CLASS_SCORES_ONLY,
            scoreActivation = YoloScoreActivation.NONE,
            coordinateUnits = YoloCoordinateUnits.NORMALIZED,
            confidenceThreshold = 0.25f,
            iouThreshold = 0.45f,
            maxDetections = 100,
            classAwareNms = true,
        )
    )

    private val profiles = listOf(
        Profile("fp32-default", "FP32 · HTP defaults"),
        Profile("fp32-burst", "FP32 · BURST", options = qnn(
            performance = CompiledModel.QualcommOptions.HtpPerformanceMode.BURST)),
        Profile("fp32-sustained", "FP32 · SUSTAINED_HIGH_PERFORMANCE", options = qnn(
            performance = CompiledModel.QualcommOptions.HtpPerformanceMode.SUSTAINED_HIGH_PERFORMANCE)),
        Profile("fp32-high", "FP32 · HIGH_PERFORMANCE", options = qnn(
            performance = CompiledModel.QualcommOptions.HtpPerformanceMode.HIGH_PERFORMANCE)),
        Profile("fp32-vtcm-4", "FP32 · VTCM 4 MiB + BURST", options = qnn(
            performance = CompiledModel.QualcommOptions.HtpPerformanceMode.BURST, vtcm = 4)),
        Profile("fp32-vtcm-16", "FP32 · VTCM 16 MiB + BURST", options = qnn(
            performance = CompiledModel.QualcommOptions.HtpPerformanceMode.BURST, vtcm = 16)),
        Profile("fp32-hvx-2", "FP32 · 2 HVX threads + BURST", options = qnn(
            performance = CompiledModel.QualcommOptions.HtpPerformanceMode.BURST, hvxThreads = 2)),
        Profile("fp32-hvx-8", "FP32 · 8 HVX threads + BURST", options = qnn(
            performance = CompiledModel.QualcommOptions.HtpPerformanceMode.BURST, hvxThreads = 8)),
        Profile("fp32-no-fold-relu", "FP32 · Fold ReLU off + BURST", options = qnn(
            performance = CompiledModel.QualcommOptions.HtpPerformanceMode.BURST, foldRelu = false)),
        Profile("fp32-dlbc", "FP32 · DLBC activations + BURST", options = qnn(
            performance = CompiledModel.QualcommOptions.HtpPerformanceMode.BURST, dlbc = true)),
        Profile("fp32-dlbc-weights", "FP32 · DLBC weights + BURST", options = qnn(
            performance = CompiledModel.QualcommOptions.HtpPerformanceMode.BURST, dlbcWeights = true)),
        Profile("fp32-dlbc-both", "FP32 · DLBC activations + weights + BURST", options = qnn(
            performance = CompiledModel.QualcommOptions.HtpPerformanceMode.BURST, dlbc = true, dlbcWeights = true)),
        Profile("fp32-priority-high", "FP32 · graph priority high + BURST", options = qnn(
            performance = CompiledModel.QualcommOptions.HtpPerformanceMode.BURST,
            priority = CompiledModel.QualcommOptions.GraphPriority.HIGH)),
        Profile("fp32-vtcm-8", "FP32 · VTCM 8 MiB + BURST", options = qnn(
            performance = CompiledModel.QualcommOptions.HtpPerformanceMode.BURST, vtcm = 8)),
        Profile("fp32-hvx-4", "FP32 · 4 HVX threads + BURST", options = qnn(
            performance = CompiledModel.QualcommOptions.HtpPerformanceMode.BURST, hvxThreads = 4)),
        Profile("fp32-vulkan-o3", "FP32 · O3 + BURST", options = qnn(
            performance = CompiledModel.QualcommOptions.HtpPerformanceMode.BURST,
            optimization = CompiledModel.QualcommOptions.OptimizationLevel.HTP_OPTIMIZE_FOR_INFERENCE_O3)),
        Profile("fp32-o1-burst", "FP32 · O1 + BURST", options = qnn(
            performance = CompiledModel.QualcommOptions.HtpPerformanceMode.BURST,
            optimization = CompiledModel.QualcommOptions.OptimizationLevel.HTP_OPTIMIZE_FOR_INFERENCE)),
    )

    private data class StoredProfile(
        val id: String,
        val line: String,
        val p95Ms: Double?,
        val thermalStart: Int,
        val thermalEnd: Int,
        val precision: Double?,
        val recall: Double?,
    )

    private data class SavedRun(
        val fingerprint: String,
        val profiles: Map<String, StoredProfile>,
        val baseline: List<List<Detection>>?,
    )

    fun run(context: Context, shouldStop: () -> Boolean): TestOutcome {
        if (!VulkanYuvPreprocessor.deviceInfo().startsWith("READY | ")) {
            return TestOutcome(TestStatus.SKIP, "Vulkan unavailable; HTP model-option benchmark requires the existing Vulkan YUV preprocessor")
        }
        val modelFile = File(context.cacheDir, "testlab-yolo11n-960.tflite")
        if (!modelFile.isFile || modelFile.length() == 0L) {
            context.assets.open("yolo11n-960.tflite").use { input ->
                modelFile.outputStream().use { output -> input.copyTo(output) }
            }
        }
        val checkpointFile = File(context.filesDir, "htp-tuning-checkpoint-v1.json")
        val fingerprint = checkpointFingerprint(context, modelFile)
        val restored = readCheckpoint(checkpointFile, fingerprint)
        val completed = LinkedHashMap<String, StoredProfile>().apply {
            restored?.profiles?.forEach { (id, value) -> put(id, value) }
        }
        var baselineDetections = restored?.baseline
        var thermalAbort = false
        val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val thermalBefore = if (android.os.Build.VERSION.SDK_INT >= 29) power.currentThermalStatus else -1

        TestLabProgress.report(
            "Подготовка HTP tuning",
            "Профилей: ${profiles.size}; восстановлено: ${completed.size}; 30 прогрев + 960 измерений на профиль",
            completed.size,
            profiles.size,
        )
        for ((profileIndex, profile) in profiles.withIndex()) {
            if (shouldStop()) break
            if (completed.containsKey(profile.id)) {
                TestLabProgress.report(
                    "Восстановление HTP tuning",
                    "${profileIndex + 1}/${profiles.size} · ${profile.id} уже сохранён — пропуск",
                    profileIndex + 1,
                    profiles.size,
                )
                continue
            }
            val thermalNow = if (android.os.Build.VERSION.SDK_INT >= 29) power.currentThermalStatus else -1
            if (thermalNow >= 3) {
                thermalAbort = true
                TestLabProgress.report("Остановка по температуре", "Thermal status ${thermalName(thermalNow)}; новые профили не запускаются", profileIndex, profiles.size)
                break
            }
            TestLabProgress.report(
                "Подготовка HTP профиля",
                "${profileIndex + 1}/${profiles.size} · ${profile.id}",
                profileIndex,
                profiles.size,
            )
            val summary = try {
                runProfile(context, profile, profileIndex, profiles.size, modelFile, shouldStop, baselineDetections)
            } catch (error: Throwable) {
                val line = "${profile.id}=UNSUPPORTED(${error.javaClass.simpleName}: ${error.message})"
                completed[profile.id] = StoredProfile(profile.id, line, null, -1, -1, null, null)
                saveCheckpoint(checkpointFile, fingerprint, completed, baselineDetections)
                continue
            }
            if (summary == null) {
                val thermalNow = if (android.os.Build.VERSION.SDK_INT >= 29) power.currentThermalStatus else -1
                thermalAbort = thermalNow >= 3
                break
            }
            if (profile.id == "fp32-default") {
                baselineDetections = summary.samples.map { it.detections }
            }
            val quality = if (profile.id == "fp32-default") Quality(1.0, 1.0, 0.0) else {
                qualityAgainstBaseline(baselineDetections, summary.samples.map { it.detections })
            }
            val line = formatSummary(summary, quality)
            completed[profile.id] = StoredProfile(
                profile.id,
                line,
                p95E2e(summary.samples),
                summary.thermalStart,
                summary.thermalEnd,
                quality?.precision,
                quality?.recall,
            )
            // Commit only at a completed-profile boundary. A process crash during a
            // native compile/inference reruns that profile, while earlier profiles survive.
            saveCheckpoint(checkpointFile, fingerprint, completed, baselineDetections)
            TestLabProgress.report(
                "HTP профиль сохранён",
                "${profileIndex + 1}/${profiles.size} · ${profile.id}",
                profileIndex + 1,
                profiles.size,
            )
        }

        TestLabProgress.report("Анализ HTP tuning", "Сравнение сохранённых профилей и выбор режима", profiles.size, profiles.size)
        val thermalAfter = if (android.os.Build.VERSION.SDK_INT >= 29) power.currentThermalStatus else -1
        val ordered = profiles.mapNotNull { completed[it.id] }
        val eligible = ordered.filter { profile ->
            profile.p95Ms != null &&
                profile.precision != null && profile.precision >= 0.99 &&
                profile.recall != null && profile.recall >= 0.99 &&
                profile.thermalStart < 3 && profile.thermalEnd < 3
        }
        val winner = eligible.minByOrNull { it.p95Ms ?: Double.MAX_VALUE }
        val allCompleted = profiles.all { completed.containsKey(it.id) }
        val report = buildString {
            append("benchmark=TestLab-only-HtpTuning; device=${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}; ")
            append("model=YOLO11n-FP32-960; warmup=$WARMUP; measured=$MEASURED; ")
            append("input=Testvideo-v1; preprocessing=Vulkan-YUV420-to-NV21+Vulkan-NV21-to-CHW-FP32; transport=LiteRT-TensorBuffer-writeFloat; ")
            append("npuFallback=disabled; compilerCache=enabled; thermalBefore=${thermalName(thermalBefore)}; thermalAfter=${thermalName(thermalAfter)}; ")
            append("profilesCompleted=${completed.size}/${profiles.size}; ")
            append("qualityGate=agreementPrecision>=99%,agreementRecall>=99%,thermal<SEVERE; ")
            append("bestEligibleByE2Ep95=${winner?.id ?: "none"}(${winner?.p95Ms?.let { fmt(it) } ?: "n/a"}ms); ")
            append(ordered.joinToString(" || ") { it.line })
            append("; checkpoint=${if (allCompleted) "complete" else "saved"}")
            append("; qualityMetric=agreement-vs-FP32-proxy-not-ground-truth-mAP")
        }
        if (allCompleted) checkpointFile.delete()
        return when {
            shouldStop() || thermalAbort || !allCompleted -> TestOutcome(TestStatus.SKIP, report)
            else -> TestOutcome(TestStatus.PASS, report)
        }
    }

    private fun checkpointFingerprint(context: Context, modelFile: File): String =
        listOf(
            BuildConfig.VERSION_NAME,
            BuildConfig.GIT_SHA,
            android.os.Build.MODEL,
            android.os.Build.VERSION.SDK_INT.toString(),
            modelFile.length().toString(),
            sha256(modelFile),
            "Testvideo-v1:5fde84dc63832eb28099b0ed3b690896479feca7ce43d69e339b5fe7c1ea3f42",
            profiles.joinToString(",") { it.id },
        ).joinToString("|")

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun saveCheckpoint(
        file: File,
        fingerprint: String,
        completed: Map<String, StoredProfile>,
        baseline: List<List<Detection>>?,
    ) {
        val json = JSONObject().apply {
            put("schema", 1)
            put("fingerprint", fingerprint)
            put("profiles", JSONArray().apply {
                completed.values.forEach { profile ->
                    put(JSONObject().apply {
                        put("id", profile.id)
                        put("line", profile.line)
                        put("p95Ms", profile.p95Ms ?: JSONObject.NULL)
                        put("thermalStart", profile.thermalStart)
                        put("thermalEnd", profile.thermalEnd)
                        put("precision", profile.precision ?: JSONObject.NULL)
                        put("recall", profile.recall ?: JSONObject.NULL)
                    })
                }
            })
            put("baseline", baseline?.let { frames ->
                JSONArray().apply {
                    frames.forEach { frame ->
                        put(JSONArray().apply {
                            frame.forEach { detection ->
                                put(JSONObject().apply {
                                    put("classId", detection.classId)
                                    put("label", detection.label)
                                    put("confidence", detection.confidence.toDouble())
                                    put("left", detection.box.left.toDouble())
                                    put("top", detection.box.top.toDouble())
                                    put("right", detection.box.right.toDouble())
                                    put("bottom", detection.box.bottom.toDouble())
                                })
                            }
                        })
                    }
                }
            } ?: JSONObject.NULL)
            put("updatedAt", System.currentTimeMillis())
        }
        val temporary = File(file.parentFile, "${file.name}.tmp")
        FileOutputStream(temporary).use { stream ->
            stream.write(json.toString().toByteArray(Charsets.UTF_8))
            stream.fd.sync()
        }
        try {
            Files.move(
                temporary.toPath(), file.toPath(),
                StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: Throwable) {
            if (file.exists()) file.delete()
            check(temporary.renameTo(file)) { "Unable to atomically publish HTP tuning checkpoint" }
        }
    }

    private fun readCheckpoint(file: File, fingerprint: String): SavedRun? = runCatching {
        if (!file.isFile) return null
        val json = JSONObject(file.readText())
        if (json.optInt("schema") != 1 || json.optString("fingerprint") != fingerprint) {
            file.delete()
            return null
        }
        val savedProfiles = LinkedHashMap<String, StoredProfile>()
        val profileArray = json.getJSONArray("profiles")
        for (index in 0 until profileArray.length()) {
            val item = profileArray.getJSONObject(index)
            val id = item.getString("id")
            savedProfiles[id] = StoredProfile(
                id,
                item.getString("line"),
                if (item.isNull("p95Ms")) null else item.getDouble("p95Ms"),
                item.optInt("thermalStart", -1),
                item.optInt("thermalEnd", -1),
                if (item.isNull("precision")) null else item.getDouble("precision"),
                if (item.isNull("recall")) null else item.getDouble("recall"),
            )
        }
        val baselineJson = json.optJSONArray("baseline")
        val baseline = baselineJson?.let { frames ->
            (0 until frames.length()).map { frameIndex ->
                val detections = frames.getJSONArray(frameIndex)
                (0 until detections.length()).map { detectionIndex ->
                    val detection = detections.getJSONObject(detectionIndex)
                    Detection(
                        detection.getInt("classId"),
                        detection.getString("label"),
                        detection.getDouble("confidence").toFloat(),
                        ru.dronegcs.ai.core.NormalizedBox(
                            detection.getDouble("left").toFloat(),
                            detection.getDouble("top").toFloat(),
                            detection.getDouble("right").toFloat(),
                            detection.getDouble("bottom").toFloat(),
                        ),
                    )
                }
            }
        }
        SavedRun(fingerprint, savedProfiles, baseline)
    }.getOrNull()

    private fun runProfile(
        context: Context,
        profile: Profile,
        profileIndex: Int,
        profileCount: Int,
        fp32ModelFile: File,
        shouldStop: () -> Boolean,
        baseline: List<List<Detection>>?,
    ): Summary? {
        val modelFile = if (profile.modelAsset == "yolo11n-960.tflite") {
            fp32ModelFile
        } else {
            if (!assetExists(context, profile.modelAsset)) {
                throw UnsupportedOperationException("model asset missing: ${profile.modelAsset}")
            }
            File(context.cacheDir, "testlab-${profile.modelAsset}").also { file ->
                if (!file.isFile || file.length() == 0L) {
                    context.assets.open(profile.modelAsset).use { input ->
                        file.outputStream().use { output -> input.copyTo(output) }
                    }
                }
            }
        }

        val environment = Environment.create(
            context,
            mapOf(
                Environment.Option.DispatchLibraryDir to context.applicationInfo.nativeLibraryDir,
                Environment.Option.CompilerPluginLibraryDir to context.applicationInfo.nativeLibraryDir,
            ),
            true,
        )
        var model: CompiledModel? = null
        var source: VirtualVideoSource? = null
        var inputBuffers: List<com.google.ai.edge.litert.TensorBuffer> = emptyList()
        var outputBuffers: List<com.google.ai.edge.litert.TensorBuffer> = emptyList()
        try {
            val options = CompiledModel.Options(Accelerator.NPU).apply {
                disableAutoFallbackToCpu()
                qualcommOptions = profile.options
            }
            val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            val thermalStart = if (android.os.Build.VERSION.SDK_INT >= 29) power.currentThermalStatus else -1
            TestLabProgress.report(
                "Компиляция HTP",
                "${profileIndex + 1}/${profileCount} · ${profile.id} · ожидание CompiledModel.create",
                profileIndex,
                profileCount,
            )
            val compileStarted = SystemClock.elapsedRealtimeNanos()
            model = CompiledModel.create(modelFile.absolutePath, options, environment)
            val compileMs = elapsedMs(compileStarted)
            val thermalAfterCompile = if (android.os.Build.VERSION.SDK_INT >= 29) power.currentThermalStatus else -1
            if (thermalAfterCompile >= 3) {
                TestLabProgress.report(
                    "Остановка по температуре",
                    "${profile.id} · после компиляции thermal=${thermalName(thermalAfterCompile)}",
                    profileIndex,
                    profileCount,
                )
                return null
            }
            TestLabProgress.report(
                "Создание HTP буферов",
                "${profileIndex + 1}/${profileCount} · ${profile.id} · compile=${fmt(compileMs)} ms",
                profileIndex,
                profileCount,
            )
            inputBuffers = model.createInputBuffers()
            outputBuffers = model.createOutputBuffers()
            check(inputBuffers.size == 1 && outputBuffers.size == 1) {
                "Expected one model input/output; got ${inputBuffers.size}/${outputBuffers.size}"
            }
            val activeSource = VirtualVideoSource(context)
            source = activeSource
            val tensor = FloatArray(3 * INPUT_SIZE * INPUT_SIZE)
            val nv21 = ByteArray(activeSource.sourceWidth * activeSource.sourceHeight * 3 / 2)
            val samples = ArrayList<Sample>(MEASURED)
            TestLabProgress.report(
                "Прогрев HTP",
                "${profileIndex + 1}/${profileCount} · ${profile.id} · 0/${WARMUP}",
                profileIndex,
                profileCount,
                0,
                WARMUP,
            )
            for (index in 0 until WARMUP + MEASURED) {
                if (shouldStop()) return null
                if (index == WARMUP) activeSource.resetTimingStats()
                val thermalNow = if (android.os.Build.VERSION.SDK_INT >= 29) power.currentThermalStatus else -1
                if (thermalNow >= 3) {
                    TestLabProgress.report(
                        "Остановка по температуре",
                        "${profile.id} · кадр ${index} · thermal=${thermalName(thermalNow)}",
                        profileIndex,
                        profileCount,
                    )
                    return null
                }
                val frame = activeSource.nextFrame()
                try {
                    require(frame.width * frame.height * 3 / 2 == nv21.size) {
                        "Testvideo frame dimensions changed during playback"
                    }
                    val plane = frame.planes.single()
                    val bytes = plane.buffer.duplicate()
                    bytes.position(0)
                    bytes.get(nv21)
                    val preprocessStarted = SystemClock.elapsedRealtimeNanos()
                    check(VulkanYuvPreprocessor.processNv21(
                        nv21, 0, nv21.size, plane.rowStride, frame.width, frame.height,
                        frame.rotationDegrees, tensor, INPUT_SIZE, INPUT_SIZE, PAD,
                    )) { "Vulkan NV21 preprocessing failed" }
                    val preprocessMs = elapsedMs(preprocessStarted)

                    val writeStarted = SystemClock.elapsedRealtimeNanos()
                    inputBuffers[0].writeFloat(tensor)
                    val writeMs = elapsedMs(writeStarted)
                    val runStarted = SystemClock.elapsedRealtimeNanos()
                    model.run(inputBuffers, outputBuffers)
                    val runMs = elapsedMs(runStarted)
                    val nativeRunMs = model.lastNativeInferenceDurationNanoseconds / 1_000_000.0
                    val readStarted = SystemClock.elapsedRealtimeNanos()
                    val output = outputBuffers[0].readFloat()
                    val readMs = elapsedMs(readStarted)
                    check(output.size == (CLASS_COUNT + 4) * candidateCount(INPUT_SIZE)) {
                        "Unexpected YOLO output size: ${output.size}"
                    }
                    val decodeStarted = SystemClock.elapsedRealtimeNanos()
                    val decoded = decoder.decodeProfiled(
                        YoloOutputTensor(intArrayOf(1, CLASS_COUNT + 4, candidateCount(INPUT_SIZE)), output),
                        transform(frame.width, frame.height, frame.rotationDegrees),
                    )
                    val decodeMs = elapsedMs(decodeStarted)
                    if (index >= WARMUP) {
                        samples += Sample(
                            preprocessMs, writeMs, runMs, readMs, decodeMs, nativeRunMs,
                            decoded.detections,
                        )
                    }
                    if (index < WARMUP || index >= WARMUP &&
                        ((index - WARMUP + 1) % 5 == 0 || index == WARMUP + MEASURED - 1)
                    ) {
                        val isWarmup = index < WARMUP
                        val completed = if (isWarmup) index + 1 else index - WARMUP + 1
                        TestLabProgress.report(
                            if (isWarmup) "Прогрев HTP" else "Измерение HTP",
                            "${profileIndex + 1}/${profileCount} · ${profile.id} · ${completed}/${if (isWarmup) WARMUP else MEASURED}",
                            profileIndex,
                            profileCount,
                            completed,
                            if (isWarmup) WARMUP else MEASURED,
                        )
                    }
                } finally {
                    frame.close()
                }
            }
            val thermalEnd = if (android.os.Build.VERSION.SDK_INT >= 29) power.currentThermalStatus else -1
            return Summary(
                profile, compileMs, samples, modelFile.length(), thermalStart, thermalEnd,
                activeSource.timingSummary(),
            )
        } finally {
            source?.close()
            inputBuffers.forEach { it.close() }
            outputBuffers.forEach { it.close() }
            model?.close()
            environment.close()
        }
    }

    private fun qnn(
        performance: CompiledModel.QualcommOptions.HtpPerformanceMode,
        optimization: CompiledModel.QualcommOptions.OptimizationLevel? = null,
        hmx: Boolean? = null,
        foldRelu: Boolean? = null,
        dlbc: Boolean? = null,
        dlbcWeights: Boolean? = null,
        priority: CompiledModel.QualcommOptions.GraphPriority? = null,
        vtcm: Int? = null,
        hvxThreads: Int? = null,
    ) = CompiledModel.QualcommOptions(
        htpPerformanceMode = performance,
        optimizationLevel = optimization,
        useConvHmx = hmx,
        useFoldRelu = foldRelu,
        htpDlbc = dlbc,
        htpDlbcWeights = dlbcWeights,
        graphPriority = priority,
        vtcmSize = vtcm,
        numHvxThreads = hvxThreads,
    )

    private fun formatSummary(summary: Summary, quality: Quality?): String {
        val samples = summary.samples
        fun p(selector: (Sample) -> Double, fraction: Double) =
            percentile(samples.map(selector), fraction)
        return "${summary.profile.id}{compileMs=${fmt(summary.compileMs)},bytes=${summary.fileBytes},thermal=${thermalName(summary.thermalStart)}->${thermalName(summary.thermalEnd)}," +
            "e2e[p50/p95/max]=${fmt(p({ it.preprocessMs + it.writeMs + it.runMs + it.readMs + it.decodeMs }, .50))}/" +
            "${fmt(p({ it.preprocessMs + it.writeMs + it.runMs + it.readMs + it.decodeMs }, .95))}/" +
            "${fmt(samples.maxOfOrNull { it.preprocessMs + it.writeMs + it.runMs + it.readMs + it.decodeMs } ?: 0.0)}," +
            "nativeRun[p50/p95]=${fmt(p({ it.nativeRunMs }, .50))}/${fmt(p({ it.nativeRunMs }, .95))}," +
            "htpCall[p50/p95]=${fmt(p({ it.runMs }, .50))}/${fmt(p({ it.runMs }, .95))}," +
            "preprocess[p50]=${fmt(p({ it.preprocessMs }, .50))},write[p50]=${fmt(p({ it.writeMs }, .50))}," +
            "read[p50]=${fmt(p({ it.readMs }, .50))},decode[p50]=${fmt(p({ it.decodeMs }, .50))},source=${summary.sourceTiming}," +
            "detections=${samples.sumOf { it.detections.size }}," +
            (quality?.let { "agreementPrecision=${fmt(it.precision * 100)}%,agreementRecall=${fmt(it.recall * 100)}%,meanConfidenceDelta=${fmt(it.meanConfidenceDelta)}" } ?: "quality=unavailable") + "}"
    }

    private fun qualityAgainstBaseline(
        baseline: List<List<Detection>>?,
        candidate: List<List<Detection>>,
    ): Quality? {
        if (baseline == null || baseline.size != candidate.size) return null
        var baselineCount = 0
        var candidateCount = 0
        var matched = 0
        var confidenceDelta = 0.0
        for (frameIndex in baseline.indices) {
            val expected = baseline[frameIndex]
            val actual = candidate[frameIndex]
            baselineCount += expected.size
            candidateCount += actual.size
            val used = BooleanArray(actual.size)
            for (reference in expected) {
                var bestIndex = -1
                var bestIou = 0.5
                for (index in actual.indices) {
                    if (used[index] || actual[index].classId != reference.classId) continue
                    val iou = iou(reference, actual[index])
                    if (iou >= bestIou) {
                        bestIou = iou
                        bestIndex = index
                    }
                }
                if (bestIndex >= 0) {
                    used[bestIndex] = true
                    matched++
                    confidenceDelta += kotlin.math.abs(reference.confidence - actual[bestIndex].confidence)
                }
            }
        }
        val recall = if (baselineCount == 0) 1.0 else matched.toDouble() / baselineCount
        val precision = if (candidateCount == 0) 1.0 else matched.toDouble() / candidateCount
        val meanConfidenceDelta = if (matched == 0) 0.0 else confidenceDelta / matched
        return Quality(precision, recall, meanConfidenceDelta)
    }

    private fun iou(a: Detection, b: Detection): Double {
        val left = maxOf(a.box.left, b.box.left)
        val top = maxOf(a.box.top, b.box.top)
        val right = minOf(a.box.right, b.box.right)
        val bottom = minOf(a.box.bottom, b.box.bottom)
        val intersection = maxOf(0f, right - left) * maxOf(0f, bottom - top)
        val areaA = (a.box.right - a.box.left) * (a.box.bottom - a.box.top)
        val areaB = (b.box.right - b.box.left) * (b.box.bottom - b.box.top)
        val union = areaA + areaB - intersection
        return if (union <= 0f) 0.0 else (intersection / union).toDouble()
    }

    private fun transform(width: Int, height: Int, rotationDegrees: Int): LetterboxTransform {
        val rotation = ((rotationDegrees % 360) + 360) % 360
        require(rotation == 0 || rotation == 90 || rotation == 180 || rotation == 270)
        val sourceWidth = if (rotation == 90 || rotation == 270) height else width
        val sourceHeight = if (rotation == 90 || rotation == 270) width else height
        val scale = minOf(INPUT_SIZE.toFloat() / sourceWidth, INPUT_SIZE.toFloat() / sourceHeight)
        val resizedWidth = (sourceWidth * scale).roundToInt().coerceIn(1, INPUT_SIZE)
        val resizedHeight = (sourceHeight * scale).roundToInt().coerceIn(1, INPUT_SIZE)
        return LetterboxTransform(
            sourceWidth, sourceHeight, INPUT_SIZE, INPUT_SIZE, resizedWidth, resizedHeight,
            resizedWidth.toFloat() / sourceWidth, resizedHeight.toFloat() / sourceHeight,
            (INPUT_SIZE - resizedWidth) / 2, (INPUT_SIZE - resizedHeight) / 2,
        )
    }

    private fun p95E2e(samples: List<Sample>): Double = percentile(
        samples.map { it.preprocessMs + it.writeMs + it.runMs + it.readMs + it.decodeMs }, .95,
    )

    private fun candidateCount(size: Int) = (size / 8) * (size / 8) +
        (size / 16) * (size / 16) + (size / 32) * (size / 32)

    private fun assetExists(context: Context, name: String): Boolean =
        runCatching { context.assets.open(name).close(); true }.getOrDefault(false)

    private fun percentile(values: List<Double>, fraction: Double): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sorted()
        return sorted[((sorted.size - 1) * fraction).roundToInt().coerceIn(0, sorted.lastIndex)]
    }

    private fun elapsedMs(startedNs: Long) =
        (SystemClock.elapsedRealtimeNanos() - startedNs) / 1_000_000.0

    private fun fmt(value: Double) = "%.2f".format(Locale.US, value)

    private fun thermalName(status: Int) = when (status) {
        0 -> "NONE"; 1 -> "LIGHT"; 2 -> "MODERATE"; 3 -> "SEVERE"
        4 -> "CRITICAL"; 5 -> "EMERGENCY"; 6 -> "SHUTDOWN"
        else -> "UNKNOWN($status)"
    }
}
