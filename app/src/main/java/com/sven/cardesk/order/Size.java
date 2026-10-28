package com.sven.cardesk.order;

import android.graphics.Rect;

import java.util.Objects;

public final class Size {

    private final int width;
    private final int height;

    public Size(int width, int height) {
        this.width = width;
        this.height = height;
    }

    public int getWidth() {
        return width;
    }

    public int getHeight() {
        return height;
    }

    public int getMax() {
        return Math.max(width, height);
    }

    public int getMin() {
        return Math.min(width, height);
    }

    public Size rotate() {
        return new Size(height, width);
    }

    public Size limit(int maxSize) {
        assert maxSize >= 0 : "Max size may not be negative";
//        assert maxSize % 8 == 0 : "Max size must be a multiple of 8";

        if (maxSize == 0) {
            // 不限制
            return this;
        }

        boolean portrait = height > width;
        int major = portrait ? height : width;
        if (major <= maxSize) {
            return this;
        }

        int minor = portrait ? width : height;

        int newMinor = maxSize;
        int newMajor = Math.round(newMinor * major * 1f / minor);
        // 对齐到 16（编码友好）
        newMajor = newMajor & ~15;
        newMinor = newMinor & ~15;

        int w = portrait ? newMinor : newMajor;
        int h = portrait ? newMajor : newMinor;
        return new Size(w, h);
    }

    /**
     * 将该尺寸的宽高都取整为 8 的倍数（许多编码器有此要求）。
     *
     * @return 取整后的尺寸。
     */
    public Size round8() {
        if (isMultipleOf8()) {
            // 已经是 8 的倍数
            return this;
        }

        boolean portrait = height > width;
        int major = portrait ? height : width;
        int minor = portrait ? width : height;

        major &= ~7; // 向下取整，避免超出原始尺寸
        minor = (minor + 4) & ~7; // 四舍五入到最近值，尽量减小宽高比失真
        if (minor > major) {
            minor = major;
        }

        int w = portrait ? minor : major;
        int h = portrait ? major : minor;
        return new Size(w, h);
    }

    public boolean isMultipleOf8() {
        return (width & 7) == 0 && (height & 7) == 0;
    }

    public Rect toRect() {
        return new Rect(0, 0, width, height);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (o == null || getClass() != o.getClass()) {
            return false;
        }
        Size size = (Size) o;
        return width == size.width && height == size.height;
    }

    @Override
    public int hashCode() {
        return Objects.hash(width, height);
    }

    @Override
    public String toString() {
        return width + "x" + height;
    }
}
