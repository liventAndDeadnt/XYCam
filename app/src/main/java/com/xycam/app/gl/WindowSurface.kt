package com.xycam.app.gl

import android.opengl.EGL14
import android.opengl.EGLSurface
import android.view.Surface

class WindowSurface(
    private val eglCore: EglCore,
    private val surface: Surface,
    private val releaseSurfaceOnClose: Boolean = false
) {
    private var eglSurface: EGLSurface = eglCore.createWindowSurface(surface)

    val width: Int
        get() = if (eglSurface != EGL14.EGL_NO_SURFACE) {
            eglCore.querySurface(eglSurface, EGL14.EGL_WIDTH)
        } else 0

    val height: Int
        get() = if (eglSurface != EGL14.EGL_NO_SURFACE) {
            eglCore.querySurface(eglSurface, EGL14.EGL_HEIGHT)
        } else 0

    fun makeCurrent() {
        if (eglSurface != EGL14.EGL_NO_SURFACE) {
            eglCore.makeCurrent(eglSurface)
        }
    }

    fun setPresentationTime(nsecs: Long) {
        if (eglSurface != EGL14.EGL_NO_SURFACE) {
            eglCore.setPresentationTime(eglSurface, nsecs)
        }
    }

    fun swapBuffers(): Boolean {
        if (eglSurface == EGL14.EGL_NO_SURFACE) return false
        return eglCore.swapBuffers(eglSurface)
    }

    fun release() {
        if (eglSurface != EGL14.EGL_NO_SURFACE) {
            eglCore.releaseSurface(eglSurface)
            eglSurface = EGL14.EGL_NO_SURFACE
        }
        if (releaseSurfaceOnClose) {
            surface.release()
        }
    }
}
