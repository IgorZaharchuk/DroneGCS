package ru.dronegcs

import android.app.Activity
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.VideoView
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import ru.dronegcs.ai.core.AdaptiveCvCadenceController
import ru.dronegcs.ai.core.Detection
import ru.dronegcs.ai.backend.litert.VisDroneDetector
import ru.dronegcs.testlab.VirtualVideoSource
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** Test-Lab-only file input. Video playback is independent from bounded-rate AI processing. */
class VideoFileAiTestActivity : Activity() {
    private lateinit var video: VideoView
    private lateinit var overlay: VideoDetectionOverlay
    private lateinit var status: TextView
    private lateinit var pauseResumeButton: Button
    private val paused = java.util.concurrent.atomic.AtomicBoolean(false)
    private var worker = Executors.newSingleThreadExecutor()
    private val generation = AtomicInteger(0)
    private var sourceUri: Uri? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        sourceUri = intent.data
        if (sourceUri == null) { finish(); return }
        buildUi()
        startPlaybackAndAi()
    }

    private fun buildUi() {
        video = VideoView(this)
        overlay = VideoDetectionOverlay(this)
        status = TextView(this).apply { setTextColor(Color.WHITE); setBackgroundColor(0x99000000.toInt()); setPadding(12, 8, 12, 8); text = "Opening video…" }
        val preview = FrameLayout(this).apply { addView(video, FrameLayout.LayoutParams(-1, -1)); addView(this@VideoFileAiTestActivity.overlay, FrameLayout.LayoutParams(-1, -1)); addView(status) }
        val reload = Button(this).apply { text = "Reconnect / reload .tflite"; setOnClickListener { startPlaybackAndAi() } }
        pauseResumeButton = Button(this).apply { text = "Pause"; setOnClickListener {
            val nowPaused = !paused.get()
            paused.set(nowPaused)
            if (nowPaused) video.pause() else video.start()
            text = if (nowPaused) "Resume" else "Pause"
        } }
        val back = Button(this).apply { text = "Back"; setOnClickListener { finish() } }
        setContentView(LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; addView(preview, LinearLayout.LayoutParams(-1, 0, 1f)); addView(pauseResumeButton); addView(reload); addView(back) })
        video.setVideoURI(sourceUri)
        video.setOnPreparedListener { player -> player.isLooping = false; video.start() }
        video.setOnCompletionListener { AppFileLogger.log(this, "video_file_playback_complete", "source=${sourceUri?.lastPathSegment}") }
    }

    @Synchronized private fun startPlaybackAndAi() {
        val uri = sourceUri ?: return
        val runId = generation.incrementAndGet()
        paused.set(false)
        if (::pauseResumeButton.isInitialized) pauseResumeButton.text = "Pause"
        overlay.setDetections(emptyList(), 0, 0)
        video.seekTo(0)
        video.start()
        status.text = "Initializing VisDrone W8A8 / HTP…"
        AppFileLogger.log(this, "video_file_ai_start", "uri_scheme=${uri.scheme}; source=${uri.lastPathSegment}; cadence=adaptive_search_20hz_gmc_10hz_yolo_stable_15hz_gmc_5hz_yolo")
        worker.execute {
            try {
                val model = VisDroneModelStore.modelFile(this)
                check(model.isFile && model.length() > 0L) { "Verified VisDrone W8A8 .tflite is not installed" }
                VisDroneDetector(model.absolutePath, applicationInfo.nativeLibraryDir).use { detector ->
                    detector.initialize()
                    val modelHash = VisDroneModelStore.sha256(model)
                    AppFileLogger.log(this, "video_file_model_ready", "profile=W8A8; bytes=${model.length()}; sha256=$modelHash; backend=FastRPC-HTP")
                    runOnUiThread { status.text = "AI active · VisDrone W8A8 / HTP" }
                    VirtualVideoSource(this, uri).use { source ->
                        var firstPtsUs = -1L
                        var wallStartNs = 0L
                        val cadence = AdaptiveCvCadenceController()
                        var processed = 0L
                        var detectorFrames = 0L
                        var decoded = 0L
                        var staleFramesDropped = 0L
                        while (generation.get() == runId) {
                            while (paused.get() && generation.get() == runId) Thread.sleep(25L)
                            if (generation.get() != runId) break
                            val frame = source.nextFrameOrNull() ?: break
                            decoded++
                            val ptsUs = frame.timestampNs / 1000L
                            if (firstPtsUs < 0L) { firstPtsUs = ptsUs; wallStartNs = SystemClock.elapsedRealtimeNanos() }
                            val dueNs = wallStartNs + (ptsUs - firstPtsUs) * 1000L
                            val waitNs = dueNs - SystemClock.elapsedRealtimeNanos()
                            if (waitNs > 0L) Thread.sleep(waitNs / 1_000_000L, (waitNs % 1_000_000L).toInt())
                            if (dueNs + 250_000_000L < SystemClock.elapsedRealtimeNanos()) {
                                staleFramesDropped++
                                frame.close()
                                if (staleFramesDropped == 1L || staleFramesDropped % 120L == 0L) {
                                    AppFileLogger.log(this, "video_file_stale_frame_drop", "count=$staleFramesDropped; pts_us=$ptsUs; playback_lag_over_ms=250")
                                }
                                continue
                            }
                            val timestampNs = frame.timestampNs.coerceAtLeast(1L)
                            if (!cadence.shouldSubmitFrame(timestampNs)) { frame.close(); continue }
                            val runYolo = cadence.shouldRunDetector(timestampNs)
                            val result = try { detector.detect(frame, runNeuralInference = runYolo) } finally { frame.close() }
                            processed++
                            if (result.detectorExecuted) detectorFrames++
                            val detections = result.detections
                            val trackIdsByClass = detections.filter { it.trackId != null }.groupBy({ it.classId }, { it.trackId!! }).mapValues { it.value.toSet() }
                            val candidateClasses = result.yoloCandidates.map { it.classId }.toSet()
                            cadence.onTrackingResult(timestampNs, trackIdsByClass, result.gmcMotionMagnitudePx, result.detectorExecuted, candidateClasses)
                            runOnUiThread { overlay.setDetections(detections, result.sourceWidth, result.sourceHeight, result.sourceRotationDegrees); status.text = "Video AI · decoded=$decoded · CV=$processed · YOLO=$detectorFrames · objects=${detections.size}\n${result.diagnostics.orEmpty()}" }
                                                            AppFileLogger.log(this, "video_file_ai_frame", "decoded=$decoded; cv_frames=$processed; yolo_frames=$detectorFrames; pts_us=$ptsUs; detector_executed=${result.detectorExecuted}; stable=${cadence.isStableTracking()}; gmc_motion_px=${result.gmcMotionMagnitudePx}; candidate_classes=${candidateClasses.sorted()}; track_classes=${trackIdsByClass.keys.sorted()}; objects=${detections.size}; frame=${result.sourceWidth}x${result.sourceHeight}; diagnostics=${result.diagnostics.orEmpty()}")
                            }
                        AppFileLogger.log(this, "video_file_ai_complete", "decoded=$decoded; cv_frames=$processed; yolo_frames=$detectorFrames; stale_dropped=$staleFramesDropped; source=${uri.lastPathSegment}")
                    }
                }
            } catch (error: Throwable) {
                if (generation.get() == runId) {
                    AppFileLogger.log(this, "video_file_ai_failed", "error=${error.javaClass.simpleName}: ${error.message}", "ERROR")
                    runOnUiThread { status.text = "AI pipeline error: ${error.message}" }
                }
            }
        }
    }

    override fun onDestroy() {
        generation.incrementAndGet()
        worker.shutdownNow()
        if (::video.isInitialized) video.stopPlayback()
        super.onDestroy()
    }
}

private class VideoDetectionOverlay(context: android.content.Context) : View(context) {
    private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.GREEN; style = Paint.Style.STROKE; strokeWidth = 3f * resources.displayMetrics.density }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 12f * resources.displayMetrics.density; typeface = android.graphics.Typeface.DEFAULT_BOLD }
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xCC008000.toInt() }
    @Volatile private var detections: List<Detection> = emptyList()
    @Volatile private var frameWidth = 0
    @Volatile private var frameHeight = 0
    @Volatile private var rotationDegrees = 0
    fun setDetections(items: List<Detection>, width: Int, height: Int, rotation: Int = 0) { detections = items; frameWidth = width; frameHeight = height; rotationDegrees = ((rotation % 360) + 360) % 360; postInvalidate() }
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (frameWidth <= 0 || frameHeight <= 0) return
        val rotated = rotationDegrees == 90 || rotationDegrees == 270
        val displayWidth = if (rotated) frameHeight.toFloat() else frameWidth.toFloat()
        val displayHeight = if (rotated) frameWidth.toFloat() else frameHeight.toFloat()
        val scale = minOf(width / displayWidth, height / displayHeight)
        val ox = (width - displayWidth * scale) / 2f
        val oy = (height - displayHeight * scale) / 2f
        detections.forEach { d ->
            val b = d.box
            val coords = when (rotationDegrees) {
                90 -> floatArrayOf(1f - b.bottom, b.left, 1f - b.top, b.right)
                180 -> floatArrayOf(1f - b.right, 1f - b.bottom, 1f - b.left, 1f - b.top)
                270 -> floatArrayOf(b.top, 1f - b.right, b.bottom, 1f - b.left)
                else -> floatArrayOf(b.left, b.top, b.right, b.bottom)
            }
            val rect = RectF(ox + coords[0] * displayWidth * scale, oy + coords[1] * displayHeight * scale, ox + coords[2] * displayWidth * scale, oy + coords[3] * displayHeight * scale)
            canvas.drawRect(rect, boxPaint)
            val label = "${d.label} ${(d.confidence * 100).toInt()}%" + (d.trackId?.let { " #$it" } ?: "")
            val top = (rect.top - textPaint.textSize - 8f).coerceAtLeast(0f)
            canvas.drawRect(rect.left, top, rect.left + textPaint.measureText(label) + 10f, top + textPaint.textSize + 8f, bgPaint)
            canvas.drawText(label, rect.left + 5f, top + textPaint.textSize + 1f, textPaint)
        }
    }
}