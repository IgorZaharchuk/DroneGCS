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
            val integrated = runManagedFastRpcVirtualFrameCheck(context, source)
            if (!integrated.first) return TestOutcome(TestStatus.FAIL, integrated.second)
            val summaries = mutableListOf<String>()
            summaries += integrated.second
            var allDetections = 0
            var busDetections = 0
            var personDetections = 0
            for (size in listOf(960, 1280)) {
                for (format in listOf(PixelFormat.YUV_420_888, PixelFormat.NV21)) {
                    val resultsByBackend = linkedMapOf<Boolean, List<InferenceResult>>()
                    for (useVulkan in listOf(true, false)) {
                        if (shouldStop()) return TestOutcome(TestStatus.SKIP, "Stopped before size=$size format=$format")
                        val detector = Yolo11nLiteRtDetector(
                            context = context,
                            inputSize = size,
                            useVulkanPreprocessing = useVulkan,
                        )
                        val results = ArrayList<InferenceResult>(FRAMES_PER_CASE)
                        val wallMs = ArrayList<Double>(FRAMES_PER_CASE)
                        var cpuNs = 0L
                        try {
                            detector.initialize()
                            repeat(FRAMES_PER_CASE) { frameIndex ->
                                if (shouldStop()) return TestOutcome(TestStatus.SKIP, "Stopped during size=$size format=$format")
                                val frame = source.frame(frameIndex, format)
                                val cpuStart = Debug.threadCpuTimeNanos()
                                val wallStart = SystemClock.elapsedRealtimeNanos()
                                val prepared = try {
                                    detector.preprocess(frame) ?: run {
                                        frame.close()
                                        return TestOutcome(TestStatus.FAIL, "No staging slot available at frame=$frameIndex")
                                    }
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
                                    return TestOutcome(
                                        TestStatus.FAIL,
                                        "Expected ${if (useVulkan) "Vulkan" else "NEON"} at $size/$format; diagnostics=${result.diagnostics}",
                                    )
                                }
                                allDetections += result.detections.size
                                busDetections += result.detections.count { it.classId == 5 }
                                personDetections += result.detections.count { it.classId == 0 }
                                results += result
                            }
                        } catch (error: Throwable) {
                            return TestOutcome(TestStatus.FAIL, "YOLO11n HTP failed at size=$size format=$format backend=${if (useVulkan) "Vulkan" else "NEON"}: ${error.javaClass.simpleName}: ${error.message}")
                        } finally {
                            detector.close()
                        }
                        val backend = if (useVulkan) "Vulkan" else "NEON"
                        summaries += "$size/$format/$backend frames=${results.size} p50=${"%.2f".format(percentile(wallMs, 0.50))}ms p95=${"%.2f".format(percentile(wallMs, 0.95))}ms cpu/frame=${"%.2f".format(cpuNs / results.size.coerceAtLeast(1) / 1_000_000.0)}ms detections=${results.sumOf { it.detections.size }}"
                        resultsByBackend[useVulkan] = results
                    }
                    val agreement = compare(resultsByBackend[true].orEmpty(), resultsByBackend[false].orEmpty())
                    if (agreement.second > 0 && agreement.first.toDouble() / agreement.second < 0.90) {
                        return TestOutcome(TestStatus.FAIL, "Detection parity below 90% at size=$size format=$format; matched=${agreement.first}/${agreement.second}")
                    }
                    summaries += "$size/$format detectionParity=${agreement.first}/${agreement.second}"
                }
            }
            if (allDetections == 0 || personDetections == 0 || busDetections == 0) {
                return TestOutcome(
                    TestStatus.FAIL,
                    "Expected real-object detections missing; total=$allDetections person=$personDetections bus=$busDetections; " + summaries.joinToString("; "),
                )
            }
            return TestOutcome(
                TestStatus.PASS,
                "source=1920x1080 photographic bus/person scenes; framesPerBackend=12; formats=YUV_420_888,NV21; profiles=960,1280; totalDetections=$allDetections person=$personDetections bus=$busDetections; " + summaries.joinToString("; "),
            )
        }
    }


    private fun runManagedFastRpcVirtualFrameCheck(
        context: Context,
        source: VirtualVideoSource,
    ): Pair<Boolean, String> {
        val modelFile = java.io.File(context.cacheDir, "yolo11n-960.tflite")
        if (!modelFile.isFile || modelFile.length() == 0L) {
            try {
                context.assets.open("yolo11n-960.tflite").use { input ->
                    modelFile.outputStream().use { output -> input.copyTo(output) }
                }
            } catch (error: Throwable) {
                return false to "managed-virtual-video-fast-rpc: model asset missing: ${error.message}"
            }
        }
        val frame = try {
            source.frame(0, PixelFormat.YUV_420_888)
        } catch (error: Throwable) {
            return false to "managed-virtual-video-fast-rpc: source frame failed: ${error.message}"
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
                    return false to "managed-virtual-video-fast-rpc: preprocessing failed: ${error.message}"
                }
                val expected = if (useVulkan) "Vulkan" else "NEON"
                if (preprocessor.lastBackend != expected) {
                    return false to "managed-virtual-video-fast-rpc: expected $expected, got ${preprocessor.lastBackend}"
                }
                val report = ru.dronegcs.ai.preprocess.VulkanYuvPreprocessor.managedTensorBufferInferenceInfo(
                    modelFile.absolutePath,
                    context.applicationInfo.nativeLibraryDir,
                    960,
                    tensor,
                )
                reports += "$expected: $report"
                if (!report.startsWith("PASS | ") || !report.contains("inputSource=virtual-video")) {
                    return false to "managed-virtual-video-fast-rpc failed: " + reports.joinToString("; ")
                }
            }
            val y=frame.planes[0];val u=frame.planes[1];val v=frame.planes[2]
            for (inputSize in listOf(960,1280)) {
                val routeChecksums = mutableListOf<Double>()
                val routeHashes = mutableListOf<String>()
                val outputChecksums = mutableListOf<Double>()
                for ((route,name) in listOf(1 to "Vulkan-A",2 to "Vulkan-C",3 to "Vulkan-E")) {
                    val routeReport=ru.dronegcs.ai.preprocess.VulkanYuvPreprocessor.managedVulkanYuv420FastRpcInferenceInfo(
                        modelFile.absolutePath,context.applicationInfo.nativeLibraryDir,inputSize,route,
                        y.buffer,y.buffer.position(),y.buffer.limit(),y.rowStride,y.pixelStride,
                        u.buffer,u.buffer.position(),u.buffer.limit(),u.rowStride,u.pixelStride,
                        v.buffer,v.buffer.position(),v.buffer.limit(),v.rowStride,v.pixelStride,
                        frame.width,frame.height,frame.rotationDegrees,114f/255f)
                    reports += "$name-$inputSize: $routeReport"
                    val expected=when(route){1->"virtual-yuv420-vulkan-A-memcpy";2->"virtual-yuv420-vulkan-C-staging-copy";else->"virtual-yuv420-vulkan-E-neon-copy"}
                    if(!routeReport.startsWith("PASS | ")||!routeReport.contains("inputSource=$expected"))
                        return false to "$name-$inputSize managed FastRPC route failed: "+reports.joinToString("; ")
                    val inputChecksum=Regex("""inputChecksum=([0-9.]+)""").find(routeReport)?.groupValues?.get(1)?.toDoubleOrNull()
                        ?: return false to "$name-$inputSize did not report an input tensor checksum"
                    routeChecksums += inputChecksum
                    val inputHash=Regex("""inputHash=(\d+:\d+)""").find(routeReport)?.groupValues?.get(1)
                        ?: return false to "$name-$inputSize did not report an input tensor hash"
                    routeHashes += inputHash
                    val outputChecksum=Regex("""checksum=([0-9.]+)""").find(routeReport)?.groupValues?.get(1)?.toDoubleOrNull()
                        ?: return false to "$name-$inputSize did not report an HTP output checksum"
                    outputChecksums += outputChecksum
                }
                val fReport=ru.dronegcs.ai.preprocess.VulkanYuvPreprocessor.managedVulkanYuv420FastRpcInferenceInfo(
                    modelFile.absolutePath,context.applicationInfo.nativeLibraryDir,inputSize,4,
                    y.buffer,y.buffer.position(),y.buffer.limit(),y.rowStride,y.pixelStride,
                    u.buffer,u.buffer.position(),u.buffer.limit(),u.rowStride,u.pixelStride,
                    v.buffer,v.buffer.position(),v.buffer.limit(),v.rowStride,v.pixelStride,
                    frame.width,frame.height,frame.rotationDegrees,114f/255f)
                reports += "Vulkan-F-$inputSize: $fReport"
                if(!fReport.startsWith("PASS | ")||!fReport.contains("inputSource=virtual-yuv420-vulkan-F-host-import-probe-copy")||!fReport.contains("hostImportProbe="))
                    return false to "Vulkan F host-import probe failed at $inputSize: "+reports.joinToString("; ")
                if(routeChecksums.size!=3||routeChecksums.maxOrNull()!!-routeChecksums.minOrNull()!!>0.00001||
                    routeHashes.distinct().size!=1)
                    return false to "Vulkan A/C/E $inputSize input tensor parity failed: sums="+routeChecksums.joinToString()+" hashes="+routeHashes.joinToString()
                if(outputChecksums.size!=3||outputChecksums.maxOrNull()!!-outputChecksums.minOrNull()!!>0.0001)
                    return false to "Vulkan A/C/E $inputSize HTP output parity failed: "+outputChecksums.joinToString()
                val directReport=ru.dronegcs.ai.preprocess.VulkanYuvPreprocessor.managedYuv420FastRpcInferenceInfo(
                    modelFile.absolutePath,context.applicationInfo.nativeLibraryDir,inputSize,
                    y.buffer,y.buffer.position(),y.buffer.limit(),y.rowStride,y.pixelStride,
                    u.buffer,u.buffer.position(),u.buffer.limit(),u.rowStride,u.pixelStride,
                    v.buffer,v.buffer.position(),v.buffer.limit(),v.rowStride,v.pixelStride,
                    frame.width,frame.height,frame.rotationDegrees,114f/255f)
                reports += "NEON-direct-$inputSize: $directReport"
                if(!directReport.startsWith("PASS | ")||!directReport.contains("inputSource=virtual-yuv420-neon-direct"))
                    return false to "managed direct NEON $inputSize FastRPC path failed: "+reports.joinToString("; ")
            }
            return true to "managed-virtual-video-fast-rpc=PASS; source=1920x1080 YUV420; " +
                "preprocess=Vulkan-A/C/E+NEON-direct; targets=960/1280 FP32; " + reports.joinToString("; ")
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
