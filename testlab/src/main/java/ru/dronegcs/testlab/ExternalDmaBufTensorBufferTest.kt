package ru.dronegcs.testlab

import android.content.Context
import android.os.PowerManager
import ru.dronegcs.ai.core.PixelFormat
import ru.dronegcs.ai.preprocess.NativeYuvPreprocessor
import ru.dronegcs.ai.preprocess.VulkanYuvPreprocessor
import java.io.File

/**
 * Allocates an independent system-heap DMA-BUF, wraps it with LiteRT's public
 * CreateFromDmaBufBuffer API, then verifies Qualcomm HTP execution and raw
 * output parity against a separately managed LiteRT input tensor.
 */
internal object ExternalDmaBufTensorBufferTest {
    fun run(context: Context, shouldStop: () -> Boolean): TestOutcome {
        val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        if (power.currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE) {
            return TestOutcome(TestStatus.SKIP, "Thermal status is SEVERE or higher")
        }
        if (shouldStop()) return TestOutcome(TestStatus.SKIP, "Stopped before external DMA-BUF test")
        if (!NativeYuvPreprocessor.available) {
            return TestOutcome(TestStatus.SKIP, "Native preprocessing / LiteRT C++ integration library unavailable")
        }

        val modelFile = modelFile(context)
            ?: return TestOutcome(TestStatus.SKIP, "YOLO11n 960 model asset unavailable")
        val source = try {
            VirtualVideoSource(context)
        } catch (error: Throwable) {
            return TestOutcome(TestStatus.SKIP, "Virtual video assets unavailable: ${error.message}")
        }

        return source.use {
            val frame = try {
                source.frame(0, PixelFormat.YUV_420_888)
            } catch (error: Throwable) {
                return TestOutcome(TestStatus.FAIL, "Virtual YUV420 frame creation failed: ${error.message}")
            }
            frame.use {
                if (shouldStop()) return TestOutcome(TestStatus.SKIP, "Stopped before external allocation/HTP inference")
                val y = frame.planes[0]
                val u = frame.planes[1]
                val v = frame.planes[2]
                val report = try {
                    VulkanYuvPreprocessor.externalDmaBufTensorBufferInferenceInfo(
                        modelFile.absolutePath,
                        context.applicationInfo.nativeLibraryDir,
                        960,
                        y.buffer, y.buffer.position(), y.buffer.limit(), y.rowStride, y.pixelStride,
                        u.buffer, u.buffer.position(), u.buffer.limit(), u.rowStride, u.pixelStride,
                        v.buffer, v.buffer.position(), v.buffer.limit(), v.rowStride, v.pixelStride,
                        frame.width, frame.height, frame.rotationDegrees, 114f / 255f,
                    )
                } catch (error: Throwable) {
                    return TestOutcome(TestStatus.FAIL, "External CreateFromDmaBufBuffer JNI call threw: ${error.message}")
                }

                if (report.startsWith("UNSUPPORTED |")) {
                    return TestOutcome(TestStatus.SKIP, report)
                }
                if (!report.startsWith("PASS | ")) {
                    return TestOutcome(TestStatus.FAIL, report)
                }

                val required = listOf(
                    "externalAllocator=system",
                    "externalFdValid=yes",
                    "externalFdCloexec=yes",
                    "externalFdDuplicate=PASS",
                    "externalFdOwnership=borrowed",
                    "externalMmap=PASS",
                    "dmaBufSync=PASS",
                    "createFromDmaBuf=PASS",
                    "externalBufferType=DmaBuf",
                    "lockAddressMatch=yes",
                    "nonCpuFullyAccelerated=yes",
                    "htpRun=PASS",
                    "outputFinite=1587600/1587600",
                    "parity=PASS",
                    "originalFdValidAfterHtp=yes",
                    "duplicateFdValidAfterHtp=yes",
                )
                val missing = required.filterNot(report::contains)
                if (missing.isNotEmpty()) {
                    return TestOutcome(
                        TestStatus.FAIL,
                        "External DMA-BUF report is incomplete; missing=$missing; $report",
                    )
                }
                TestOutcome(
                    TestStatus.PASS,
                    "Independent system-heap DMA-BUF -> CreateFromDmaBufBuffer -> Qualcomm HTP " +
                        "and raw output parity PASS; source=1920x1080 virtual YUV420; " +
                        "input=960 FP32; tolerance=maxAbsDiff<=1e-3; " +
                        "this does not prove Vulkan import or absence of internal staging copies; $report",
                )
            }
        }
    }

    private fun modelFile(context: Context): File? {
        val file = File(context.cacheDir, "yolo11n-960.tflite")
        if (file.isFile && file.length() > 0L) return file
        return try {
            context.assets.open("yolo11n-960.tflite").use { input ->
                file.outputStream().use { output -> input.copyTo(output) }
            }
            file.takeIf { it.isFile && it.length() > 0L }
        } catch (_: Throwable) {
            null
        }
    }
}
