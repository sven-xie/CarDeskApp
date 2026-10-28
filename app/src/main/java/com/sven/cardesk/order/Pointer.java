package com.sven.cardesk.order;

public final class Pointer {

    /**
     * 从客户端接收到的 pointer id。
     */
    private final long id;

    /**
     * 本地 pointer id，使用尽可能小的值以填充 {@link android.view.MotionEvent.PointerProperties PointerProperties}。
     */
    private final int localId;

    private Point point;
    private float pressure;
    private boolean up;

    public Pointer(long id, int localId) {
        this.id = id;
        this.localId = localId;
    }

    public long getId() {
        return id;
    }

    public int getLocalId() {
        return localId;
    }

    public Point getPoint() {
        return point;
    }

    public void setPoint(Point point) {
        this.point = point;
    }

    public float getPressure() {
        return pressure;
    }

    public void setPressure(float pressure) {
        this.pressure = pressure;
    }

    public boolean isUp() {
        return up;
    }

    public void setUp(boolean up) {
        this.up = up;
    }

}
