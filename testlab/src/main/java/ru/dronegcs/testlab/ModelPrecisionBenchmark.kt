package ru.dronegcs.testlab

import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import com.google.ai.edge.litert.TensorBuffer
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
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Compares FP32, W8A16, and W8A32 YOLO11n models at 960 and 1280 on the
 * same held-out Testvideo segment. Every model runs in a fresh NPU-only session.
 *
 * Static INT8 and FP16 are excluded: this matrix is limited to the requested
 * FP32/W8A16/W8A32 LiteRT profiles. W8A16 and W8A32 compile/delegate support on
 * the device is measured independently; export success is not a runtime pass.
 */
internal object ModelPrecisionBenchmark {
    private const val TAG = "ModelPrecisionBenchmark"
    private const val WARMUP = 30
    private const val MEASURED = 300
    private const val CLASS_COUNT = 80
    private const val PAD = 114f / 255f
    private const val EVALUATION_START_US = 20_000_000L
    private const val QUALITY_GATE = 0.99

    private data class Profile(
        val id: String,
        val size: Int,
        val precision: String,
        val asset: String,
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

    private data class Quality(
        val precision: Double,
        val recall: Double,
        val meanConfidenceDelta: Double,
        val personPrecision: Double,
        val personRecall: Double,
        val carPrecision: Double,
        val carRecall: Double,
    ) {
        fun meetsGate(threshold: Double) =
            precision >= threshold && recall >= threshold &&
                personPrecision >= threshold && personRecall >= threshold &&
                carPrecision >= threshold && carRecall >= threshold
    }

    private data class Summary(
        val profile: Profile,
        val compileMs: Double,
        val fileBytes: Long,
        val thermalStart: Int,
        val thermalEnd: Int,
        val samples: List<Sample>,
        val sourceTiming: String,
    )

    // Each quantized profile follows its same-resolution FP32 control.
    // 640 is deliberately excluded: it does not meet the required accuracy.
    private val profiles = listOf(
        Profile("fp32-960", 960, "FP32", "yolo11n-960.tflite"),
        Profile("w8a16-960", 960, "W8A16", "yolo11n-960-w8a16.tflite"),
        Profile("w8a32-960", 960, "W8A32", "yolo11n-960-w8a32.tflite"),
        Profile("w16a32-960", 960, "W16A32", "yolo11n-960-w16a32.tflite"),
        Profile("fp32-1280", 1280, "FP32", "yolo11n-1280.tflite"),
        Profile("w8a16-1280", 1280, "W8A16", "yolo11n-1280-w8a16.tflite"),
        Profile("w8a32-1280", 1280, "W8A32", "yolo11n-1280-w8a32.tflite"),
        Profile("w16a32-1280", 1280, "W16A32", "yolo11n-1280-w16a32.tflite"),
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

    fun run(context: Context, shouldStop: () -> Boolean): TestOutcome {
        if (!VulkanYuvPreprocessor.deviceInfo().startsWith("READY | ")) {
            return TestOutcome(
                TestStatus.SKIP,
                "Vulkan unavailable; precision benchmark requires the existing Vulkan YUV preprocessor",
            )
        }

        val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val thermalBefore = thermalStatus(power)
        val summaries = mutableListOf<Summary>()
        val reportLines = mutableListOf<String>()
        val baselineBySize = mutableMapOf<Int, List<List<Detection>>>()
        val qualityByProfile = mutableMapOf<String, Quality?>()

        TestLabProgress.report("Подготовка матрицы", "Профилей: ${profiles.size}", 0, profiles.size)
        for ((profileIndex, profile) in profiles.withIndex()) {
            if (shouldStop()) break
            TestLabProgress.report(
                "Подготовка профиля",
                "${profileIndex + 1}/${profiles.size} · ${profile.id}",
                profileIndex,
                profiles.size,
            )
            val summary = try {
                runProfile(context, profile, profileIndex, profiles.size, shouldStop)
            } catch (error: Throwable) {
                Log.e(TAG, "Profile ${profile.id} failed; full LiteRT/QNN exception follows", error)
                val qnnIrDir = File(context.filesDir, "qnn-ir-diagnostics/${profile.id}")
                val qnnIrFiles = qnnIrDir.walkTopDown().filter { it.isFile }
                    .joinToString(",") { "${it.name}:${it.length()}B" }
                reportLines += describeFailure(profile.id, error) +
                    ";qnnLogLevel=DEBUG;qnnIrDir=${qnnIrDir.absolutePath};qnnIrFiles=${qnnIrFiles.ifBlank { "none" }}"
                continue
            }
            if (summary == null) {
                reportLines += "${profile.id}=STOPPED"
                break
            }
            summaries += summary
            TestLabProgress.report(
                "Сравнение качества",
                "${profileIndex + 1}/${profiles.size} · ${profile.id}",
                profileIndex + 1,
                profiles.size,
            )
            val detections = summary.samples.map { it.detections }
            if (profile.precision == "FP32") {
                baselineBySize[profile.size] = detections
            }

            val sameSizeQuality = if (profile.precision == "FP32") {
                Quality(1.0, 1.0, 0.0, 1.0, 1.0, 1.0, 1.0)
            } else {
                qualityAgainstBaseline(baselineBySize[profile.size], detections)
            }
            qualityByProfile[profile.id] = sameSizeQuality
            val qualityPass = profile.precision == "FP32" ||
                sameSizeQuality?.meetsGate(QUALITY_GATE) == true
            reportLines += formatSummary(summary, sameSizeQuality) +
                ";qualityGate=${if (qualityPass) "PASS" else "FAIL_OR_UNAVAILABLE"}"
            TestLabProgress.report(
                "Профиль завершён",
                "${profileIndex + 1}/${profiles.size} · ${profile.id}",
                profileIndex + 1,
                profiles.size,
            )
        }

        TestLabProgress.report("Формирование отчёта", "Расчёт итогового допуска и победителя", profiles.size, profiles.size)
        val thermalAfter = thermalStatus(power)
        val eligible = summaries.filter { summary ->
            summary.thermalStart in 0..2 &&
                summary.thermalEnd in 0..2 &&
                (summary.profile.precision == "FP32" ||
                    qualityByProfile[summary.profile.id]?.meetsGate(QUALITY_GATE) == true)
        }
        val winner = eligible.minByOrNull { e2ePercentile(it.samples, 0.95) }

        val report = buildString {
            append("benchmark=TestLab-model-resolution-matrix; device=${Build.MANUFACTURER} ${Build.MODEL}; ")
            append("model=YOLO11n-COCO; precision=FP32,W8A16,W8A32,W16A32; profiles=960,1280; ")
            append("warmup=$WARMUP; measured=$MEASURED; ")
            append("calibration=Testvideo-0.5..18.0s-64frames; evaluation=Testvideo-20..30s-held-out; ")
            append("input=NV21-to-Vulkan-CHW-FP32; externalModelIO=FP32; transport=LiteRT-TensorBuffer-writeFloat-not-production-FastRPC-one-copy; ")
            append("backend=Qualcomm-HTP-NPU-only; cpuFallback=disabled; ")
            append("qualityGate=overall+person+car precision/recall>=99% vs same-resolution FP32; cross-resolution-comparison=excluded; thermal<SEVERE; ")
            append("thermalBefore=${thermalName(thermalBefore)}; thermalAfter=${thermalName(thermalAfter)}; ")
            append("bestEligibleByE2Ep95=${winner?.profile?.id ?: "none"}(${winner?.let { fmt(e2ePercentile(it.samples, 0.95)) } ?: "n/a"}ms); ")
            append("w16a16=NOT_EXPORTED_BY_ULTRALYTICS_LITERT_PATH; w16a32=FP16-weight-only/FP32-activation; ")
            val precisionManifest = runCatching {
                context.assets.open("model_precision_manifest.json").bufferedReader().use { it.readText() }
                    .replace("\n", "").replace("\r", "")
            }.getOrNull()
            append("modelTensorManifest=${precisionManifest ?: "unavailable"}; ")
            append("quantizedCompileDiagnostics=QNN-logLevel-DEBUG+IR-JSON; ")
            append(reportLines.joinToString(" || "))
            append("; qualityMetric=agreement-vs-FP32-proxy-not-ground-truth-mAP")
        }

        return when {
            summaries.isEmpty() -> TestOutcome(TestStatus.FAIL, report)
            shouldStop() -> TestOutcome(TestStatus.SKIP, report)
            else -> TestOutcome(TestStatus.PASS, report)
        }
    }

    private fun runProfile(
        context: Context,
        profile: Profile,
        profileIndex: Int,
        profileCount: Int,
        shouldStop: () -> Boolean,
    ): Summary? {
        val modelFile = File(context.cacheDir, "testlab-${profile.asset}")
        if (!modelFile.isFile || modelFile.length() == 0L) {
            context.assets.open(profile.asset).use { input ->
                modelFile.outputStream().use { output -> input.copyTo(output) }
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
        var inputBuffers: List<TensorBuffer> = emptyList()
        var outputBuffers: List<TensorBuffer> = emptyList()
        try {
            val qnnIrDir = if (profile.precision == "FP32") null else {
                File(context.filesDir, "qnn-ir-diagnostics/${profile.id}").apply {
                    deleteRecursively()
                    mkdirs()
                }
            }
            val options = CompiledModel.Options(Accelerator.NPU).apply {
                disableAutoFallbackToCpu()
                qualcommOptions = CompiledModel.QualcommOptions(
                    logLevel = if (profile.precision == "FP32") {
                        CompiledModel.QualcommOptions.LogLevel.INFO
                    } else {
                        CompiledModel.QualcommOptions.LogLevel.DEBUG
                    },
                    irJsonDir = qnnIrDir?.absolutePath,
                )
            }
            val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            val thermalStart = thermalStatus(power)
            TestLabProgress.report(
                "Компиляция HTP",
                "${profileIndex + 1}/${profileCount} · ${profile.id} · ожидание CompiledModel.create",
                profileIndex,
                profileCount,
            )
            val compileStarted = SystemClock.elapsedRealtimeNanos()
            model = try {
                CompiledModel.create(modelFile.absolutePath, options, environment)
            } catch (error: Throwable) {
                throw IllegalStateException(
                    "QNN_COMPILE_FAILED; stage=CompiledModel.create; asset=${profile.asset}; " +
                        "precision=${profile.precision}; input=${profile.size}x${profile.size}; " +
                        "modelBytes=${modelFile.length()}; qnnIrDir=${qnnIrDir?.absolutePath ?: "disabled"}",
                    error,
                )
            }
            val compileMs = elapsedMs(compileStarted)
            TestLabProgress.report(
                "Создание буферов",
                "${profileIndex + 1}/${profileCount} · ${profile.id} · compile=${fmt(compileMs)} ms",
                profileIndex,
                profileCount,
            )
            inputBuffers = model.createInputBuffers()
            outputBuffers = model.createOutputBuffers()
            check(inputBuffers.size == 1 && outputBuffers.size == 1) {
                "Expected one model input/output; got ${inputBuffers.size}/${outputBuffers.size}"
            }

            val activeSource = VirtualVideoSource(context, startPositionUs = EVALUATION_START_US)
            source = activeSource
            val inputElements = 3 * profile.size * profile.size
            val tensor = FloatArray(inputElements)
            val nv21 = ByteArray(activeSource.sourceWidth * activeSource.sourceHeight * 3 / 2)
            val samples = ArrayList<Sample>(MEASURED)

            TestLabProgress.report(
                "Прогрев",
                "${profileIndex + 1}/${profileCount} · ${profile.id} · 0/${WARMUP}",
                profileIndex,
                profileCount,
                0,
                WARMUP,
            )
            for (index in 0 until WARMUP + MEASURED) {
                if (shouldStop()) return null
                if (index == WARMUP) activeSource.resetTimingStats()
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
                    check(
                        VulkanYuvPreprocessor.processNv21(
                            nv21,
                            0,
                            nv21.size,
                            plane.rowStride,
                            frame.width,
                            frame.height,
                            frame.rotationDegrees,
                            tensor,
                            profile.size,
                            profile.size,
                            PAD,
                        )
                    ) { "Vulkan preprocessing failed for ${profile.id}" }
                    val preprocessMs = elapsedMs(preprocessStarted)

                    val writeStarted = SystemClock.elapsedRealtimeNanos()
                    inputBuffers[0].writeFloat(tensor)
                    val writeMs = elapsedMs(writeStarted)

                    val runStarted = SystemClock.elapsedRealtimeNanos()
                    model.run(inputBuffers, outputBuffers)
                    val runMs = elapsedMs(runStarted)
                    val nativeRunMs = model.lastNativeInferenceDurationNanoseconds
                        .coerceAtLeast(0L) / 1_000_000.0

                    val readStarted = SystemClock.elapsedRealtimeNanos()
                    val output = outputBuffers[0].readFloat()
                    val readMs = elapsedMs(readStarted)
                    val expectedOutput = (CLASS_COUNT + 4) * candidateCount(profile.size)
                    check(output.size == expectedOutput) {
                        "Unexpected ${profile.id} output size: ${output.size}, expected $expectedOutput"
                    }

                    val decodeStarted = SystemClock.elapsedRealtimeNanos()
                    val decoded = decoder.decodeProfiled(
                        YoloOutputTensor(
                            intArrayOf(1, CLASS_COUNT + 4, candidateCount(profile.size)),
                            output,
                        ),
                        transform(frame.width, frame.height, frame.rotationDegrees, profile.size),
                    )
                    val decodeMs = elapsedMs(decodeStarted)

                    if (index >= WARMUP) {
                        samples += Sample(
                            preprocessMs,
                            writeMs,
                            runMs,
                            readMs,
                            decodeMs,
                            nativeRunMs,
                            decoded.detections,
                        )
                    }
                    if (index == WARMUP - 1 || index >= WARMUP && ((index - WARMUP + 1) % 5 == 0 || index == WARMUP + MEASURED - 1)) {
                        val isWarmup = index < WARMUP
                        val completed = if (isWarmup) index + 1 else index - WARMUP + 1
                        TestLabProgress.report(
                            if (isWarmup) "Прогрев" else "Измерение",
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

            return Summary(
                profile = profile,
                compileMs = compileMs,
                fileBytes = modelFile.length(),
                thermalStart = thermalStart,
                thermalEnd = thermalStatus(power),
                samples = samples,
                sourceTiming = activeSource.timingSummary(),
            )
        } finally {
            source?.close()
            inputBuffers.forEach { it.close() }
            outputBuffers.forEach { it.close() }
            model?.close()
            environment.close()
        }
    }

    private fun describeFailure(profileId: String, error: Throwable): String {
        val causes = generateSequence(error) { it.cause }
            .take(12)
            .mapIndexed { index, cause ->
                "cause[$index]=${cause.javaClass.name}: ${cause.message}"
            }
            .joinToString(" <- ")
        val stack = error.stackTraceToString().take(12_000)
        return buildString {
            append("$profileId=UNSUPPORTED(${error.javaClass.name}: ${error.message})")
            append("; $causes")
            append("; stacktrace<<")
            append(stack)
            append(">>")
        }
    }
    private fun formatSummary(
        summary: Summary,
        sameSizeQuality: Quality?,
    ): String {
        val samples = summary.samples
        fun p(selector: (Sample) -> Double, fraction: Double) =
            percentile(samples.map(selector), fraction)
        val e2e: (Sample) -> Double = {
            it.preprocessMs + it.writeMs + it.runMs + it.readMs + it.decodeMs
        }
        return "${summary.profile.id}{precision=${summary.profile.precision},size=${summary.profile.size},bytes=${summary.fileBytes},compileMs=${fmt(summary.compileMs)},thermal=${thermalName(summary.thermalStart)}->${thermalName(summary.thermalEnd)}," +
            "e2e[p50/p95/max]=${fmt(p(e2e, .50))}/${fmt(p(e2e, .95))}/${fmt(samples.maxOfOrNull(e2e) ?: 0.0)}," +
            "nativeRun[p50/p95]=${fmt(p({ it.nativeRunMs }, .50))}/${fmt(p({ it.nativeRunMs }, .95))}," +
            "htpCall[p50/p95]=${fmt(p({ it.runMs }, .50))}/${fmt(p({ it.runMs }, .95))}," +
            "preprocess[p50]=${fmt(p({ it.preprocessMs }, .50))},write[p50]=${fmt(p({ it.writeMs }, .50))}," +
            "read[p50]=${fmt(p({ it.readMs }, .50))},decode[p50]=${fmt(p({ it.decodeMs }, .50))},source=${summary.sourceTiming}," +
            "detections=${samples.sumOf { it.detections.size }},person=${samples.sumOf { sample -> sample.detections.count { it.classId == 0 } }},car=${samples.sumOf { sample -> sample.detections.count { it.classId == 2 } }}," +
            (sameSizeQuality?.let {
                "sameSizeAgreementPrecision=${fmt(it.precision * 100)}%,sameSizeAgreementRecall=${fmt(it.recall * 100)}%,personP/R=${fmt(it.personPrecision * 100)}/${fmt(it.personRecall * 100)}%,carP/R=${fmt(it.carPrecision * 100)}/${fmt(it.carRecall * 100)}%,meanConfidenceDelta=${fmt(it.meanConfidenceDelta)},"
            } ?: "sameSizeAgreement=unavailable,") + "}"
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
        val expectedByClass = IntArray(CLASS_COUNT)
        val candidateByClass = IntArray(CLASS_COUNT)
        val matchedByClass = IntArray(CLASS_COUNT)
        for (frameIndex in baseline.indices) {
            val expected = baseline[frameIndex]
            val actual = candidate[frameIndex]
            baselineCount += expected.size
            candidateCount += actual.size
            expected.forEach { if (it.classId in 0 until CLASS_COUNT) expectedByClass[it.classId]++ }
            actual.forEach { if (it.classId in 0 until CLASS_COUNT) candidateByClass[it.classId]++ }
            val used = BooleanArray(actual.size)
            for (reference in expected) {
                var bestIndex = -1
                var bestIou = 0.5
                for (index in actual.indices) {
                    if (used[index] || actual[index].classId != reference.classId) continue
                    val overlap = iou(reference, actual[index])
                    if (overlap >= bestIou) {
                        bestIou = overlap
                        bestIndex = index
                    }
                }
                if (bestIndex >= 0) {
                    used[bestIndex] = true
                    matched++
                    if (reference.classId in 0 until CLASS_COUNT) matchedByClass[reference.classId]++
                    confidenceDelta += kotlin.math.abs(
                        reference.confidence - actual[bestIndex].confidence
                    )
                }
            }
        }
        fun classPrecision(classId: Int) = if (candidateByClass[classId] == 0) 1.0
            else matchedByClass[classId].toDouble() / candidateByClass[classId]
        fun classRecall(classId: Int) = if (expectedByClass[classId] == 0) 1.0
            else matchedByClass[classId].toDouble() / expectedByClass[classId]
        val recall = if (baselineCount == 0) 1.0 else matched.toDouble() / baselineCount
        val precision = if (candidateCount == 0) 1.0 else matched.toDouble() / candidateCount
        val confidence = if (matched == 0) 0.0 else confidenceDelta / matched
        return Quality(
            precision, recall, confidence,
            classPrecision(0), classRecall(0), classPrecision(2), classRecall(2),
        )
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

    private fun transform(
        width: Int,
        height: Int,
        rotationDegrees: Int,
        inputSize: Int,
    ): LetterboxTransform {
        val rotation = ((rotationDegrees % 360) + 360) % 360
        require(rotation == 0 || rotation == 90 || rotation == 180 || rotation == 270)
        val sourceWidth = if (rotation == 90 || rotation == 270) height else width
        val sourceHeight = if (rotation == 90 || rotation == 270) width else height
        val scale = minOf(inputSize.toFloat() / sourceWidth, inputSize.toFloat() / sourceHeight)
        val resizedWidth = (sourceWidth * scale).roundToInt().coerceIn(1, inputSize)
        val resizedHeight = (sourceHeight * scale).roundToInt().coerceIn(1, inputSize)
        return LetterboxTransform(
            sourceWidth,
            sourceHeight,
            inputSize,
            inputSize,
            resizedWidth,
            resizedHeight,
            resizedWidth.toFloat() / sourceWidth,
            resizedHeight.toFloat() / sourceHeight,
            (inputSize - resizedWidth) / 2,
            (inputSize - resizedHeight) / 2,
        )
    }

    private fun candidateCount(size: Int) =
        (size / 8) * (size / 8) + (size / 16) * (size / 16) + (size / 32) * (size / 32)

    private fun e2ePercentile(samples: List<Sample>, fraction: Double) = percentile(
        samples.map {
            it.preprocessMs + it.writeMs + it.runMs + it.readMs + it.decodeMs
        },
        fraction,
    )

    private fun percentile(values: List<Double>, fraction: Double): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sorted()
        return sorted[((sorted.size - 1) * fraction).roundToInt().coerceIn(0, sorted.lastIndex)]
    }

    private fun elapsedMs(startedNs: Long) =
        (SystemClock.elapsedRealtimeNanos() - startedNs) / 1_000_000.0

    private fun thermalStatus(power: PowerManager) =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) power.currentThermalStatus else -1

    private fun thermalName(status: Int) = when (status) {
        0 -> "NONE"
        1 -> "LIGHT"
        2 -> "MODERATE"
        3 -> "SEVERE"
        4 -> "CRITICAL"
        5 -> "EMERGENCY"
        6 -> "SHUTDOWN"
        else -> "UNKNOWN($status)"
    }

    private fun fmt(value: Double) = "%.2f".format(Locale.US, value)
}
