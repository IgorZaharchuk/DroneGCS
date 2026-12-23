package ru.dronegcs

import android.app.Activity
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.MediaController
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
        val preview = FrameLayout(this).apply { addView(video, FrameLayout.LayoutParams(-1, -1)); addView(overlay, FrameLayout.LayoutParams(-1, -1)); addView(status) }
        val reload = Button(this).apply { text = "Reconnect / reload .tflite"; setOnClickListener { startPlaybackAndAi() } }
        val back = Button(this).apply { text = "Back"; setOnClickListener { finish() } }
        setContentView(LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; addView(preview, LinearLayout.LayoutParams(-1, 0, 1f)); addView(reload); addView(back) })
        video.setMediaController(MediaController(this))
        video.setVideoURI(sourceUri)
        video.setOnPreparedListener { player -> player.isLooping = false; video.start() }
        video.setOnCompletionListener { AppFileLogger.log(this, "video_file_playback_complete", "source=${sourceUri?.lastPathSegment}") }
    }

    @Synchronized private fun startPlaybackAndAi() {
        val uri = sourceUri ?: return
        val runId = generation.incrementAndGet()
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
                        while (generation.get() == runId) {
                            val frame = source.nextFrameOrNull() ?: break
                            decoded++
                            val ptsUs = frame.timestampNs / 1000L
                            if (firstPtsUs < 0L) { firstPtsUs = ptsUs; wallStartNs = SystemClock.elapsedRealtimeNanos() }
                            val dueNs = wallStartNs + (ptsUs - firstPtsUs) * 1000L
                            val waitNs = dueNs - SystemClock.elapsedRealtimeNanos()
                            if (waitNs > 0L) Thread.sleep(waitNs / 1_000_000L, (waitNs % 1_000_000L).toInt())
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
                            runOnUiThread { overlay.setDetections(detections, result.sourceWidth, result.sourceHeight); status.text = "Video AI · decoded=$decoded · CV=$processed · YOLO=$detectorFrames · objects=${detections.size}\n${result.diagnostics.orEmpty()}" }
                            if (processed == 1L || processed % 25L == 0L) {
                                AppFileLogger.log(this, "video_file_ai_sample", "decoded=$decoded; cv_frames=$processed; yolo_frames=$detectorFrames; pts_us=$ptsUs; detector_executed=${result.detectorExecuted}; stable=${cadence.isStableTracking()}; gmc_motion_px=${result.gmcMotionMagnitudePx}; candidate_classes=${candidateClasses.sorted()}; track_classes=${trackIdsByClass.keys.sorted()}; objects=${detections.size}; frame=${result.sourceWidth}x${result.sourceHeight}; diagnostics=${result.diagnostics.orEmpty()}")
                            }
                        }
                        AppFileLogger.log(this, "video_file_ai_complete", "decoded=$decoded; cv_frames=$processed; yolo_frames=$detectorFrames; source=${uri.lastPathSegment}")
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
    fun setDetections(items: List<Detection>, width: Int, height: Int) { detections = items; frameWidth = width; frameHeight = height; postInvalidate() }
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (frameWidth <= 0 || frameHeight <= 0) return
        val scale = maxOf(width.toFloat() / frameWidth, height.toFloat() / frameHeight)
        val ox = (width - frameWidth * scale) / 2f
        val oy = (height - frameHeight * scale) / 2f
        detections.forEach { d ->
            val b = d.box
            val rect = RectF(ox + b.left * frameWidth * scale, oy + b.top * frameHeight * scale, ox + b.right * frameWidth * scale, oy + b.bottom * frameHeight * scale)
            canvas.drawRect(rect, boxPaint)
            val label = "${d.label} ${(d.confidence * 100).toInt()}%" + (d.trackId?.let { " #$it" } ?: "")
            val top = (rect.top - textPaint.textSize - 8f).coerceAtLeast(0f)
            canvas.drawRect(rect.left, top, rect.left + textPaint.measureText(label) + 10f, top + textPaint.textSize + 8f, bgPaint)
            canvas.drawText(label, rect.left + 5f, top + textPaint.textSize + 1f, textPaint)
        }
    }
}