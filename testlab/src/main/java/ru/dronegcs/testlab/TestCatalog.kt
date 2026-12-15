package ru.dronegcs.testlab

import android.content.Context
import android.os.Build
import android.os.PowerManager
import ru.dronegcs.ai.preprocess.GpuYuvPreprocessor
import ru.dronegcs.ai.preprocess.NativeYoloScoreReducer
import ru.dronegcs.ai.preprocess.NativeYuvPreprocessor
import ru.dronegcs.ai.preprocess.VulkanYuvPreprocessor
import ru.dronegcs.ai.preprocess.YuvLetterboxPreprocessor
import ru.dronegcs.ai.core.FramePlane
import ru.dronegcs.ai.core.PixelFormat
import ru.dronegcs.ai.core.VideoFrame
import java.nio.ByteBuffer
import java.io.File
import java.security.MessageDigest
import kotlin.system.measureNanoTime

internal enum class TestStatus { PASS, FAIL, SKIP }

internal data class TestOutcome(
    val status: TestStatus,
    val details: String,
)

internal data class LabTest(
    val id: String,
    val category: String,
    val description: String,
    val run: (Context, () -> Boolean) -> TestOutcome,
)

internal object TestCatalog {
    val tests: List<LabTest> = listOf(
        LabTest("device", "Device", "Android, SoC ABI, thermal state and native library fingerprint") { context, _ ->
            val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            val thermal = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) power.currentThermalStatus else -1
            val nativeFile = File(context.applicationInfo.nativeLibraryDir, "libdronegcs_yuv_preprocess.so")
            val digest = if (nativeFile.isFile) sha256(nativeFile) else "not found"
            TestOutcome(
                TestStatus.PASS,
                "device=${Build.MANUFACTURER} ${Build.MODEL}; android=${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}); " +
                    "abis=${Build.SUPPORTED_ABIS.joinToString()}; cores=${Runtime.getRuntime().availableProcessors()}; " +
                    "thermal=${thermalLabel(thermal)}; nativeLib=${nativeFile.exists()}; sha256=$digest"
            )
        },
        LabTest("jni-load", "JNI / NEON", "Load the production preprocessing library") { _, _ ->
            if (NativeYoloScoreReducer.available) {
                TestOutcome(TestStatus.PASS, "NativeYoloScoreReducer.available=true")
            } else {
                TestOutcome(TestStatus.FAIL, "Native preprocessing library failed to load")
            }
        },
        LabTest("vulkan-runtime", "GPU / Vulkan", "Initialize persistent Vulkan YUV compute pipeline") { _, _ ->
            if (!NativeYuvPreprocessor.available) {
                return@LabTest TestOutcome(TestStatus.SKIP, "Native preprocessing library unavailable")
            }
            val diagnostic = VulkanYuvPreprocessor.deviceInfo()
            if (diagnostic.startsWith("READY | ")) TestOutcome(TestStatus.PASS, diagnostic)
            else TestOutcome(TestStatus.SKIP, diagnostic)
        },
        LabTest("jni-parity", "JNI / NEON", "Compare native reducer with Kotlin reference, including NaN/Inf and ties") { _, _ ->
            if (!NativeYoloScoreReducer.available) return@LabTest TestOutcome(TestStatus.SKIP, "Native library unavailable")
            val candidates = 7
            val classes = 3
            val tensor = FloatArray((classes + 4) * candidates)
            val scores = arrayOf(
                floatArrayOf(0.1f, 0.25f, Float.NaN, 0.8f, 1.5f, -0.5f, 0.1f),
                floatArrayOf(0.2f, 0.1f, Float.POSITIVE_INFINITY, 0.8f, 0.1f, -0.2f, 0.7f),
                floatArrayOf(0f, 0f, Float.NEGATIVE_INFINITY, 0.1f, 0.2f, -0.1f, 0.2f),
            )
            scores.forEachIndexed { classIndex, plane ->
                plane.forEachIndexed { candidate, score -> tensor[(4 + classIndex) * candidates + candidate] = score }
            }
            val expected = reference(tensor, candidates, classes, 0.25f)
            val indices = IntArray(candidates) { -1 }
            val bestClasses = IntArray(candidates) { -1 }
            val confidences = FloatArray(candidates)
            val count = NativeYoloScoreReducer.reduceChannelsFirst(
                tensor, candidates, classes, 0.25f, indices, bestClasses, confidences
            )
            if (count != expected.size || expected.indices.any {
                    indices[it] != expected[it].first ||
                        bestClasses[it] != expected[it].second ||
                        kotlin.math.abs(confidences[it] - expected[it].third) > 1e-6f
                }) {
                TestOutcome(TestStatus.FAIL, "Parity mismatch: nativeCount=$count expected=${expected.size}")
            } else {
                TestOutcome(TestStatus.PASS, "7 candidates incl. scalar tail; indices=${expected.map { it.first }}; classes=${expected.map { it.second }}")
            }
        },
        LabTest("yuv-neon", "YUV / NEON", "YUV scalar/NEON parity + 960/1280 candidate benchmarks") { context, shouldStop ->
            if (!NativeYuvPreprocessor.available || !NativeYoloScoreReducer.available) return@LabTest TestOutcome(TestStatus.SKIP, "Native preprocessing library unavailable")
            if (!NativeYuvPreprocessor.neonAvailable()) return@LabTest TestOutcome(TestStatus.SKIP, "NEON implementation is not compiled for this ABI")
            if (isThermalRestricted(context)) return@LabTest TestOutcome(TestStatus.SKIP, "Thermal status is SEVERE or higher; parity/benchmark not started")

            val width = 1920
            val height = 1080
            val frame = makeBenchmarkFrame(width, height)
            fun run(output: FloatArray, targetSize: Int, useNeon: Boolean, rotation: Int = 0): Boolean =
                NativeYuvPreprocessor.process(
                    frame.planes[0].buffer, frame.planes[0].buffer.position(), frame.planes[0].buffer.limit(), frame.planes[0].rowStride, frame.planes[0].pixelStride,
                    frame.planes[1].buffer, frame.planes[1].buffer.position(), frame.planes[1].buffer.limit(), frame.planes[1].rowStride, frame.planes[1].pixelStride,
                    frame.planes[2].buffer, frame.planes[2].buffer.position(), frame.planes[2].buffer.limit(), frame.planes[2].rowStride, frame.planes[2].pixelStride,
                    width, height, 1, rotation, output, targetSize, targetSize, 114f / 255f, useNeon,
                )

            // Verify numerical parity at the production source size for all rotations.
            val paritySize = 640
            val scalar = FloatArray(paritySize * paritySize * 3)
            val neon = FloatArray(paritySize * paritySize * 3)
            var maxError = 0f
            var totalError = 0.0
            var different = 0
            val rotations = listOf(0, 90, 180, 270)
            for (rotation in rotations) {
                if (!run(scalar, paritySize, false, rotation) ||
                    !run(neon, paritySize, true, rotation)
                ) {
                    return@LabTest TestOutcome(TestStatus.FAIL, "Native scalar/NEON preprocessing call failed at rotation=$rotation")
                }
                for (i in scalar.indices) {
                    val error = kotlin.math.abs(scalar[i] - neon[i])
                    if (error > maxError) maxError = error
                    totalError += error
                    if (error > 0.5f / 255f) different++
                }
            }
            val comparedValues = scalar.size * rotations.size
            if (different != 0) {
                return@LabTest TestOutcome(
                    TestStatus.FAIL,
                    "NEON parity failed; maxError=${"%.6f".format(maxError)}; meanError=${"%.8f".format(totalError / comparedValues)}; differing=$different/$comparedValues",
                )
            }

            if (shouldStop()) return@LabTest TestOutcome(TestStatus.SKIP, "Stopped after parity")
            // Benchmark the actual 1080p source against several AI tensor sizes.
            val timings = mutableListOf<String>()
            for (targetSize in listOf(640, 960, 1280)) {
                if (shouldStop()) return@LabTest TestOutcome(TestStatus.SKIP, "Stopped during benchmark")
                val scalarOutput = FloatArray(targetSize * targetSize * 3)
                val neonOutput = FloatArray(targetSize * targetSize * 3)
                if (!run(scalarOutput, targetSize, false) || !run(neonOutput, targetSize, true)) {
                    return@LabTest TestOutcome(TestStatus.FAIL, "Warm-up native call failed at ${targetSize}x$targetSize")
                }
                var scalarNs = 0L
                var neonNs = 0L
                repeat(3) {
                    if (shouldStop()) return@LabTest TestOutcome(TestStatus.SKIP, "Stopped during benchmark")
                    scalarNs += measureNanoTime {
                        if (!run(scalarOutput, targetSize, false)) throw IllegalStateException("Scalar preprocessing failed")
                    }
                    neonNs += measureNanoTime {
                        if (!run(neonOutput, targetSize, true)) throw IllegalStateException("NEON preprocessing failed")
                    }
                }
                val scalarMs = scalarNs / 3.0 / 1_000_000.0
                val neonMs = neonNs / 3.0 / 1_000_000.0
                val speedup = if (neonMs > 0.0) scalarMs / neonMs else 0.0
                timings += "${targetSize}x$targetSize scalar=${"%.3f".format(scalarMs)}ms NEON=${"%.3f".format(neonMs)}ms speedup=${"%.2f".format(speedup)}x"
            }
            TestOutcome(
                TestStatus.PASS,
                "neonCompiled=true; neonPath=executed; source=1920x1080; rotations=0,90,180,270; strides=padded; chromaPixelStride=2; parityMaxError=${"%.6f".format(maxError)}; parityMeanError=${"%.8f".format(totalError / comparedValues)}; differing=$different/$comparedValues; " + timings.joinToString("; "),
            )
        },
        LabTest("nv21-neon", "USB / NV21", "USB NV21 scalar/NEON parity + 1080p preprocessing benchmark") { context, shouldStop ->
            if (!NativeYuvPreprocessor.available) return@LabTest TestOutcome(TestStatus.SKIP, "Native preprocessing library unavailable")
            if (!NativeYuvPreprocessor.neonAvailable()) return@LabTest TestOutcome(TestStatus.SKIP, "NEON implementation is not compiled for this ABI")
            if (isThermalRestricted(context)) return@LabTest TestOutcome(TestStatus.SKIP, "Thermal status is SEVERE or higher; parity/benchmark not started")

            val width = 1920
            val height = 1080
            val frame = makeNv21BenchmarkFrame(width, height)
            val input = frame.planes[0]
            fun run(output: FloatArray, targetSize: Int, useNeon: Boolean, rotation: Int = 0): Boolean =
                NativeYuvPreprocessor.processNv21(
                    input.buffer.array(),
                    input.buffer.arrayOffset() + input.buffer.position(),
                    input.buffer.arrayOffset() + input.buffer.limit(),
                    input.rowStride,
                    width,
                    height,
                    rotation,
                    output,
                    targetSize,
                    targetSize,
                    114f / 255f,
                    useNeon,
                )

            val paritySize = 640
            val scalar = FloatArray(paritySize * paritySize * 3)
            val neon = FloatArray(paritySize * paritySize * 3)
            var maxError = 0f
            var totalError = 0.0
            var different = 0
            val rotations = listOf(0, 90, 180, 270)
            for (rotation in rotations) {
                if (shouldStop()) return@LabTest TestOutcome(TestStatus.SKIP, "Stopped during NV21 parity")
                if (!run(scalar, paritySize, false, rotation) ||
                    !run(neon, paritySize, true, rotation)
                ) {
                    return@LabTest TestOutcome(TestStatus.FAIL, "NV21 scalar/NEON call failed at rotation=$rotation")
                }
                for (i in scalar.indices) {
                    val error = kotlin.math.abs(scalar[i] - neon[i])
                    if (error > maxError) maxError = error
                    totalError += error
                    if (error > 0.5f / 255f) different++
                }
            }
            val comparedValues = scalar.size * rotations.size
            if (different != 0) {
                return@LabTest TestOutcome(
                    TestStatus.FAIL,
                    "NV21 NEON parity failed; maxError=${"%.6f".format(maxError)}; meanError=${"%.8f".format(totalError / comparedValues)}; differing=$different/$comparedValues",
                )
            }

            val timings = mutableListOf<String>()
            for (targetSize in listOf(640, 960, 1280)) {
                if (shouldStop()) return@LabTest TestOutcome(TestStatus.SKIP, "Stopped during NV21 benchmark")
                val scalarOutput = FloatArray(targetSize * targetSize * 3)
                val neonOutput = FloatArray(targetSize * targetSize * 3)
                if (!run(scalarOutput, targetSize, false) || !run(neonOutput, targetSize, true)) {
                    return@LabTest TestOutcome(TestStatus.FAIL, "NV21 warm-up failed at ${targetSize}x$targetSize")
                }
                var scalarNs = 0L
                var neonNs = 0L
                repeat(3) {
                    if (shouldStop()) return@LabTest TestOutcome(TestStatus.SKIP, "Stopped during NV21 benchmark")
                    scalarNs += measureNanoTime {
                        if (!run(scalarOutput, targetSize, false)) throw IllegalStateException("NV21 scalar preprocessing failed")
                    }
                    neonNs += measureNanoTime {
                        if (!run(neonOutput, targetSize, true)) throw IllegalStateException("NV21 NEON preprocessing failed")
                    }
                }
                val scalarMs = scalarNs / 3.0 / 1_000_000.0
                val neonMs = neonNs / 3.0 / 1_000_000.0
                val speedup = if (neonMs > 0.0) scalarMs / neonMs else 0.0
                timings += "${targetSize}x$targetSize scalar=${"%.3f".format(scalarMs)}ms NEON=${"%.3f".format(neonMs)}ms speedup=${"%.2f".format(speedup)}x"
            }
            TestOutcome(
                TestStatus.PASS,
                "format=NV21; source=1920x1080; rotations=0,90,180,270; rowStride=$width; parityMaxError=${"%.6f".format(maxError)}; parityMeanError=${"%.8f".format(totalError / comparedValues)}; differing=$different/$comparedValues; " + timings.joinToString("; "),
            )
        },
        LabTest("gpu-preprocess", "GPU / GLES", "GLES 3.1 YUV preprocessing parity and full-cost A/B at 640 and 960") { context, shouldStop ->
            if (!NativeYuvPreprocessor.available || !NativeYuvPreprocessor.neonAvailable()) {
                return@LabTest TestOutcome(TestStatus.SKIP, "Native NEON reference is unavailable")
            }
            if (isThermalRestricted(context)) {
                return@LabTest TestOutcome(TestStatus.SKIP, "Thermal status is SEVERE or higher; GPU test not started")
            }
            if (!GpuYuvPreprocessor.available) {
                return@LabTest TestOutcome(TestStatus.SKIP, GpuYuvPreprocessor.rendererInfo())
            }

            val width = 1920
            val height = 1080
            val frame = makeBenchmarkFrame(width, height)
            fun runNeon(output: FloatArray, size: Int, rotation: Int = 0): Boolean {
                val y = frame.planes[0]; val u = frame.planes[1]; val v = frame.planes[2]
                return NativeYuvPreprocessor.process(
                    y.buffer, y.buffer.position(), y.buffer.limit(), y.rowStride, y.pixelStride,
                    u.buffer, u.buffer.position(), u.buffer.limit(), u.rowStride, u.pixelStride,
                    v.buffer, v.buffer.position(), v.buffer.limit(), v.rowStride, v.pixelStride,
                    width, height, 1, rotation, output, size, size, 114f / 255f, true,
                )
            }
            fun runGpu(output: FloatArray, size: Int, rotation: Int = 0): Boolean {
                val y = frame.planes[0]; val u = frame.planes[1]; val v = frame.planes[2]
                return GpuYuvPreprocessor.processYuv420(
                    y.buffer, y.buffer.position(), y.buffer.limit(), y.rowStride, y.pixelStride,
                    u.buffer, u.buffer.position(), u.buffer.limit(), u.rowStride, u.pixelStride,
                    v.buffer, v.buffer.position(), v.buffer.limit(), v.rowStride, v.pixelStride,
                    width, height, rotation, output, size, size, 114f / 255f,
                )
            }

            val parityCases = listOf(640 to listOf(0, 90, 180, 270), 960 to listOf(0))
            var yuvMaxError = 0f
            var yuvTotalError = 0.0
            var yuvDiffering = 0
            var yuvCompared = 0
            var yuvFirstMismatch: String? = null
            for ((size, rotations) in parityCases) {
                val neon = FloatArray(size * size * 3)
                val gpu = FloatArray(size * size * 3)
                for (rotation in rotations) {
                    if (shouldStop()) return@LabTest TestOutcome(TestStatus.SKIP, "Stopped during GPU parity")
                    if (!runNeon(neon, size, rotation) || !runGpu(gpu, size, rotation)) {
                        return@LabTest TestOutcome(TestStatus.FAIL, "GPU/NEON preprocessing call failed at size=$size rotation=$rotation")
                    }
                    for (i in neon.indices) {
                        val error = kotlin.math.abs(neon[i] - gpu[i])
                        if (error > yuvMaxError) yuvMaxError = error
                        yuvTotalError += error
                        if (error > 1.01f / 255f) {
                            yuvDiffering++
                            if (yuvFirstMismatch == null) yuvFirstMismatch = "size=$size rotation=$rotation index=$i NEON=${neon[i]} GPU=${gpu[i]} error=$error"
                        }
                    }
                    yuvCompared += neon.size
                }
            }
            // Exercise the USB/UVC NV21 layout and compare GPU directly with
            // NEON on the exact same synthetic frame and tensor shapes.
            val nv21Frame = makeNv21BenchmarkFrame(width, height)
            val nv21Plane = nv21Frame.planes[0]
            fun runNv21Neon(output: FloatArray, size: Int, rotation: Int = 0): Boolean =
                NativeYuvPreprocessor.processNv21(
                    nv21Plane.buffer.array(),
                    nv21Plane.buffer.arrayOffset() + nv21Plane.buffer.position(),
                    nv21Plane.buffer.arrayOffset() + nv21Plane.buffer.limit(),
                    nv21Plane.rowStride, width, height, rotation,
                    output, size, size, 114f / 255f, true,
                )
            fun runNv21Gpu(output: FloatArray, size: Int, rotation: Int = 0): Boolean =
                GpuYuvPreprocessor.processNv21(
                    nv21Plane.buffer.array(),
                    nv21Plane.buffer.arrayOffset() + nv21Plane.buffer.position(),
                    nv21Plane.buffer.arrayOffset() + nv21Plane.buffer.limit(),
                    nv21Plane.rowStride, width, height, rotation,
                    output, size, size, 114f / 255f,
                )
            var nv21MaxError = 0f
            var nv21TotalError = 0.0
            var nv21Differing = 0
            var nv21Compared = 0
            var nv21FirstMismatch: String? = null
            for ((size, rotations) in parityCases) {
                val neon = FloatArray(size * size * 3)
                val gpu = FloatArray(size * size * 3)
                for (rotation in rotations) {
                    if (shouldStop()) return@LabTest TestOutcome(TestStatus.SKIP, "Stopped during NV21 GPU parity")
                    if (!runNv21Neon(neon, size, rotation) || !runNv21Gpu(gpu, size, rotation)) {
                        return@LabTest TestOutcome(TestStatus.FAIL, "NV21 GPU/NEON call failed at size=$size rotation=$rotation")
                    }
                    for (i in neon.indices) {
                        val error = kotlin.math.abs(neon[i] - gpu[i])
                        if (error > nv21MaxError) nv21MaxError = error
                        nv21TotalError += error
                        if (error > 1.01f / 255f) {
                            nv21Differing++
                            if (nv21FirstMismatch == null) nv21FirstMismatch = "size=$size rotation=$rotation index=$i NEON=${neon[i]} GPU=${gpu[i]} error=$error"
                        }
                    }
                    nv21Compared += neon.size
                }
            }
            if (yuvDiffering != 0 || nv21Differing != 0) {
                return@LabTest TestOutcome(
                    TestStatus.FAIL,
                    "GPU parity failed; YUV420 max=${"%.6f".format(yuvMaxError)} mean=${"%.8f".format(yuvTotalError / yuvCompared)} differing=$yuvDiffering/$yuvCompared first=$yuvFirstMismatch; " +
                        "NV21 max=${"%.6f".format(nv21MaxError)} mean=${"%.8f".format(nv21TotalError / nv21Compared)} differing=$nv21Differing/$nv21Compared first=$nv21FirstMismatch; tolerance=1.01/255",
                )
            }

            val timings = mutableListOf<String>()
            for (size in listOf(640, 960)) {
                if (shouldStop()) return@LabTest TestOutcome(TestStatus.SKIP, "Stopped during GPU benchmark")
                val neon = FloatArray(size * size * 3)
                val gpu = FloatArray(size * size * 3)
                if (!runNeon(neon, size) || !runGpu(gpu, size)) {
                    return@LabTest TestOutcome(TestStatus.FAIL, "GPU benchmark warm-up failed at ${size}x$size")
                }
                var neonNs = 0L
                var gpuNs = 0L
                var neonCpuNs = 0L
                var gpuCpuNs = 0L
                repeat(3) {
                    if (shouldStop()) return@LabTest TestOutcome(TestStatus.SKIP, "Stopped during GPU benchmark")
                    val gpuCpuBefore = android.os.Debug.threadCpuTimeNanos()
                    gpuNs += measureNanoTime {
                        if (!runGpu(gpu, size)) throw IllegalStateException("GLES compute failed")
                    }
                    gpuCpuNs += android.os.Debug.threadCpuTimeNanos() - gpuCpuBefore
                    val neonCpuBefore = android.os.Debug.threadCpuTimeNanos()
                    neonNs += measureNanoTime {
                        if (!runNeon(neon, size)) throw IllegalStateException("NEON preprocessing failed")
                    }
                    neonCpuNs += android.os.Debug.threadCpuTimeNanos() - neonCpuBefore
                }
                val neonMs = neonNs / 3.0 / 1_000_000.0
                val gpuMs = gpuNs / 3.0 / 1_000_000.0
                timings += "${size}x$size NEON=${"%.3f".format(neonMs)}ms threadCPU=${"%.3f".format(neonCpuNs / 3.0 / 1_000_000.0)}ms GPU(full upload+compute+readback)=${"%.3f".format(gpuMs)}ms threadCPU=${"%.3f".format(gpuCpuNs / 3.0 / 1_000_000.0)}ms speedup=${"%.2f".format(if (gpuMs > 0.0) neonMs / gpuMs else 0.0)}x"
            }
            for (size in listOf(640, 960)) {
                if (shouldStop()) return@LabTest TestOutcome(TestStatus.SKIP, "Stopped during NV21 GPU benchmark")
                val neon = FloatArray(size * size * 3)
                val gpu = FloatArray(size * size * 3)
                if (!runNv21Neon(neon, size) || !runNv21Gpu(gpu, size)) {
                    return@LabTest TestOutcome(TestStatus.FAIL, "NV21 GPU/NEON benchmark warm-up failed at ${size}x$size")
                }
                var neonNs = 0L
                var gpuNs = 0L
                var neonCpuNs = 0L
                var gpuCpuNs = 0L
                repeat(3) {
                    if (shouldStop()) return@LabTest TestOutcome(TestStatus.SKIP, "Stopped during NV21 GPU benchmark")
                    var cpuStart = android.os.Debug.threadCpuTimeNanos()
                    gpuNs += measureNanoTime {
                        if (!runNv21Gpu(gpu, size)) throw IllegalStateException("NV21 GLES compute failed")
                    }
                    gpuCpuNs += android.os.Debug.threadCpuTimeNanos() - cpuStart
                    cpuStart = android.os.Debug.threadCpuTimeNanos()
                    neonNs += measureNanoTime {
                        if (!runNv21Neon(neon, size)) throw IllegalStateException("NV21 NEON preprocessing failed")
                    }
                    neonCpuNs += android.os.Debug.threadCpuTimeNanos() - cpuStart
                }
                val neonMs = neonNs / 3.0 / 1_000_000.0
                val gpuMs = gpuNs / 3.0 / 1_000_000.0
                timings += "NV21 ${size}x$size NEON=${"%.3f".format(neonMs)}ms threadCPU=${"%.3f".format(neonCpuNs / 3.0 / 1_000_000.0)}ms GPU(full upload+compute+readback)=${"%.3f".format(gpuMs)}ms threadCPU=${"%.3f".format(gpuCpuNs / 3.0 / 1_000_000.0)}ms speedup=${"%.2f".format(if (gpuMs > 0.0) neonMs / gpuMs else 0.0)}x"
            }
            TestOutcome(
                TestStatus.PASS,
                "renderer=${GpuYuvPreprocessor.rendererInfo()}; source=1920x1080; " +
                    "YUV420 max=${"%.6f".format(yuvMaxError)} mean=${"%.8f".format(yuvTotalError / yuvCompared)} differing=$yuvDiffering/$yuvCompared; " +
                    "NV21 max=${"%.6f".format(nv21MaxError)} mean=${"%.8f".format(nv21TotalError / nv21Compared)} differing=$nv21Differing/$nv21Compared; " +
                    timings.joinToString("; "),
            )
        },
        LabTest("vulkan-yuv", "GPU / Vulkan", "Vulkan YUV420 + NV21 preprocessing parity and full-cost A/B") { context, shouldStop ->
            if (!NativeYuvPreprocessor.available || !NativeYuvPreprocessor.neonAvailable()) {
                return@LabTest TestOutcome(TestStatus.SKIP, "NEON reference unavailable")
            }
            if (isThermalRestricted(context)) {
                return@LabTest TestOutcome(TestStatus.SKIP, "Thermal status is SEVERE or higher; Vulkan test not started")
            }
            val info = VulkanYuvPreprocessor.deviceInfo()
            if (!info.startsWith("READY | ")) return@LabTest TestOutcome(TestStatus.SKIP, info)

            val width = 1920
            val height = 1080
            val frame = makeBenchmarkFrame(width, height)
            val nv21Frame = makeNv21BenchmarkFrame(width, height)
            val nv21Plane = nv21Frame.planes[0]
            val pad = 114f / 255f
            val productionPreprocessor = YuvLetterboxPreprocessor(preferVulkan = true)

            fun yuvNeon(out: FloatArray, size: Int, rotation: Int): Boolean {
                val y=frame.planes[0]; val u=frame.planes[1]; val v=frame.planes[2]
                return NativeYuvPreprocessor.process(
                    y.buffer,y.buffer.position(),y.buffer.limit(),y.rowStride,y.pixelStride,
                    u.buffer,u.buffer.position(),u.buffer.limit(),u.rowStride,u.pixelStride,
                    v.buffer,v.buffer.position(),v.buffer.limit(),v.rowStride,v.pixelStride,
                    width,height,1,rotation,out,size,size,pad,true)
            }
            fun yuvVk(out: FloatArray, size: Int, rotation: Int): Boolean {
                val y=frame.planes[0]; val u=frame.planes[1]; val v=frame.planes[2]
                return VulkanYuvPreprocessor.processYuv420(
                    y.buffer,y.buffer.position(),y.buffer.limit(),y.rowStride,y.pixelStride,
                    u.buffer,u.buffer.position(),u.buffer.limit(),u.rowStride,u.pixelStride,
                    v.buffer,v.buffer.position(),v.buffer.limit(),v.rowStride,v.pixelStride,
                    width,height,rotation,out,size,size,pad)
            }
            fun nv21Neon(out: FloatArray, size: Int, rotation: Int): Boolean =
                NativeYuvPreprocessor.processNv21(
                    nv21Plane.buffer.array(),nv21Plane.buffer.arrayOffset()+nv21Plane.buffer.position(),
                    nv21Plane.buffer.arrayOffset()+nv21Plane.buffer.limit(),nv21Plane.rowStride,
                    width,height,rotation,out,size,size,pad,true)
            fun nv21Vk(out: FloatArray, size: Int, rotation: Int): Boolean =
                VulkanYuvPreprocessor.processNv21(
                    nv21Plane.buffer.array(),nv21Plane.buffer.arrayOffset()+nv21Plane.buffer.position(),
                    nv21Plane.buffer.arrayOffset()+nv21Plane.buffer.limit(),nv21Plane.rowStride,
                    width,height,rotation,out,size,size,pad)

            var maxError=0f
            var totalError=0.0
            var differing=0
            var compared=0
            var firstMismatch:String?=null
            val parityCases=listOf(960 to listOf(0),1280 to listOf(0))
            for ((size,rotations) in parityCases) {
                val ref=FloatArray(size*size*3); val gpu=FloatArray(size*size*3)
                for(rotation in rotations) {
                    if(shouldStop()) return@LabTest TestOutcome(TestStatus.SKIP,"Stopped during Vulkan parity")
                    if(!yuvNeon(ref,size,rotation)||!yuvVk(gpu,size,rotation))
                        return@LabTest TestOutcome(TestStatus.FAIL,"Vulkan YUV420 call failed size=$size rotation=$rotation")
                    for(i in ref.indices) {
                        val e=kotlin.math.abs(ref[i]-gpu[i]); if(e>maxError)maxError=e
                        totalError+=e; compared++
                        if(e>1.01f/255f){differing++;if(firstMismatch==null)firstMismatch="YUV420 size=$size rotation=$rotation index=$i ref=${ref[i]} vk=${gpu[i]} err=$e"}
                    }
                }
            }
            var nvMax=0f; var nvTotal=0.0; var nvDiff=0; var nvCompared=0
            var nvFirst:String?=null
            for((size,rotations) in parityCases) {
                val ref=FloatArray(size*size*3); val gpu=FloatArray(size*size*3)
                for(rotation in rotations) {
                    if(shouldStop()) return@LabTest TestOutcome(TestStatus.SKIP,"Stopped during NV21 Vulkan parity")
                    if(!nv21Neon(ref,size,rotation)||!nv21Vk(gpu,size,rotation))
                        return@LabTest TestOutcome(TestStatus.FAIL,"Vulkan NV21 call failed size=$size rotation=$rotation")
                    for(i in ref.indices) {
                        val e=kotlin.math.abs(ref[i]-gpu[i]);if(e>nvMax)nvMax=e
                        nvTotal+=e;nvCompared++
                        if(e>1.01f/255f){nvDiff++;if(nvFirst==null)nvFirst="size=$size rotation=$rotation index=$i ref=${ref[i]} vk=${gpu[i]} err=$e"}
                    }
                }
            }
            if(differing>0||nvDiff>0) return@LabTest TestOutcome(
                TestStatus.FAIL,
                "Vulkan parity failed; YUV420 max=${"%.6f".format(maxError)} mean=${"%.8f".format(totalError/compared)} differing=$differing/$compared first=$firstMismatch; NV21 max=${"%.6f".format(nvMax)} mean=${"%.8f".format(nvTotal/nvCompared)} differing=$nvDiff/$nvCompared first=$nvFirst; tolerance=1.01/255")

            // Exercise the same YuvLetterboxPreprocessor route used by the HTP detector.
            // A successful parity result is not enough: assert that Vulkan was selected,
            // rather than silently accepting the NEON fallback.
            for (size in listOf(960, 1280)) {
                if (shouldStop()) return@LabTest TestOutcome(TestStatus.SKIP, "Stopped during production-route check")
                val reference = FloatArray(size * size * 3)
                if (!yuvNeon(reference, size, 0)) return@LabTest TestOutcome(TestStatus.FAIL, "Production YUV reference failed at $size")
                val productionYuv = productionPreprocessor.process(frame, size, size).tensor.data
                if (productionPreprocessor.lastBackend != "Vulkan") {
                    return@LabTest TestOutcome(TestStatus.FAIL, "Production YUV route selected ${productionPreprocessor.lastBackend}, expected Vulkan")
                }
                var routeMaxError = 0f
                for (i in reference.indices) routeMaxError = maxOf(routeMaxError, kotlin.math.abs(reference[i] - productionYuv[i]))
                if (routeMaxError > 1.01f / 255f) return@LabTest TestOutcome(TestStatus.FAIL, "Production YUV Vulkan parity failed at $size; maxError=$routeMaxError")

                if (!nv21Neon(reference, size, 0)) return@LabTest TestOutcome(TestStatus.FAIL, "Production NV21 reference failed at $size")
                val productionNv21 = productionPreprocessor.process(nv21Frame, size, size).tensor.data
                if (productionPreprocessor.lastBackend != "Vulkan") {
                    return@LabTest TestOutcome(TestStatus.FAIL, "Production NV21 route selected ${productionPreprocessor.lastBackend}, expected Vulkan")
                }
                routeMaxError = 0f
                for (i in reference.indices) routeMaxError = maxOf(routeMaxError, kotlin.math.abs(reference[i] - productionNv21[i]))
                if (routeMaxError > 1.01f / 255f) return@LabTest TestOutcome(TestStatus.FAIL, "Production NV21 Vulkan parity failed at $size; maxError=$routeMaxError")
            }

            val timings=mutableListOf<String>()
            for(size in listOf(960,1280)) {
                if(shouldStop()) return@LabTest TestOutcome(TestStatus.SKIP,"Stopped during Vulkan timing")
                val ref=FloatArray(size*size*3);val gpu=FloatArray(size*size*3)
                if(!yuvNeon(ref,size,0)||!yuvVk(gpu,size,0)||!nv21Neon(ref,size,0)||!nv21Vk(gpu,size,0))
                    return@LabTest TestOutcome(TestStatus.FAIL,"Vulkan benchmark warm-up failed at $size")
                var nNs=0L;var vNs=0L;var nCpu=0L;var vCpu=0L
                repeat(5) {
                    if(shouldStop()) return@LabTest TestOutcome(TestStatus.SKIP,"Stopped during Vulkan benchmark")
                    var cpu=android.os.Debug.threadCpuTimeNanos()
                    nNs+=measureNanoTime { if(!yuvNeon(ref,size,0)) error("YUV NEON failed") }
                    nCpu+=android.os.Debug.threadCpuTimeNanos()-cpu
                    cpu=android.os.Debug.threadCpuTimeNanos()
                    vNs+=measureNanoTime { if(!yuvVk(gpu,size,0)) error("YUV Vulkan failed") }
                    vCpu+=android.os.Debug.threadCpuTimeNanos()-cpu
                }
                timings += "YUV420 ${size} NEON=${"%.3f".format(nNs/5.0/1e6)}ms CPU=${"%.3f".format(nCpu/5.0/1e6)}ms Vulkan(full upload+dispatch+readback)=${"%.3f".format(vNs/5.0/1e6)}ms CPU=${"%.3f".format(vCpu/5.0/1e6)}ms"
                nNs=0;vNs=0;nCpu=0;vCpu=0
                repeat(5) {
                    var cpu=android.os.Debug.threadCpuTimeNanos()
                    nNs+=measureNanoTime { if(!nv21Neon(ref,size,0)) error("NV21 NEON failed") }
                    nCpu+=android.os.Debug.threadCpuTimeNanos()-cpu
                    cpu=android.os.Debug.threadCpuTimeNanos()
                    vNs+=measureNanoTime { if(!nv21Vk(gpu,size,0)) error("NV21 Vulkan failed") }
                    vCpu+=android.os.Debug.threadCpuTimeNanos()-cpu
                }
                timings += "NV21 ${size} NEON=${"%.3f".format(nNs/5.0/1e6)}ms CPU=${"%.3f".format(nCpu/5.0/1e6)}ms Vulkan(full upload+dispatch+readback)=${"%.3f".format(vNs/5.0/1e6)}ms CPU=${"%.3f".format(vCpu/5.0/1e6)}ms"
            }
            TestOutcome(TestStatus.PASS,"$info; source=1920x1080; parityTolerance=1.01/255; YUV420 max=${"%.6f".format(maxError)} mean=${"%.8f".format(totalError/compared)} differing=$differing/$compared; NV21 max=${"%.6f".format(nvMax)} mean=${"%.8f".format(nvTotal/nvCompared)} differing=$nvDiff/$nvCompared; "+timings.joinToString("; "))
        },
        LabTest("jni-repeat", "Stability", "Repeat JNI calls and validate invalid-threshold handling (100 iterations)") { context, shouldStop ->
            if (!NativeYoloScoreReducer.available) return@LabTest TestOutcome(TestStatus.SKIP, "Native library unavailable")
            if (isThermalRestricted(context)) return@LabTest TestOutcome(TestStatus.SKIP, "Thermal status is SEVERE or higher; repeated test not started")
            val tensor = FloatArray(7 * 7)
            for (i in 0 until 3) for (j in 0 until 7) tensor[(4 + i) * 7 + j] = ((i + j) % 10) / 10f
            val indices = IntArray(7)
            val classes = IntArray(7)
            val confidences = FloatArray(7)
            repeat(100) {
                if (shouldStop()) return@LabTest TestOutcome(TestStatus.SKIP, "Stopped by user after $it iterations")
                val count = NativeYoloScoreReducer.reduceChannelsFirst(tensor, 7, 3, 0.25f, indices, classes, confidences)
                if (count < 0) return@LabTest TestOutcome(TestStatus.FAIL, "Native call returned $count at iteration $it")
            }
            val invalid = NativeYoloScoreReducer.reduceChannelsFirst(
                tensor, 7, 3, Float.NaN, indices, classes, confidences
            )
            if (invalid != -1) TestOutcome(TestStatus.FAIL, "NaN threshold returned $invalid, expected -1")
            else TestOutcome(TestStatus.PASS, "100 repeated JNI calls + NaN threshold guard passed")
        },
        LabTest("large-shape", "Performance", "YOLO11n [1,84,8400] reducer smoke test; bounded to 5 runs") { context, shouldStop ->
            if (!NativeYoloScoreReducer.available) return@LabTest TestOutcome(TestStatus.SKIP, "Native library unavailable")
            if (isThermalRestricted(context)) return@LabTest TestOutcome(TestStatus.SKIP, "Thermal status is SEVERE or higher; performance test not started")
            val candidates = 8400
            val classes = 80
            val tensor = FloatArray((classes + 4) * candidates)
            for (c in 0 until classes) {
                val offset = (4 + c) * candidates
                for (i in 0 until candidates) tensor[offset + i] = ((i + c) % 100) / 100f
            }
            val indices = IntArray(candidates)
            val bestClasses = IntArray(candidates)
            val confidences = FloatArray(candidates)
            var lastCount = 0
            val elapsed = measureNanoTime {
                repeat(5) {
                    if (shouldStop()) return@LabTest TestOutcome(TestStatus.SKIP, "Stopped by user")
                    lastCount = NativeYoloScoreReducer.reduceChannelsFirst(
                        tensor, candidates, classes, 0.25f, indices, bestClasses, confidences
                    )
                    if (lastCount < 0) return@LabTest TestOutcome(TestStatus.FAIL, "Native reducer returned $lastCount")
                }
            }
            TestOutcome(TestStatus.PASS, "shape=[1,84,8400]; runs=5; avg=${"%.3f".format(elapsed / 5.0 / 1_000_000.0)} ms; accepted=$lastCount")
        },
    )

    private fun makeNv21BenchmarkFrame(frameWidth: Int, frameHeight: Int): VideoFrame {
        require(frameWidth > 0 && frameHeight > 0 && frameWidth % 2 == 0 && frameHeight % 2 == 0)
        val data = ByteArray(frameWidth * frameHeight * 3 / 2)
        for (row in 0 until frameHeight) {
            val rowOffset = row * frameWidth
            for (column in 0 until frameWidth) {
                data[rowOffset + column] = (16 + (column * 13 + row * 7) % 220).toByte()
            }
        }
        val chromaOffset = frameWidth * frameHeight
        for (row in 0 until frameHeight / 2) {
            val rowOffset = chromaOffset + row * frameWidth
            for (column in 0 until frameWidth step 2) {
                data[rowOffset + column] = (32 + (column * 17 + row * 3) % 192).toByte() // V
                data[rowOffset + column + 1] = (32 + (column * 5 + row * 11) % 192).toByte() // U
            }
        }
        val buffer = ByteBuffer.wrap(data)
        return object : VideoFrame {
            override val width: Int = frameWidth
            override val height: Int = frameHeight
            override val rotationDegrees = 0
            override val pixelFormat = PixelFormat.NV21
            override val timestampNs = 1L
            override val planes = listOf(FramePlane(buffer, frameWidth, 1))
            override fun close() = Unit
        }
    }

    private fun makeBenchmarkFrame(frameWidth: Int, frameHeight: Int): VideoFrame {
        val prefix = 5
        val yRowStride = frameWidth + 32
        val chromaWidth = frameWidth / 2
        val chromaHeight = frameHeight / 2
        val chromaRowStride = chromaWidth * 2 + 16
        val y = ByteBuffer.allocateDirect(prefix + yRowStride * frameHeight + 8)
        val u = ByteBuffer.allocateDirect(prefix + chromaRowStride * chromaHeight + 8)
        val v = ByteBuffer.allocateDirect(prefix + chromaRowStride * chromaHeight + 8)
        for (row in 0 until frameHeight) for (column in 0 until frameWidth) {
            y.put(prefix + row * yRowStride + column, (16 + (column * 13 + row * 7) % 220).toByte())
        }
        for (row in 0 until chromaHeight) for (column in 0 until chromaWidth) {
            val index = prefix + row * chromaRowStride + column * 2
            u.put(index, (32 + (column * 5 + row * 11) % 192).toByte())
            v.put(index, (32 + (column * 17 + row * 3) % 192).toByte())
        }
        listOf(y, u, v).forEach { buffer ->
            buffer.position(prefix)
            buffer.limit(buffer.capacity() - 8)
        }
        return object : VideoFrame {
            override val width: Int = frameWidth
            override val height: Int = frameHeight
            override val rotationDegrees = 0
            override val pixelFormat = PixelFormat.YUV_420_888
            override val timestampNs = 1L
            override val planes = listOf(
                FramePlane(y, yRowStride, 1),
                FramePlane(u, chromaRowStride, 2),
                FramePlane(v, chromaRowStride, 2),
            )
            override fun close() = Unit
        }
    }

    private fun isThermalRestricted(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return power.currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE
    }

    private fun reference(
        tensor: FloatArray,
        candidateCount: Int,
        classCount: Int,
        threshold: Float,
    ): List<Triple<Int, Int, Float>> {
        val result = ArrayList<Triple<Int, Int, Float>>()
        for (candidate in 0 until candidateCount) {
            var best = Float.NEGATIVE_INFINITY
            var bestClass = -1
            for (classIndex in 0 until classCount) {
                val value = tensor[(4 + classIndex) * candidateCount + candidate]
                if (value.isFinite() && value > best) {
                    best = value
                    bestClass = classIndex
                }
            }
            if (bestClass >= 0 && best >= threshold) result += Triple(candidate, bestClass, best.coerceIn(0f, 1f))
        }
        return result
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun thermalLabel(status: Int): String = when (status) {
        0 -> "NONE"
        1 -> "LIGHT"
        2 -> "MODERATE"
        3 -> "SEVERE"
        4 -> "CRITICAL"
        5 -> "EMERGENCY"
        6 -> "SHUTDOWN"
        else -> "UNKNOWN($status)"
    }
}