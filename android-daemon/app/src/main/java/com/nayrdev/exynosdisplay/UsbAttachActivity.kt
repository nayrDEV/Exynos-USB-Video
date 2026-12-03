package com.nayrdev.exynosdisplay

import android.app.Activity
import android.content.Intent
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.widget.Toast

/**
 * Transparent 0ms trigger activity invoked automatically by Android OS when the
 * Linux host completes the AOA 2.0 handshake (CustomDeX / ExynosXclipseReceiver).
 *
 * Enforces the strict Exynos Xclipse hardware gate, launches MirrorForegroundService
 * with the attached UsbAccessory, and exits immediately with zero UI disruption.
 */
class UsbAttachActivity : Activity() {
    companion object {
        private const val TAG = "UsbAttachActivity"
    }

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val gate = ExynosXclipseValidator.validate()
        if (!gate.isSupported) {
            Log.e(TAG, "Hardware gate rejected USB attach: ${gate.reason}")
            Toast.makeText(this, "Exynos Xclipse Display: ${gate.reason}", Toast.LENGTH_LONG).show()
            finish()
            return
        }

        val accessory: UsbAccessory? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(UsbManager.EXTRA_ACCESSORY, UsbAccessory::class.java)
        } else {
            intent?.getParcelableExtra(UsbManager.EXTRA_ACCESSORY)
        }

        if (accessory != null) {
            Log.i(TAG, "AOA 2.0 accessory attached: ${accessory.manufacturer} / ${accessory.model}")
            val svcIntent = Intent(this, MirrorForegroundService::class.java).apply {
                action = MirrorForegroundService.ACTION_START_ACCESSORY
                putExtra(UsbManager.EXTRA_ACCESSORY, accessory)
            }
            startForegroundService(svcIntent)
        } else {
            Log.w(TAG, "Launched without EXTRA_ACCESSORY")
        }

        finish()
    }
}
