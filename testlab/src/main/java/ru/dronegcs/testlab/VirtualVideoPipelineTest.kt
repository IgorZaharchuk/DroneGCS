package ru.dronegcs.testlab

import android.content.Context
import android.os.Debug
import android.os.PowerManager
import android.os.SystemClock
import ru.dronegcs.ai.backend.litert.Yolo11nLiteRtDetector
import ru.dronegcs.ai.core.Detection
import ru.dronegcs.ai.core.InferenceResult
import ru.dronegcs.ai.core.PixelFormat
import ru.dronegcs.ai.yolo.NonMaximumSuppression
import kotlin.math.abs
import kotlin.math.ceil

internal object VirtualVideoPipelineTest {
    private const val FRAMES_PER_CASE = 24

    fun run(context: Context, shouldStop: () -> Boolean): TestOutcome {
        val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        if (power.currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE) {
            return TestOutcome(TestStatus.SKIP, "Thermal status is SEVERE or higher")
        }
        val source = try {
            VirtualVideoSource(context)
        } catch (error: Throwable) {
            return TestOutcome(TestStatus.SKIP, "Virtual video assets unavailable: ${error.message}")
        }
        source.use {
            val integrated = runManagedVirtualFrameCheck(context, source)
            val summaries = mutableListOf<String>()
            summaries += "managed FastRPC/DMA-BUF routes " + (if (integrated.first) "PASS" else "FAIL") + ": " + integrated.second
            var allDetections = 0
            var busDetections = 0
            var personDetections = 0
            val backendFailures = mutableListOf<String>()
            for (size in listOf(960, 1280)) {
                for (format in listOf(PixelFormat.YUV_420_888, PixelFormat.NV21)) {
                    val resultsByBackend = linkedMapOf<Boolean, MutableList<InferenceResult>>()
                    val wallTimesByBackend = linkedMapOf<Boolean, MutableList<Double>>()
                    val cpuTimesByBackend = mutableMapOf<Boolean, Long>()
                    var variantsCompleted = 0
                    for (repeatIndex in 0 until 3) {
                        val backendOrder = if ((repeatIndex + size / 320 + (if (format == PixelFormat.YUV_420_888) 0 else 1)) % 2 == 0) listOf(true, false) else listOf(false, true)
                        for (useVulkan in backendOrder) {
                            if (variantsCompleted > 0) SystemClock.sleep(1200)
                            if (shouldStop()) return TestOutcome(TestStatus.SKIP, "Stopped before size=$size format=$format repeat=$repeatIndex")
                            val perfStart = perfSnapshot(context)
                            val detector = Yolo11nLiteRtDetector(
                                context = context,
                                inputSize = size,
                                useVulkanPreprocessing = useVulkan,
                            )
                            val results = ArrayList<InferenceResult>(FRAMES_PER_CASE / 3)
                            val wallMs = ArrayList<Double>(FRAMES_PER_CASE / 3)
                            var cpuNs = 0L
                            try {
                                detector.initialize()
                                repeat(FRAMES_PER_CASE / 3) { frameIndex ->
                                    if (shouldStop()) throw InterruptedException("Stopped during size=$size format=$format")
                                    val frame = source.frame(repeatIndex * (FRAMES_PER_CASE / 3) + frameIndex, format)
                                    val cpuStart = Debug.threadCpuTimeNanos()
                                    val wallStart = SystemClock.elapsedRealtimeNanos()
                                    val prepared = try {
                                        detector.preprocess(frame) ?: throw IllegalStateException("No staging slot available at frame=$frameIndex")
                                    } catch (error: Throwable) {
                                        frame.close()
                                        throw error
                                    }
                                    val result = try {
                                        detector.detectPrepared(prepared)
                                    } finally {
                                        prepared.close()
                                        frame.close()
                                    }
                                    wallMs += (SystemClock.elapsedRealtimeNanos() - wallStart) / 1_000_000.0
                                    cpuNs += Debug.threadCpuTimeNanos() - cpuStart
                                    val expectedBackend = if (useVulkan) "Preprocess backend: Vulkan" else "Preprocess backend: NEON"
                                    if (result.diagnostics?.contains(expectedBackend) != true) {
                                        throw IllegalStateException("Expected $expectedBackend; diagnostics=${result.diagnostics}")
                                    }
                                    allDetections += result.detections.size
                                    busDetections += result.detections.count { it.classId == 5 }
                                    personDetections += result.detections.count { it.classId == 0 }
                                    results += result
                                }
                            } catch (error: Throwable) {
                                backendFailures += "size=$size format=$format backend=${if (useVulkan) "Vulkan" else "NEON"} repeat=$repeatIndex: ${error.javaClass.simpleName}: ${error.message}"
                            } finally {
                                detector.close()
                            }
                            resultsByBackend.getOrPut(useVulkan) { mutableListOf() }.addAll(results)
                            wallTimesByBackend.getOrPut(useVulkan) { mutableListOf() }.addAll(wallMs)
                            cpuTimesByBackend[useVulkan] = (cpuTimesByBackend[useVulkan] ?: 0L) + cpuNs
                            variantsCompleted++
                            val backend = if (useVulkan) "Vulkan" else "NEON"
                            summaries += "$size/$format/$backend repeat=$repeatIndex frames=${results.size} p50=${"%.2f".format(percentile(wallMs, 0.50))}ms p95=${"%.2f".format(percentile(wallMs, 0.95))}ms cpu/frame=${"%.2f".format(cpuNs / results.size.coerceAtLeast(1) / 1_000_000.0)}ms detections=${results.sumOf { it.detections.size }}; start{$perfStart}; end{${perfSnapshot(context)}}"
                        }
                    }
                    for (useVulkan in listOf(true, false)) {
                        val backend = if (useVulkan) "Vulkan" else "NEON"
                        val timings = wallTimesByBackend[useVulkan].orEmpty()
                        val frames = resultsByBackend[useVulkan].orEmpty().size
                        val cpuMs = (cpuTimesByBackend[useVulkan] ?: 0L) / 1_000_000.0
                        summaries += "$size/$format/$backend aggregate repeats=3 frames=$frames p50=${"%.2f".format(percentile(timings, 0.50))}ms p95=${"%.2f".format(percentile(timings, 0.95))}ms cpu/frame=${"%.2f".format(cpuMs / frames.coerceAtLeast(1))}ms"
                    }
                    val agreement = compare(resultsByBackend[true].orEmpty(), resultsByBackend[false].orEmpty())
                    if (agreement.second > 0 && agreement.first.toDouble() / agreement.second < 0.90) {
                        backendFailures += "Detection parity below 90% at size=$size format=$format; matched=${agreement.first}/${agreement.second}"
                    }
                    summaries += "$size/$format detectionParity=${agreement.first}/${agreement.second}"
                }
            }
            if (backendFailures.isNotEmpty()) return TestOutcome(TestStatus.FAIL, "Backend test failures after all variants completed: " + backendFailures.joinToString(" | ") + "; " + summaries.joinToString("; "))
            if (!integrated.first) return TestOutcome(TestStatus.FAIL, "Managed route qualification failed after remaining inference tests completed; " + summaries.joinToString("; "))
            if (allDetections == 0 || personDetections == 0 || busDetections == 0) {
                return TestOutcome(
                    TestStatus.FAIL,
                    "Expected real-object detections missing; total=$allDetections person=$personDetections bus=$busDetections; " + summaries.joinToString("; "),
                )
            }
            return TestOutcome(
                TestStatus.PASS,
                "source=1920x1080 photographic bus/person scenes; rounds=3; framesPerBackend=24; formats=YUV_420_888,NV21; profiles=960,1280; totalDetections=$allDetections person=$personDetections bus=$busDetections; " + summaries.joinToString("; "),
            )
        }
    }


    private fun runManagedVirtualFrameCheck(
        context: Context,
        source: VirtualVideoSource,
    ): Pair<Boolean, String> {
        val modelFile = modelFile(context, 960) ?: return false to "managed-virtual-video-buffer-routes: 960 model asset missing"

        val frame = try {
            source.frame(0, PixelFormat.YUV_420_888)
        } catch (error: Throwable) {
            return false to "managed-virtual-video-buffer-routes: source frame failed: ${error.message}"
        }
        frame.use {
            val reports = mutableListOf<String>()
            for (useVulkan in listOf(true, false)) {
                val tensor = FloatArray(3 * 960 * 960)
                val preprocessor = ru.dronegcs.ai.preprocess.YuvLetterboxPreprocessor(
                    preferVulkan = useVulkan,
                )
                try {
                    preprocessor.process(frame, 960, 960, tensor)
                } catch (error: Throwable) {
                    return false to "managed-virtual-video-buffer-routes: preprocessing failed: ${error.message}"
                }
                val expected = if (useVulkan) "Vulkan" else "NEON"
                if (preprocessor.lastBackend != expected) {
                    return false to "managed-virtual-video-buffer-routes: expected $expected, got ${preprocessor.lastBackend}"
                }
                val report = ru.dronegcs.ai.preprocess.VulkanYuvPreprocessor.managedTensorBufferInferenceInfo(
                    modelFile.absolutePath,
                    context.applicationInfo.nativeLibraryDir,
                    960,
                    tensor,
                )
                reports += "$expected: $report"
                if (!report.startsWith("PASS | ") || !report.contains("inputSource=virtual-video")) {
                    return false to "managed-virtual-video-buffer-routes failed: " + reports.joinToString("; ")
                }
            }
            val y=frame.planes[0];val u=frame.planes[1];val v=frame.planes[2]
            var fastRpcRoutesPassed = 0
            var managedRouteRuns = 0
            for (inputSize in listOf(960,1280)) {
                val profileModelFile = modelFile(context, inputSize)
                    ?: return false to "managed-virtual-video-buffer-routes: $inputSize model asset missing"
                for (inputBufferType in listOf("FastRPC","DmaBuf")) {
                    val vulkanChecksums = mutableListOf<Double>()
                    val vulkanHashes = mutableListOf<String>()
                    val outputChecksums = mutableListOf<Double>()
                    val failures = mutableListOf<String>()
                    var routesPassed = 0
                    for ((route,name) in listOf(1 to "Vulkan-memcpy",3 to "Vulkan-NEON-copy")) {
                        if (managedRouteRuns++ > 0) SystemClock.sleep(1200)
                        val perfStart = perfSnapshot(context)
                        val routeReport=ru.dronegcs.ai.preprocess.VulkanYuvPreprocessor.managedVulkanYuv420BufferInferenceInfo(
                            profileModelFile.absolutePath,context.applicationInfo.nativeLibraryDir,inputSize,route,inputBufferType,
                            y.buffer,y.buffer.position(),y.buffer.limit(),y.rowStride,y.pixelStride,
                            u.buffer,u.buffer.position(),u.buffer.limit(),u.rowStride,u.pixelStride,
                            v.buffer,v.buffer.position(),v.buffer.limit(),v.rowStride,v.pixelStride,
                            frame.width,frame.height,frame.rotationDegrees,114f/255f)
                        reports += "$name-$inputBufferType-$inputSize: $routeReport; start{$perfStart}; end{${perfSnapshot(context)}}"
                        if (routeReport.startsWith("UNSUPPORTED | ")) continue
                        val expected=if(route==1)"virtual-yuv420-vulkan-A-memcpy" else "virtual-yuv420-vulkan-E-neon-copy"
                        if(!routeReport.startsWith("PASS | ")||!routeReport.contains("inputSource=$expected")||
                            !routeReport.contains("inputType=$inputBufferType")) {
                            failures += "$name-$inputBufferType-$inputSize failed"
                            continue
                        }
                        routesPassed++
                        if (inputBufferType == "FastRPC") fastRpcRoutesPassed++
                        Regex("""inputChecksum=([0-9.]+)""").find(routeReport)?.groupValues?.get(1)?.toDoubleOrNull()
                            ?.let { vulkanChecksums += it } ?: failures.add("$name-$inputSize missing input checksum")
                        Regex("""inputHash=(\d+:\d+)""").find(routeReport)?.groupValues?.get(1)
                            ?.let { vulkanHashes += it } ?: failures.add("$name-$inputSize missing input hash")
                        Regex("""checksum=([0-9.]+)""").find(routeReport)?.groupValues?.get(1)?.toDoubleOrNull()
                            ?.let { outputChecksums += it } ?: failures.add("$name-$inputSize missing output checksum")
                    }
                    if(vulkanChecksums.size==2&&(vulkanChecksums.maxOrNull()!!-vulkanChecksums.minOrNull()!!>0.00001||vulkanHashes.distinct().size!=1))
                        failures += "Vulkan memcpy/NEON-copy input parity mismatch for $inputBufferType-$inputSize"
                    if (managedRouteRuns++ > 0) SystemClock.sleep(1200)
                    val perfStart = perfSnapshot(context)
                    val directReport=ru.dronegcs.ai.preprocess.VulkanYuvPreprocessor.managedYuv420BufferInferenceInfo(
                        profileModelFile.absolutePath,context.applicationInfo.nativeLibraryDir,inputSize,inputBufferType,
                        y.buffer,y.buffer.position(),y.buffer.limit(),y.rowStride,y.pixelStride,
                        u.buffer,u.buffer.position(),u.buffer.limit(),u.rowStride,u.pixelStride,
                        v.buffer,v.buffer.position(),v.buffer.limit(),v.rowStride,v.pixelStride,
                        frame.width,frame.height,frame.rotationDegrees,114f/255f)
                    reports += "NEON-direct-$inputBufferType-$inputSize: $directReport; start{$perfStart}; end{${perfSnapshot(context)}}"
                    if (directReport.startsWith("PASS | ") &&
                        directReport.contains("inputSource=virtual-yuv420-neon-direct") &&
                        directReport.contains("inputType=$inputBufferType")) {
                        routesPassed++
                        if (inputBufferType == "FastRPC") fastRpcRoutesPassed++
                        Regex("""checksum=([0-9.]+)""").find(directReport)?.groupValues?.get(1)?.toDoubleOrNull()
                            ?.let { outputChecksums += it } ?: failures.add("NEON-direct-$inputSize missing output checksum")
                    } else if (!directReport.startsWith("UNSUPPORTED | ")) {
                        failures += "NEON-direct-$inputBufferType-$inputSize failed"
                    }
                    if (outputChecksums.size >= 2 && outputChecksums.maxOrNull()!!-outputChecksums.minOrNull()!!>0.001)
                        failures += "HTP output checksum mismatch for $inputBufferType-$inputSize"
                    if (inputBufferType == "FastRPC" && routesPassed != 3)
                        failures += "FastRPC routes incomplete for inputSize=$inputSize; passed=$routesPassed/3"
                    if (failures.isNotEmpty()) reports += "profileFailures=$failures"
                    else reports += "routeSummary=$inputBufferType-$inputSize passed=$routesPassed/3"
                }
            }
            if (fastRpcRoutesPassed != 6) {
                reports += "profileFailures=FastRPC route coverage incomplete; passed=$fastRpcRoutesPassed/6"
            }
            val failed = reports.any { it.contains("profileFailures=") }
            return !failed to "managed-virtual-video-buffer-routes=" + (if (failed) "PARTIAL_FAIL" else "PASS") + "; source=1920x1080 YUV420; " +
                "inputTypes=FastRPC,DmaBuf; preprocess=Vulkan-memcpy+Vulkan-NEON-copy+NEON-direct; targets=960/1280 FP32; " + reports.joinToString("; ")
        }
    }


    private fun perfSnapshot(context: Context): String {
        val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val thermal = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) power.currentThermalStatus else -1
        val frequencies = listOf(0, 3, 6, 7).joinToString(",") { cpu ->
            val root = "/sys/devices/system/cpu/cpu$cpu/cpufreq/"
            val current = runCatching { java.io.File(root + "scaling_cur_freq").readText().trim() }.getOrDefault("na")
            val maximum = runCatching { java.io.File(root + "cpuinfo_max_freq").readText().trim() }.getOrDefault("na")
            "$cpu:$current/$maximum"
        }
        return "thermal=$thermal;cpuFreqKHz(cur/max)=$frequencies"
    }

    private fun modelFile(context: Context, inputSize: Int): java.io.File? {
        require(inputSize == 960 || inputSize == 1280)
        val name = "yolo11n-$inputSize.tflite"
        val file = java.io.File(context.cacheDir, name)
        if (file.isFile && file.length() > 0L) return file
        return try {
            context.assets.open(name).use { input ->
                file.outputStream().use { output -> input.copyTo(output) }
            }
            file.takeIf { it.isFile && it.length() > 0L }
        } catch (_: Throwable) {
            null
        }
    }

    private fun compare(first: List<InferenceResult>, second: List<InferenceResult>): Pair<Int, Int> {
        var matched = 0
        var total = 0
        for (index in 0 until minOf(first.size, second.size)) {
            val a = first[index].detections
            val b = second[index].detections.toMutableList()
            total += maxOf(a.size, b.size)
            for (detection in a) {
                val candidate = b.indices
                    .filter { b[it].classId == detection.classId }
                    .maxByOrNull { NonMaximumSuppression.intersectionOverUnion(detection, b[it]) }
                if (candidate != null) {
                    val other = b[candidate]
                    val iou = NonMaximumSuppression.intersectionOverUnion(detection, other)
                    if (iou >= 0.85f && abs(detection.confidence - other.confidence) <= 0.12f) {
                        matched++
                        b.removeAt(candidate)
                    }
                }
            }
        }
        return matched to total
    }

    private fun percentile(values: List<Double>, percentile: Double): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sorted()
        val index = (ceil(percentile * sorted.size).toInt() - 1).coerceIn(0, sorted.lastIndex)
        return sorted[index]
    }
}
