package com.nayrdev.exynosdisplay

import android.os.Parcel
import android.os.Parcelable

/**
 * Native display geometry read from Display 0 without altering phone resolution.
 */
data class DisplayMetricsInfo(
    val width: Int,
    val height: Int,
    val refreshRate: Int,
    val rotation: Int,
    val densityDpi: Int
) : Parcelable {
    constructor(parcel: Parcel) : this(
        width = parcel.readInt(),
        height = parcel.readInt(),
        refreshRate = parcel.readInt(),
        rotation = parcel.readInt(),
        densityDpi = parcel.readInt()
    )

    override fun writeToParcel(parcel: Parcel, flags: Int) {
        parcel.writeInt(width)
        parcel.writeInt(height)
        parcel.writeInt(refreshRate)
        parcel.writeInt(rotation)
        parcel.writeInt(densityDpi)
    }

    override fun describeContents(): Int = 0

    companion object CREATOR : Parcelable.Creator<DisplayMetricsInfo> {
        override fun createFromParcel(parcel: Parcel): DisplayMetricsInfo = DisplayMetricsInfo(parcel)
        override fun newArray(size: Int): Array<DisplayMetricsInfo?> = arrayOfNulls(size)
    }
}
