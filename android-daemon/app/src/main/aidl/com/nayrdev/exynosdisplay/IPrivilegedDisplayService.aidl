package com.nayrdev.exynosdisplay;

import android.view.Surface;
import com.nayrdev.exynosdisplay.DisplayMetricsInfo;

interface IPrivilegedDisplayService {
    /**
     * Reads native Display 0 dimensions, rotation, and active refresh rate WITHOUT altering resolution.
     */
    DisplayMetricsInfo getNativeDisplayInfo() = 1;

    /**
     * Starts zero-copy screen mirroring of Display 0 directly onto the MediaCodec input Surface.
     * Returns 0 on success or negative error code.
     */
    int startMirroring(in Surface encoderSurface, int width, int height) = 2;

    /**
     * Stops mirroring and releases the VirtualDisplay / SurfaceControl display handle.
     */
    void stopMirroring() = 3;

    /**
     * Injects mouse or touch MotionEvent into Display 0 (native mirrored screen).
     */
    void injectMouseEvent(
        int action,
        int buttons,
        int flags,
        int normX,
        int normY,
        int vscroll,
        int hscroll,
        int displayWidth,
        int displayHeight
    ) = 4;

    /**
     * Injects keyboard KeyEvent into Display 0.
     */
    void injectKeyEvent(int action, int repeat, int androidKeyCode, int metaState) = 5;

    /**
     * Switches display mode:
     *   0 = Native orientation & DPI
     *   1 = 16:9 SmartView (1920x1080 landscape, native DPI)
     *   2 = Custom Desktop (1920x1080 landscape, 260 DPI One UI Tablet UI + freeform)
     * Returns 0 on success.
     */
    int setDisplayMode(int mode) = 6;

    /**
     * Always restores native display size, density, rotation, and freeform flags.
     */
    void restoreNativeDisplay() = 7;

    /**
     * Cleanly terminates the Shizuku UserService process.
     */
    void destroy() = 16777114;
}
