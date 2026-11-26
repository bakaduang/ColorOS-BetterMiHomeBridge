package com.miui.circulate.device.api;

import android.os.Parcel;
import android.os.Parcelable;

/**
 * Wire copy of the MiLink {@code DeviceInfo} (parcel version 2) that MiHome's card service reads.
 * MiHome resolves the class by name with its own CREATOR, so the name and byte layout must stay exactly as is.
 * The first three strings are read as non-null; a null there crashes the MiHome process.
 */
public final class DeviceInfo implements Parcelable {
    private final String id, category, deviceType, title, subtitle, homeId;

    public DeviceInfo(String id, String category, String deviceType, String title, String subtitle, String homeId) {
        if (id == null || id.isEmpty() || category == null || category.isEmpty() || deviceType == null || deviceType.isEmpty())
            throw new IllegalArgumentException("DeviceInfo requires id, category and deviceType");
        this.id = id; this.category = category; this.deviceType = deviceType;
        this.title = title == null ? "" : title; this.subtitle = subtitle == null ? "" : subtitle; this.homeId = homeId == null ? "" : homeId;
    }

    @Override public int describeContents() { return 0; }

    @Override public void writeToParcel(Parcel parcel, int flags) {
        int start = parcel.dataPosition();
        parcel.writeInt(0);
        parcel.writeInt(2);
        parcel.writeString(id); parcel.writeString(category); parcel.writeString(deviceType);
        parcel.writeString(title); parcel.writeString(subtitle);
        parcel.writeString(""); parcel.writeInt(1);                              // icon, state
        parcel.writeString(""); parcel.writeString("");                          // accountId, mac
        parcel.writeString(""); parcel.writeString(""); parcel.writeString("");  // battery, ssid, privateData
        parcel.writeLong(System.currentTimeMillis()); parcel.writeInt(0); parcel.writeLong(0L); // updateTime, priority, pinTime
        parcel.writeString(""); parcel.writeString(""); parcel.writeInt(0);      // pinIcon, localAccountId, serialNum
        parcel.writeString(homeId); parcel.writeString("");                      // homeId, ownerId
        int end = parcel.dataPosition();
        parcel.setDataPosition(start);
        parcel.writeInt(end - start);
        parcel.setDataPosition(end);
    }

    public static final Creator<DeviceInfo> CREATOR = new Creator<>() {
        @Override public DeviceInfo createFromParcel(Parcel parcel) { throw new UnsupportedOperationException("Write-only wire copy"); }
        @Override public DeviceInfo[] newArray(int size) { return new DeviceInfo[size]; }
    };
}
