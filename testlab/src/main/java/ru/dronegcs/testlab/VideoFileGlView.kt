package ru.dronegcs.testlab

import android.content.Context
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import ru.dronegcs.ai.core.PixelFormat
import ru.dronegcs.ai.core.VideoFrame
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * Displays every decoded YUV_420_888 frame; selected frames are also submitted to AI.
 *
 * The view performs only GPU sampling/YUV-to-display conversion. It does not
 * decode the file, create a Bitmap, or repack pixels on the CPU.
 */
internal class VideoFileGlView(context: Context) : GLSurfaceView(context) {
    private val videoRenderer = Renderer()

    init {
        setEGLContextClientVersion(2)
        setRenderer(videoRenderer)
        renderMode = RENDERMODE_WHEN_DIRTY
        setBackgroundColor(android.graphics.Color.BLACK)
    }

    fun setFrame(frame: VideoFrame) {
        require(frame.pixelFormat == PixelFormat.YUV_420_888) {
            "Video renderer requires YUV_420_888, got ${frame.pixelFormat}"
        }
        require(frame.planes.size == 3) { "Video renderer requires three YUV planes" }
        // Frame ownership transfers to the renderer. Queue the swap on the GL
        // thread so the previous lease is never closed while a draw is reading it.
        queueEvent {
            videoRenderer.setFrame(frame)
            requestRender()
        }
    }

    fun clearFrame() {
        queueEvent { videoRenderer.clearFrame() }
    }

    private class Renderer : GLSurfaceView.Renderer {
        @Volatile private var latestFrame: VideoFrame? = null
        private var program = 0
        private val textures = IntArray(3)
        private var positionHandle = 0
        private var texCoordHandle = 0
        private var yHandle = 0
        private var uHandle = 0
        private var vHandle = 0
        private var rotationHandle = 0
        private var surfaceWidth = 0
        private var surfaceHeight = 0
        private var textureWidth = IntArray(3)
        private var textureHeight = IntArray(3)
        private val vertices = floatBuffer(floatArrayOf(
            -1f, -1f,  1f, -1f, -1f, 1f,  1f, 1f,
        ))
        private val texCoords = floatBuffer(floatArrayOf(
            0f, 1f,  1f, 1f,  0f, 0f,  1f, 0f,
        ))

        fun setFrame(frame: VideoFrame) {
            val previous = latestFrame
            latestFrame = frame
            previous?.close()
        }

        fun clearFrame() {
            val previous = latestFrame
            latestFrame = null
            previous?.close()
        }

        override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            program = linkProgram(VERTEX_SHADER, FRAGMENT_SHADER)
            positionHandle = GLES20.glGetAttribLocation(program, "aPosition")
            texCoordHandle = GLES20.glGetAttribLocation(program, "aTexCoord")
            yHandle = GLES20.glGetUniformLocation(program, "uY")
            uHandle = GLES20.glGetUniformLocation(program, "uU")
            vHandle = GLES20.glGetUniformLocation(program, "uV")
            rotationHandle = GLES20.glGetUniformLocation(program, "uRotation")
            GLES20.glGenTextures(3, textures, 0)
            for (index in textures.indices) {
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textures[index])
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            }
            GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
        }

        override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
            surfaceWidth = width
            surfaceHeight = height
            GLES20.glViewport(0, 0, width, height)
        }

        override fun onDrawFrame(gl: GL10?) {
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            val frame = latestFrame ?: return
            if (frame.width <= 0 || frame.height <= 0 || frame.planes.size != 3) return
            val widths = intArrayOf(frame.width, frame.width / 2, frame.width / 2)
            val heights = intArrayOf(frame.height, frame.height / 2, frame.height / 2)
            for (index in 0..2) {
                val plane = frame.planes[index]
                val buffer = plane.buffer.duplicate()
                require(plane.pixelStride == 1 && plane.rowStride == widths[index]) {
                    "Renderer requires tightly packed YUV planes"
                }
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + index)
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textures[index])
                if (textureWidth[index] != widths[index] || textureHeight[index] != heights[index]) {
                    GLES20.glTexImage2D(
                        GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE,
                        widths[index], heights[index], 0,
                        GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, buffer,
                    )
                    textureWidth[index] = widths[index]
                    textureHeight[index] = heights[index]
                } else {
                    GLES20.glTexSubImage2D(
                        GLES20.GL_TEXTURE_2D, 0, 0, 0,
                        widths[index], heights[index],
                        GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, buffer,
                    )
                }
            }

            val rotation = ((frame.rotationDegrees % 360) + 360) % 360
            val rotated = rotation == 90 || rotation == 270
            val displayWidth = if (rotated) frame.height else frame.width
            val displayHeight = if (rotated) frame.width else frame.height
            val videoAspect = displayWidth.toFloat() / displayHeight.toFloat()
            val surfaceAspect = surfaceWidth.toFloat() / surfaceHeight.coerceAtLeast(1)
            val viewportWidth: Int
            val viewportHeight: Int
            if (videoAspect > surfaceAspect) {
                viewportWidth = surfaceWidth
                viewportHeight = (surfaceWidth / videoAspect).toInt().coerceAtLeast(1)
            } else {
                viewportHeight = surfaceHeight
                viewportWidth = (surfaceHeight * videoAspect).toInt().coerceAtLeast(1)
            }
            GLES20.glViewport(
                (surfaceWidth - viewportWidth) / 2,
                (surfaceHeight - viewportHeight) / 2,
                viewportWidth,
                viewportHeight,
            )

            GLES20.glUseProgram(program)
            vertices.position(0)
            GLES20.glEnableVertexAttribArray(positionHandle)
            GLES20.glVertexAttribPointer(positionHandle, 2, GLES20.GL_FLOAT, false, 0, vertices)
            texCoords.position(0)
            GLES20.glEnableVertexAttribArray(texCoordHandle)
            GLES20.glVertexAttribPointer(texCoordHandle, 2, GLES20.GL_FLOAT, false, 0, texCoords)
            GLES20.glUniform1i(yHandle, 0)
            GLES20.glUniform1i(uHandle, 1)
            GLES20.glUniform1i(vHandle, 2)
            GLES20.glUniform1i(rotationHandle, rotation)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GLES20.glDisableVertexAttribArray(positionHandle)
            GLES20.glDisableVertexAttribArray(texCoordHandle)
            GLES20.glViewport(0, 0, surfaceWidth, surfaceHeight)
        }

        private fun linkProgram(vertex: String, fragment: String): Int {
            val vertexShader = compileShader(GLES20.GL_VERTEX_SHADER, vertex)
            val fragmentShader = compileShader(GLES20.GL_FRAGMENT_SHADER, fragment)
            return GLES20.glCreateProgram().also { result ->
                GLES20.glAttachShader(result, vertexShader)
                GLES20.glAttachShader(result, fragmentShader)
                GLES20.glLinkProgram(result)
                val status = IntArray(1)
                GLES20.glGetProgramiv(result, GLES20.GL_LINK_STATUS, status, 0)
                check(status[0] == GLES20.GL_TRUE) {
                    "Video renderer program link failed: " + GLES20.glGetProgramInfoLog(result)
                }
                GLES20.glDeleteShader(vertexShader)
                GLES20.glDeleteShader(fragmentShader)
            }
        }

        private fun compileShader(type: Int, source: String): Int =
            GLES20.glCreateShader(type).also { shader ->
                GLES20.glShaderSource(shader, source)
                GLES20.glCompileShader(shader)
                val status = IntArray(1)
                GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
                check(status[0] == GLES20.GL_TRUE) {
                    "Video renderer shader compile failed: " + GLES20.glGetShaderInfoLog(shader)
                }
            }

        companion object {
            private const val VERTEX_SHADER = """
                attribute vec4 aPosition;
                attribute vec2 aTexCoord;
                varying vec2 vTexCoord;
                void main() {
                    gl_Position = aPosition;
                    vTexCoord = aTexCoord;
                }
            """
            private const val FRAGMENT_SHADER = """
                precision mediump float;
                varying vec2 vTexCoord;
                uniform sampler2D uY;
                uniform sampler2D uU;
                uniform sampler2D uV;
                uniform int uRotation;
                void main() {
                    vec2 uv = vTexCoord;
                    if (uRotation == 90) uv = vec2(vTexCoord.y, 1.0 - vTexCoord.x);
                    else if (uRotation == 180) uv = vec2(1.0 - vTexCoord.x, 1.0 - vTexCoord.y);
                    else if (uRotation == 270) uv = vec2(1.0 - vTexCoord.y, vTexCoord.x);
                    float y = texture2D(uY, uv).r - 0.0627451;
                    float u = texture2D(uU, uv).r - 0.5;
                    float v = texture2D(uV, uv).r - 0.5;
                    float yy = 1.164383 * y;
                    gl_FragColor = vec4(
                        clamp(yy + 1.596027 * v, 0.0, 1.0),
                        clamp(yy - 0.391762 * u - 0.812968 * v, 0.0, 1.0),
                        clamp(yy + 2.017232 * u, 0.0, 1.0),
                        1.0
                    );
                }
            """
            private fun floatBuffer(values: FloatArray): FloatBuffer =
                ByteBuffer.allocateDirect(values.size * 4)
                    .order(ByteOrder.nativeOrder())
                    .asFloatBuffer()
                    .apply { put(values); position(0) }
        }
    }
}
