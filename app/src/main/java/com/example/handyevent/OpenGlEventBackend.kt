package com.example.handyevent

import android.graphics.Rect
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES30
import android.opengl.GLES31
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * OpenGL ES 3 event renderer.
 *
 * Due events are uploaded as a compact SSBO and applied to persistent integer
 * textures by a compute shader. A full-screen fragment shader then evaluates
 * accumulation or time-surface colour at the fixed presentation timestamp.
 * This removes the former fixed 4.6 MB/frame CPU snapshot upload.
 */
internal class OpenGlEventBackend(private val windowSurface: Surface) {
    var initializationError: String? = null
        private set

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var displayProgram = 0
    private var eventComputeProgram = 0
    private var eventSsbo = 0
    private var pixelStateSsbo = 0
    private val eventBytes = ByteBuffer
        .allocateDirect(MAX_GPU_EVENTS * EVENT_STRIDE_BYTES)
        .order(ByteOrder.nativeOrder())
    private val eventInts = eventBytes.asIntBuffer()
    private val zeroPixelStates = ByteBuffer
        .allocateDirect(PIXEL_COUNT * Int.SIZE_BYTES)
        .order(ByteOrder.nativeOrder())

    fun initialize(): Boolean = try {
        initializationError = null
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(eglDisplay != EGL14.EGL_NO_DISPLAY) { "eglGetDisplay failed" }
        val version = IntArray(2)
        check(EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
            "eglInitialize failed: 0x${EGL14.eglGetError().toString(16)}"
        }

        val configAttrs = intArrayOf(
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
            EGL14.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT_KHR,
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val configCount = IntArray(1)
        check(EGL14.eglChooseConfig(
            eglDisplay, configAttrs, 0, configs, 0, configs.size, configCount, 0
        ) && configCount[0] > 0) { "No EGL ES3 window config" }
        val config = checkNotNull(configs[0])

        eglContext = EGL14.eglCreateContext(
            eglDisplay, config, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0
        )
        check(eglContext != EGL14.EGL_NO_CONTEXT) {
            "eglCreateContext failed: 0x${EGL14.eglGetError().toString(16)}"
        }

        eglSurface = EGL14.eglCreateWindowSurface(
            eglDisplay, config, windowSurface, intArrayOf(EGL14.EGL_NONE), 0
        )
        check(eglSurface != EGL14.EGL_NO_SURFACE) {
            "eglCreateWindowSurface failed: 0x${EGL14.eglGetError().toString(16)}"
        }
        check(EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
            "eglMakeCurrent failed: 0x${EGL14.eglGetError().toString(16)}"
        }
        val glVersion = GLES30.glGetString(GLES30.GL_VERSION).orEmpty()
        check(glVersion.contains("OpenGL ES 3.1") || glVersion.contains("OpenGL ES 3.2")) {
            "OpenGL ES 3.1 compute is required, got: $glVersion"
        }
        EGL14.eglSwapInterval(eglDisplay, 1)

        createGlResources()
        Log.i(TAG, "GPU renderer ready: ${GLES30.glGetString(GLES30.GL_RENDERER)}")
        true
    } catch (t: Throwable) {
        initializationError = t.message ?: t.javaClass.simpleName
        Log.e(TAG, "GPU initialization failed; Canvas fallback will be used", t)
        release()
        false
    }

    fun clearState() {
        if (pixelStateSsbo == 0) return
        zeroPixelStates.clear()
        GLES30.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, pixelStateSsbo)
        GLES30.glBufferSubData(
            GLES31.GL_SHADER_STORAGE_BUFFER,
            0,
            PIXEL_COUNT * Int.SIZE_BYTES,
            zeroPixelStates
        )
        GLES31.glMemoryBarrier(GLES31.GL_BUFFER_UPDATE_BARRIER_BIT)
        GLES30.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, 0)
    }

    fun render(
        source: EventRenderer,
        displayNow: Int,
        active: Boolean,
        mode: EventRenderer.DisplayMode,
        accumulationMs: Int,
        fadeTailMs: Int,
        tauMs: Float,
        rotation: Int,
        roi: Rect?,
        surfaceWidth: Int,
        surfaceHeight: Int
    ) {
        val width = surfaceWidth.coerceAtLeast(1)
        val height = surfaceHeight.coerceAtLeast(1)
        if (!active) {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES30.glViewport(0, 0, width, height)
            if (mode == EventRenderer.DisplayMode.ACCUMULATION) {
                GLES30.glClearColor(30f / 255f, 37f / 255f, 52f / 255f, 1f)
            } else {
                GLES30.glClearColor(1f, 1f, 1f, 1f)
            }
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            return
        }

        uploadDueEvents(source, displayNow)
        val appliedDisplayNow = source.safeGpuPresentationTimestamp(displayNow)
        drawDisplay(appliedDisplayNow, mode, accumulationMs, fadeTailMs, tauMs, rotation, roi, width, height)
    }

    fun swapBuffers(): Boolean =
        eglDisplay != EGL14.EGL_NO_DISPLAY &&
            eglSurface != EGL14.EGL_NO_SURFACE &&
            EGL14.eglSwapBuffers(eglDisplay, eglSurface)

    fun release() {
        if (eglDisplay != EGL14.EGL_NO_DISPLAY && eglContext != EGL14.EGL_NO_CONTEXT) {
            runCatching { EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext) }
            if (displayProgram != 0) GLES30.glDeleteProgram(displayProgram)
            if (eventComputeProgram != 0) GLES30.glDeleteProgram(eventComputeProgram)
            if (eventSsbo != 0) GLES30.glDeleteBuffers(1, intArrayOf(eventSsbo), 0)
            if (pixelStateSsbo != 0) GLES30.glDeleteBuffers(1, intArrayOf(pixelStateSsbo), 0)
            EGL14.eglMakeCurrent(
                eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT
            )
        }
        if (eglDisplay != EGL14.EGL_NO_DISPLAY && eglSurface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglDestroySurface(eglDisplay, eglSurface)
        }
        if (eglDisplay != EGL14.EGL_NO_DISPLAY && eglContext != EGL14.EGL_NO_CONTEXT) {
            EGL14.eglDestroyContext(eglDisplay, eglContext)
        }
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) EGL14.eglTerminate(eglDisplay)

        eglDisplay = EGL14.EGL_NO_DISPLAY
        eglContext = EGL14.EGL_NO_CONTEXT
        eglSurface = EGL14.EGL_NO_SURFACE
        displayProgram = 0
        eventComputeProgram = 0; eventSsbo = 0
        pixelStateSsbo = 0
    }

    private fun createGlResources() {
        displayProgram = linkProgram(DISPLAY_VERTEX_SHADER, DISPLAY_FRAGMENT_SHADER)
        eventComputeProgram = linkComputeProgram(EVENT_COMPUTE_SHADER)

        val buffers = IntArray(2)
        GLES30.glGenBuffers(2, buffers, 0)
        eventSsbo = buffers[0]
        pixelStateSsbo = buffers[1]
        GLES30.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, eventSsbo)
        GLES30.glBufferData(
            GLES31.GL_SHADER_STORAGE_BUFFER,
            MAX_GPU_EVENTS * EVENT_STRIDE_BYTES,
            null,
            GLES30.GL_STREAM_DRAW
        )
        zeroPixelStates.clear()
        GLES30.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, pixelStateSsbo)
        GLES30.glBufferData(
            GLES31.GL_SHADER_STORAGE_BUFFER,
            PIXEL_COUNT * Int.SIZE_BYTES,
            zeroPixelStates,
            GLES30.GL_DYNAMIC_DRAW
        )
        GLES30.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, 0)

        checkGl("create resources")
    }

    private fun uploadDueEvents(source: EventRenderer, displayNow: Int) {
        eventInts.clear()
        source.drainDueEventsTo(displayNow, eventInts, MAX_GPU_EVENTS)
        val eventCount = eventInts.position() / EVENT_INTS
        if (eventCount > 0) {

            eventBytes.position(0)
            eventBytes.limit(eventCount * EVENT_STRIDE_BYTES)
            GLES30.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, eventSsbo)
            GLES30.glBufferSubData(
                GLES31.GL_SHADER_STORAGE_BUFFER,
                0,
                eventCount * EVENT_STRIDE_BYTES,
                eventBytes
            )
            GLES30.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 0, eventSsbo)
            GLES30.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 1, pixelStateSsbo)

            GLES30.glUseProgram(eventComputeProgram)
            GLES30.glUniform1ui(
                GLES30.glGetUniformLocation(eventComputeProgram, "uEventCount"),
                eventCount
            )
            GLES31.glDispatchCompute((eventCount + COMPUTE_LOCAL_SIZE - 1) / COMPUTE_LOCAL_SIZE, 1, 1)
            GLES31.glMemoryBarrier(GLES31.GL_SHADER_STORAGE_BARRIER_BIT)
        }

        GLES30.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, 0)
    }

    private fun drawDisplay(
        displayNow: Int,
        mode: EventRenderer.DisplayMode,
        accumulationMs: Int,
        fadeTailMs: Int,
        tauMs: Float,
        rotation: Int,
        roi: Rect?,
        width: Int,
        height: Int
    ) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, width, height)
        GLES30.glUseProgram(displayProgram)

        GLES30.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 1, pixelStateSsbo)

        GLES30.glUniform1ui(
            GLES30.glGetUniformLocation(displayProgram, "uNow"), displayNow
        )
        GLES30.glUniform1ui(
            GLES30.glGetUniformLocation(displayProgram, "uAccumulationUs"),
            accumulationMs.coerceAtLeast(1) * 1000
        )
        GLES30.glUniform1ui(
            GLES30.glGetUniformLocation(displayProgram, "uFadeTailUs"),
            fadeTailMs.coerceAtLeast(1) * 1000
        )
        GLES30.glUniform1f(
            GLES30.glGetUniformLocation(displayProgram, "uTauMs"), tauMs.coerceAtLeast(1f)
        )
        GLES30.glUniform1i(
            GLES30.glGetUniformLocation(displayProgram, "uMode"),
            if (mode == EventRenderer.DisplayMode.ACCUMULATION) 0 else 1
        )
        GLES30.glUniform1i(
            GLES30.glGetUniformLocation(displayProgram, "uRotation"),
            ((rotation % 360) + 360) % 360
        )
        GLES30.glUniform2f(
            GLES30.glGetUniformLocation(displayProgram, "uViewport"),
            width.toFloat(), height.toFloat()
        )
        GLES30.glUniform2f(
            GLES30.glGetUniformLocation(displayProgram, "uSensorSize"),
            EventRenderer.CAM_W.toFloat(), EventRenderer.CAM_H.toFloat()
        )
        if (roi != null) {
            GLES30.glUniform1i(GLES30.glGetUniformLocation(displayProgram, "uRoiEnabled"), 1)
            GLES30.glUniform4f(
                GLES30.glGetUniformLocation(displayProgram, "uRoi"),
                roi.left.toFloat() / EventRenderer.CAM_W,
                roi.top.toFloat() / EventRenderer.CAM_H,
                roi.right.toFloat() / EventRenderer.CAM_W,
                roi.bottom.toFloat() / EventRenderer.CAM_H
            )
        } else {
            GLES30.glUniform1i(GLES30.glGetUniformLocation(displayProgram, "uRoiEnabled"), 0)
        }

        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun linkProgram(vertexSource: String, fragmentSource: String): Int {
        val vertex = compileShader(GLES30.GL_VERTEX_SHADER, vertexSource)
        val fragment = compileShader(GLES30.GL_FRAGMENT_SHADER, fragmentSource)
        val program = GLES30.glCreateProgram()
        GLES30.glAttachShader(program, vertex)
        GLES30.glAttachShader(program, fragment)
        GLES30.glLinkProgram(program)
        val linked = IntArray(1)
        GLES30.glGetProgramiv(program, GLES30.GL_LINK_STATUS, linked, 0)
        val log = GLES30.glGetProgramInfoLog(program)
        GLES30.glDeleteShader(vertex)
        GLES30.glDeleteShader(fragment)
        check(linked[0] == GLES30.GL_TRUE) { "Program link failed: $log" }
        return program
    }

    private fun linkComputeProgram(source: String): Int {
        val compute = compileShader(GLES31.GL_COMPUTE_SHADER, source)
        val program = GLES30.glCreateProgram()
        GLES30.glAttachShader(program, compute)
        GLES30.glLinkProgram(program)
        val linked = IntArray(1)
        GLES30.glGetProgramiv(program, GLES30.GL_LINK_STATUS, linked, 0)
        val log = GLES30.glGetProgramInfoLog(program)
        GLES30.glDeleteShader(compute)
        check(linked[0] == GLES30.GL_TRUE) { "Compute program link failed: $log" }
        return program
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, source)
        GLES30.glCompileShader(shader)
        val compiled = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, compiled, 0)
        val log = GLES30.glGetShaderInfoLog(shader)
        check(compiled[0] == GLES30.GL_TRUE) { "Shader compile failed: $log" }
        return shader
    }

    private fun checkGl(stage: String) {
        val error = GLES30.glGetError()
        check(error == GLES30.GL_NO_ERROR) { "$stage GL error 0x${error.toString(16)}" }
    }

    companion object {
        private const val TAG = "OpenGlEventBackend"
        private const val EGL_OPENGL_ES3_BIT_KHR = 0x40
        private const val PIXEL_COUNT = EventRenderer.CAM_W * EventRenderer.CAM_H
        private const val MAX_GPU_EVENTS = 131_072
        private const val EVENT_INTS = 2
        private const val EVENT_STRIDE_BYTES = EVENT_INTS * Int.SIZE_BYTES
        private const val COMPUTE_LOCAL_SIZE = 256

        private const val EVENT_COMPUTE_SHADER = """#version 310 es
            precision highp int;
            layout(local_size_x = 256) in;
            layout(std430, binding = 0) readonly buffer EventBuffer {
                uvec2 events[];
            };
            layout(std430, binding = 1) buffer PixelStateBuffer {
                uint pixelStates[];
            };
            uniform highp uint uEventCount;

            void main() {
                uint i = gl_GlobalInvocationID.x;
                if (i >= uEventCount) return;
                uint packed = events[i].x;
                uint timestamp = events[i].y;
                uint x = packed >> 11;
                uint y = (packed >> 1) & 1023u;
                if (x >= 1280u || y >= 720u) return;

                uint state = (timestamp << 1) | (packed & 1u);
                atomicMax(pixelStates[y * 1280u + x], state);
            }
        """

        private const val DISPLAY_VERTEX_SHADER = """#version 310 es
            precision highp float;
            out vec2 vUv;
            void main() {
                vec2 positions[4] = vec2[4](
                    vec2(-1.0, -1.0), vec2(1.0, -1.0),
                    vec2(-1.0,  1.0), vec2(1.0,  1.0)
                );
                vec2 p = positions[gl_VertexID];
                gl_Position = vec4(p, 0.0, 1.0);
                vUv = p * 0.5 + 0.5;
            }
        """

        private const val DISPLAY_FRAGMENT_SHADER = """#version 310 es
            precision highp float;
            precision highp int;
            layout(std430, binding = 1) readonly buffer PixelStateBuffer {
                uint pixelStates[];
            };
            uniform highp uint uNow;
            uniform highp uint uAccumulationUs;
            uniform highp uint uFadeTailUs;
            uniform float uTauMs;
            uniform int uMode;
            uniform int uRotation;
            uniform vec2 uViewport;
            uniform vec2 uSensorSize;
            uniform int uRoiEnabled;
            uniform vec4 uRoi;
            in vec2 vUv;
            out vec4 outColor;

            vec2 displayToSensor(vec2 d) {
                if (uRotation == 90) return vec2(d.y, 1.0 - d.x);
                if (uRotation == 180) return vec2(1.0 - d.x, 1.0 - d.y);
                if (uRotation == 270) return vec2(1.0 - d.y, d.x);
                return d;
            }

            void main() {
                vec2 d = vec2(vUv.x, 1.0 - vUv.y); // top-left display coordinates
                float sensorAspect = uSensorSize.x / uSensorSize.y;
                float imageAspect = (uRotation == 90 || uRotation == 270)
                    ? 1.0 / sensorAspect : sensorAspect;
                float viewportAspect = uViewport.x / max(uViewport.y, 1.0);

                // centreCrop in the already-rotated image coordinate system
                if (imageAspect > viewportAspect) {
                    d.x = (d.x - 0.5) * (viewportAspect / imageAspect) + 0.5;
                } else {
                    d.y = (d.y - 0.5) * (imageAspect / viewportAspect) + 0.5;
                }

                vec2 sensorUv = displayToSensor(d);
                if (any(lessThan(sensorUv, vec2(0.0))) ||
                    any(greaterThan(sensorUv, vec2(1.0)))) {
                    outColor = vec4(0.0, 0.0, 0.0, 1.0);
                    return;
                }

                ivec2 texel = ivec2(clamp(sensorUv * uSensorSize,
                    vec2(0.0), uSensorSize - vec2(1.0)));
                uint state = pixelStates[uint(texel.y) * 1280u + uint(texel.x)];
                uint timestamp = state >> 1;
                uint polarity = state & 1u;

                if (timestamp == uint(0) || timestamp == 0xffffffffu) {
                    outColor = (uMode == 0)
                        ? vec4(30.0/255.0, 37.0/255.0, 52.0/255.0, 1.0)
                        : vec4(1.0);
                } else {
                    uint ageUs = (uNow >= timestamp) ? (uNow - timestamp) : uint(0);
                    if (uMode == 0) {
                        vec4 bg = vec4(30.0/255.0, 37.0/255.0, 52.0/255.0, 1.0);
                        vec4 eventColor = (polarity == uint(1))
                            ? vec4(1.0)
                            : vec4(64.0/255.0, 126.0/255.0, 200.0/255.0, 1.0);
                        if (ageUs <= uAccumulationUs) outColor = eventColor;
                        else if (ageUs >= uAccumulationUs + uFadeTailUs) outColor = bg;
                        else {
                            float alpha = 1.0 - float(ageUs - uAccumulationUs) /
                                float(max(uFadeTailUs, uint(1)));
                            outColor = mix(bg, eventColor, alpha);
                        }
                    } else {
                        float intensity = exp(-(float(ageUs) / 1000.0) / max(uTauMs, 1.0));
                        vec3 eventColour = (polarity == uint(1))
                            ? vec3(1.0, 0.0, 0.0) : vec3(0.0, 0.0, 1.0);
                        outColor = vec4(mix(vec3(1.0), eventColour, intensity), 1.0);
                    }
                }

                if (uRoiEnabled == 1) {
                    vec2 border = 2.0 / uSensorSize;
                    bool inX = sensorUv.x >= uRoi.x && sensorUv.x <= uRoi.z;
                    bool inY = sensorUv.y >= uRoi.y && sensorUv.y <= uRoi.w;
                    bool edgeX = abs(sensorUv.x - uRoi.x) <= border.x ||
                                 abs(sensorUv.x - uRoi.z) <= border.x;
                    bool edgeY = abs(sensorUv.y - uRoi.y) <= border.y ||
                                 abs(sensorUv.y - uRoi.w) <= border.y;
                    if ((inY && edgeX) || (inX && edgeY)) outColor = vec4(1.0, 0.85, 0.0, 1.0);
                }
            }
        """
    }
}
