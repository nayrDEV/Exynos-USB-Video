package com.nayrdev.exynosdisplay

import android.content.Intent
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build

/**
 * Shared Android utility helpers eliminating duplicated Intent / AudioManager lookups.
 */
@Suppress("DEPRECATION")
fun Intent?.getUsbAccessoryExtra(): UsbAccessory? {
    if (this == null) return null
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        getParcelableExtra(UsbManager.EXTRA_ACCESSORY, UsbAccessory::class.java)
    } else {
        getParcelableExtra(UsbManager.EXTRA_ACCESSORY)
    }
}

private val BT_AUDIO_OUTPUT_TYPES = intArrayOf(
    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
    AudioDeviceInfo.TYPE_BLE_HEADSET,
    AudioDeviceInfo.TYPE_BLE_SPEAKER,
    AudioDeviceInfo.TYPE_HEARING_AID
)

fun AudioManager.findConnectedBluetoothOutput(): AudioDeviceInfo? {
    val devs = getDevices(AudioManager.GET_DEVICES_OUTPUTS)
    for (t in BT_AUDIO_OUTPUT_TYPES) {
        val match = devs.firstOrNull { it.type == t }
        if (match != null) return match
    }
    return null
}

fun AudioManager.findConnectedBluetoothName(): String? {
    val bt = findConnectedBluetoothOutput() ?: return null
    val name = bt.productName?.toString()?.trim()
    return if (!name.isNullOrEmpty()) name else "Bluetooth Audio"
}
