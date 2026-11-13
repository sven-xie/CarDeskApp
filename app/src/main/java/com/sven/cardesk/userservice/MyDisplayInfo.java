package com.sven.cardesk.userservice;

import android.os.Parcel;
import android.os.Parcelable;

public final class MyDisplayInfo implements Parcelable {
    private final int displayId;
    private final int displayWidth;
    private final int displayHeight;
    private final int rotation;
    private final int layerStack;
    private final int flags;
    private final int dpi;

    public MyDisplayInfo(int displayId, int displayWidth, int displayHeight, int rotation, int layerStack, int flags, int dpi) {
        this.displayId = displayId;
        this.displayWidth = displayWidth;
        this.displayHeight = displayHeight;
        this.rotation = rotation;
        this.layerStack = layerStack;
        this.flags = flags;
        this.dpi = dpi;
    }


    protected MyDisplayInfo(Parcel in) {
        displayId = in.readInt();
        displayWidth = in.readInt();
        displayHeight = in.readInt();
        rotation = in.readInt();
        layerStack = in.readInt();
        flags = in.readInt();
        dpi = in.readInt();
    }

    @Override
    public void writeToParcel(Parcel dest, int flags) {
        dest.writeInt(displayId);
        dest.writeInt(displayWidth);
        dest.writeInt(displayHeight);
        dest.writeInt(rotation);
        dest.writeInt(layerStack);
        dest.writeInt(flags);
        dest.writeInt(dpi);
    }

    @Override
    public int describeContents() {
        return 0;
    }

    public static final Creator<MyDisplayInfo> CREATOR = new Creator<MyDisplayInfo>() {
        @Override
        public MyDisplayInfo createFromParcel(Parcel in) {
            return new MyDisplayInfo(in);
        }

        @Override
        public MyDisplayInfo[] newArray(int size) {
            return new MyDisplayInfo[size];
        }
    };

    public int getDisplayId() {
        return displayId;
    }

    public int getDisplayWidth() {
        return displayWidth;
    }

    public int getDisplayHeight() {
        return displayHeight;
    }

    public int getRotation() {
        return rotation;
    }

    public int getLayerStack() {
        return layerStack;
    }

    public int getFlags() {
        return flags;
    }

    public int getDpi() {
        return dpi;
    }

    @Override
    public String toString() {
        return "MyDisplayInfo{" +
                "displayId=" + displayId +
                ", displayWidth=" + displayWidth +
                ", displayHeight=" + displayHeight +
                ", rotation=" + rotation +
                ", layerStack=" + layerStack +
                ", flags=" + flags +
                ", dpi=" + dpi +
                '}';
    }
}
