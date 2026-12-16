package ru.dronegcs.testlab

import android.content.Context
import android.os.Build
import android.os.PowerManager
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
        LabTest("vulkan-dmabuf-capabilities", "GPU / DMA-BUF", "Probe Vulkan DMA-BUF and external-memory-FD support; capability only, not an import/zero-copy claim") { _, _ ->
            if (!NativeYuvPreprocessor.available) {
                return@LabTest TestOutcome(TestStatus.SKIP, "Native preprocessing library unavailable")
            }
            val diagnostic = VulkanYuvPreprocessor.deviceInfo()
            if (!diagnostic.startsWith("READY | ")) {
                return@LabTest TestOutcome(TestStatus.SKIP, diagnostic)
            }
            val dmaBuf = diagnostic.contains("VK_EXT_external_memory_dma_buf=yes")
            val externalFd = diagnostic.contains("VK_KHR_external_memory_fd=yes")
            when {
                dmaBuf && externalFd -> TestOutcome(
                    TestStatus.PASS,
                    "$diagnostic; result=EXTENSIONS_PRESENT_ONLY; TensorBuffer FD import, Vulkan binding, GPU write and no-staging-copy are NOT yet verified",
                )
                else -> TestOutcome(
                    TestStatus.SKIP,
                    "$diagnostic; result=DMA_BUF_IMPORT_UNAVAILABLE; requires VK_EXT_external_memory_dma_buf and VK_KHR_external_memory_fd",
                )
            }
        },
        LabTest("tensorbuffer-dmabuf", "LiteRT / DMA-BUF", "Exercise TensorBuffer::GetDmaBuf address, FD validation/lifetime and a real HTP inference") { context, shouldStop ->
            DmaBufTensorBufferTest.run(context, shouldStop)
        },
        LabTest("external-dmabuf-tensorbuffer", "LiteRT / DMA-BUF", "Allocate system-heap DMA-BUF externally, wrap with CreateFromDmaBufBuffer and verify HTP output parity") { context, shouldStop ->
            ExternalDmaBufTensorBufferTest.run(context, shouldStop)
        },
        LabTest("virtual-video-htp", "Virtual video / HTP", "Run real-object virtual video through Vulkan and NEON preprocessing + YOLO11n HTP at 960/1280, YUV420/NV21") { context, shouldStop ->
            VirtualVideoPipelineTest.run(context, shouldStop)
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

    private fun perfSnapshot(context: Context): String {
        val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val thermal = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) power?.currentThermalStatus ?: -1 else -1
        val frequencies = listOf(0, 3, 6, 7).joinToString(",") { cpu ->
            val root = "/sys/devices/system/cpu/cpu$cpu/cpufreq/"
            val current = runCatching { File(root + "scaling_cur_freq").readText().trim() }.getOrDefault("na")
            val maximum = runCatching { File(root + "cpuinfo_max_freq").readText().trim() }.getOrDefault("na")
            "$cpu:$current/$maximum"
        }
        return "thermal=$thermal;cpuFreqKHz(cur/max)=$frequencies"
    }

    private fun isThermalRestricted(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return power.currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE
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
