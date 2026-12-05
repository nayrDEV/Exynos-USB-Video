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
     * Cleanly terminates the Shizuku UserService process.
     */
    void destroy() = 16777114;
}
