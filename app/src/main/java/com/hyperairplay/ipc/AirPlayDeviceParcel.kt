package com.hyperairplay.ipc

import android.os.Parcel
import android.os.Parcelable
import com.hyperairplay.discovery.AirPlayDevice

data class AirPlayDeviceParcel(
    val id: String,
    val name: String,
    val host: String,
    val port: Int,
    val model: String,
    val manufacturer: String,
    val compatible: Boolean
) : Parcelable {

    constructor(parcel: Parcel) : this(
        id = parcel.readString().orEmpty(),
        name = parcel.readString().orEmpty(),
        host = parcel.readString().orEmpty(),
        port = parcel.readInt(),
        model = parcel.readString().orEmpty(),
        manufacturer = parcel.readString().orEmpty(),
        compatible = parcel.readInt() != 0
    )

    override fun writeToParcel(dest: Parcel, flags: Int) {
        dest.writeString(id)
        dest.writeString(name)
        dest.writeString(host)
        dest.writeInt(port)
        dest.writeString(model)
        dest.writeString(manufacturer)
        dest.writeInt(if (compatible) 1 else 0)
    }

    override fun describeContents(): Int = 0

    companion object {
        @JvmField
        val CREATOR: Parcelable.Creator<AirPlayDeviceParcel> =
            object : Parcelable.Creator<AirPlayDeviceParcel> {
                override fun createFromParcel(source: Parcel): AirPlayDeviceParcel =
                    AirPlayDeviceParcel(source)

                override fun newArray(size: Int): Array<AirPlayDeviceParcel?> = arrayOfNulls(size)
            }

        fun from(d: AirPlayDevice): AirPlayDeviceParcel = AirPlayDeviceParcel(
            id = d.id,
            name = d.name,
            host = d.host,
            port = d.port,
            model = d.model,
            manufacturer = d.manufacturer,
            compatible = d.isCompatible
        )
    }
}
