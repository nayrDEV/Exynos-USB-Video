package com.nayrdev.exynosdisplay;

import android.os.ParcelFileDescriptor;
import android.view.Surface;
import com.nayrdev.exynosdisplay.DisplayMetricsInfo;

interface IPrivilegedDisplayService {
    /**
     * Reads native Display 0 dimensions, rotation, and active refresh rate WITHOUT altering resolution.
     */
    DisplayMetricsInfo getNativeDisplayInfo() = 1;

    /**
     * Starts zero-copy screen mirroring of Display 0 directly onto the MediaCodec input Surface
     * at the requested target refresh rate (e.g. 120 Hz).
     * Returns 0 on success or negative error code.
     */
    int startMirroring(in Surface encoderSurface, int width, int height, int refreshRate) = 2;

    /**
     * Stops mirroring and releases the VirtualDisplay / SurfaceControl display handle.
     */
    void stopMirroring() = 3;

    /**
     * Injects mouse or touch MotionEvent into Display 0 (native mirrored screen).
     * Marked oneway so high-polling-rate mouse movement never blocks the USB RX thread.
     */
    oneway void injectMouseEvent(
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
     * Injects keyboard KeyEvent into Display 0 asynchronously.
     */
    oneway void injectKeyEvent(int action, int repeat, int androidKeyCode, int metaState) = 5;

    /**
     * Toggles SmartView-style 16:9 (1920x1080 landscape) vs native orientation.
     * Returns 0 on success.
     */
    int setAspectMode(boolean force16x9) = 6;

    /**
     * Restores native display size and unlocks rotation.
     */
    void restoreNativeDisplay() = 7;

    /**
     * Captures uncompressed studio LPCM system audio via REMOTE_SUBMIX (uid=2000)
     * and writes a 12-byte exd_audio_config_t header followed by 5ms stereo PCM chunks to writePipe.
     * Returns 0 on success, negative error code on failure.
     */
    int startAudioCapture(in ParcelFileDescriptor writePipe, boolean preferFloat) = 8;

    /**
     * Stops system audio capture and releases AudioRecord / REMOTE_SUBMIX cleanly.
     */
    void stopAudioCapture() = 9;

    /**
     * Prevents phone screen from turning off while plugged in and mirroring; restores original setting when false.
     */
    void setKeepScreenAwake(boolean keepAwake) = 10;

    /**
     * Switches Samsung media audio output route:
     *   -1 = AUTO (restore OS default), 0 = USB PC (REMOTE_SUBMIX),
     *    1 = PHONE (BUILTIN_SPEAKER), 2 = BLUETOOTH (A2DP / BLE).
     * Returns 0 on success or negative error code (e.g. -2 if Bluetooth requested while disconnected).
     */
    int setAudioOutputRoute(int routeMode) = 11;

    /**
     * Returns the connected Bluetooth audio output product name (via uid=2000), or null if disconnected.
     */
    String getConnectedBluetoothAudioName() = 12;

    /**
     * Locks Display 0 to its peak native refresh rate (e.g. 120 Hz) during mirroring so Samsung
     * Adaptive Refresh Rate does not bounce 120 <-> 60 Hz when moving a mouse.
     * Pass targetHz <= 0 to restore original system settings cleanly.
     */
    void setLockRefreshRate(int targetHz) = 13;

    /**
     * Starts native Google AOSP Desktop Mode on an independent secondary VirtualDisplay
     * (e.g. 1920x1080 @ 200 DPI) with system decorations, freeform windowing, and automatic
     * mouse/keyboard routing to the new virtual displayId.
     * Returns the created virtual displayId (> 0) on success, or a negative error code.
     */
    int startAospDesktop(in Surface encoderSurface, int width, int height, int densityDpi) = 14;

    /**
     * Dismisses a stuck RecentsActivity (3 vertical bars overview) on the active AOSP Desktop display.
     * Returns true if a Recents task was found and closed.
     */
    boolean dismissDesktopRecents() = 15;

    /**
     * Turns the physical phone AMOLED panel (Display 0) OFF (false) or ON (true) via SurfaceControl
     * while keeping PowerManager awake and external AOSP Desktop streaming active.
     * Automatically restored to true on stop/disconnect.
     */
    int setPhoneScreenPower(boolean screenOn) = 16;

    /**
     * Returns [taskId, left, top, right, bottom] if RecentsActivity (3 vertical bars) is currently
     * visible on the active AOSP Desktop display, or null otherwise.
     */
    int[] getDesktopRecentsBounds() = 17;

    /**
     * Brings the app menu Activity back to Display 0 via uid=2000 shell (exempt from BAL).
     */
    oneway void bringAppMenuToDisplay0(String componentName) = 18;

    /**
     * Enables (true = constant 120/60 FPS) or disables (false = on-demand for heavy emulators)
     * the 1x1 SurfaceControl frame pacer live without interrupting the active video stream.
     */
    void setFramePacerEnabled(boolean enabled) = 19;

    /**
     * Cleanly terminates the Shizuku UserService process.
     */
    void destroy() = 16777114;
}
