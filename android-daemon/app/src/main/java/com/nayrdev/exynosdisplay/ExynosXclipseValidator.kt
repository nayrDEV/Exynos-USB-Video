package com.nayrdev.exynosdisplay

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES20
import android.os.Build
import android.util.Log

/**
 * Strict startup hardware gate: exclusively permits Samsung Galaxy smartphones
 * powered by Exynos SoCs with AMD RDNA-based Xclipse GPUs (e.g. Exynos 1480 / Xclipse 530).
 * Non-Xclipse devices are rejected cleanly before initializing encoding or mirroring.
 */
object ExynosXclipseValidator {
    private const val TAG = "ExynosXclipseGate"

    private val KNOWN_EXYNOS_XCLIPSE_SOCS = mapOf(
        "s5e8845" to "Exynos 1480 (Xclipse 530)",
        "s5e8855" to "Exynos 1580 (Xclipse 540)",
        "s5e8865" to "Exynos 1680 (Xclipse)",
        "s5e9925" to "Exynos 2200 (Xclipse 920)",
        "s5e9945" to "Exynos 2400 (Xclipse 940)",
        "s5e9955" to "Exynos 2500 (Xclipse 950)"
    )

    data class ValidationResult(
        val isSupported: Boolean,
        val manufacturer: String,
        val deviceModel: String,
        val socModel: String,
        val socFriendlyName: String,
        val hardware: String,
        val gpuRenderer: String,
        val reason: String
    )

    @Volatile
    private var cachedResult: ValidationResult? = null

    fun validate(): ValidationResult {
        cachedResult?.let { return it }

        val manufacturer = Build.MANUFACTURER ?: "unknown"
        val deviceModel = Build.MODEL ?: "unknown"
        val socModel = Build.SOC_MODEL ?: "unknown"
        val hardware = Build.HARDWARE ?: "unknown"
        val boardPlatform = readSystemProperty("ro.board.platform")
        val gpuRenderer = queryEglGpuRenderer()

        val combinedSoc = "$socModel $hardware $boardPlatform".lowercase()
        val matchedKnown = KNOWN_EXYNOS_XCLIPSE_SOCS.entries.firstOrNull { (key, _) ->
            combinedSoc.contains(key)
        }?.value

        val isSamsung = manufacturer.equals("samsung", ignoreCase = true)
        val isExynosSoc = matchedKnown != null ||
            combinedSoc.contains("s5e") ||
            combinedSoc.contains("exynos") ||
            combinedSoc.contains("erd")
        val isXclipseGpu = gpuRenderer.contains("xclipse", ignoreCase = true)

        val friendly = matchedKnown ?: if (isExynosSoc) "Exynos ($socModel)" else socModel

        val (supported, reason) = when {
            !isSamsung -> false to
                "Unsupported OEM '$manufacturer'. Exclusively supports Samsung Exynos Xclipse devices."
            !isXclipseGpu -> false to
                "Unsupported GPU '$gpuRenderer'. Strictly requires an AMD RDNA-based Samsung Xclipse GPU."
            !isExynosSoc -> false to
                "Unsupported SoC '$socModel' (hw='$hardware'). Strictly requires a Samsung Exynos SoC."
            else -> true to
                "Verified Samsung $friendly + $gpuRenderer"
        }

        val result = ValidationResult(
            isSupported = supported,
            manufacturer = manufacturer,
            deviceModel = deviceModel,
            socModel = socModel,
            socFriendlyName = friendly,
            hardware = hardware,
            gpuRenderer = gpuRenderer,
            reason = reason
        )

        if (supported) {
            Log.i(TAG, "Hardware gate PASSED: ${result.reason}")
        } else {
            Log.e(TAG, "Hardware gate REJECTED: ${result.reason}")
        }

        cachedResult = result
        return result
    }

    private fun readSystemProperty(key: String): String {
        return try {
            val sp = Class.forName("android.os.SystemProperties")
            val get = sp.getMethod("get", String::class.java, String::class.java)
            (get.invoke(null, key, "") as? String) ?: ""
        } catch (_: Throwable) {
            ""
        }
    }

    private fun queryEglGpuRenderer(): String {
        val dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (dpy == EGL14.EGL_NO_DISPLAY) {
            return "EGL_NO_DISPLAY"
        }

        val version = IntArray(2)
        if (!EGL14.eglInitialize(dpy, version, 0, version, 1)) {
            return "EGL_INIT_FAILED"
        }

        var ctx = EGL14.EGL_NO_CONTEXT
        var surface = EGL14.EGL_NO_SURFACE
        return try {
            val configAttribs = intArrayOf(
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfig = IntArray(1)
            if (!EGL14.eglChooseConfig(dpy, configAttribs, 0, configs, 0, 1, numConfig, 0) ||
                numConfig[0] <= 0 || configs[0] == null
            ) {
                return "EGL_NO_CONFIG"
            }

            val ctxAttribs = intArrayOf(
                EGL14.EGL_CONTEXT_CLIENT_VERSION, 2,
                EGL14.EGL_NONE
            )
            ctx = EGL14.eglCreateContext(dpy, configs[0], EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
            if (ctx == EGL14.EGL_NO_CONTEXT) {
                return "EGL_NO_CONTEXT"
            }

            val surfAttribs = intArrayOf(
                EGL14.EGL_WIDTH, 16,
                EGL14.EGL_HEIGHT, 16,
                EGL14.EGL_NONE
            )
            surface = EGL14.eglCreatePbufferSurface(dpy, configs[0], surfAttribs, 0)
            if (surface == EGL14.EGL_NO_SURFACE) {
                return "EGL_NO_SURFACE"
            }

            if (!EGL14.eglMakeCurrent(dpy, surface, surface, ctx)) {
                return "EGL_MAKE_CURRENT_FAILED"
            }

            GLES20.glGetString(GLES20.GL_RENDERER) ?: "unknown"
        } catch (t: Throwable) {
            Log.e(TAG, "EGL probe error", t)
            "EGL_ERROR:${t.javaClass.simpleName}"
        } finally {
            EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, surface)
            if (ctx != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(dpy, ctx)
            EGL14.eglTerminate(dpy)
        }
    }
}
