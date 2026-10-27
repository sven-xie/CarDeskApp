package com.sven.cardesk.order;

import android.view.MotionEvent;


import java.util.concurrent.ConcurrentHashMap;

public class OldPointersState {

    private final int MAX_POINTERS = 10;

    private final ConcurrentHashMap<Integer, OldPointer> pointers = new ConcurrentHashMap<>();
    public final MotionEvent.PointerProperties[] pointerProperties = new MotionEvent.PointerProperties[MAX_POINTERS];
    public final MotionEvent.PointerCoords[] pointerCoords = new MotionEvent.PointerCoords[MAX_POINTERS];

    public OldPointersState() {
        // 初始化指针
        for (int i = 0; i < MAX_POINTERS; ++i) {
            MotionEvent.PointerProperties props = new MotionEvent.PointerProperties();
            props.toolType = MotionEvent.TOOL_TYPE_FINGER;
            pointerProperties[i] = props;

            MotionEvent.PointerCoords coords = new MotionEvent.PointerCoords();
            coords.orientation = 0;
            coords.size = 1f;
            coords.pressure = 1f;
            pointerCoords[i] = coords;
        }
    }

    public OldPointer newPointer(int pointerId, long now) {
        for (int i = 0; i < MAX_POINTERS; i++) {
            if (isLocalIdAvailable(i)) {
                OldPointer pointer = new OldPointer(i, now);
                pointers.put(pointerId, pointer);
                return pointer;
            }
        }
        return null;
    }

    public OldPointer get(int pointerId) {
        return pointers.get(pointerId);
    }

    private boolean isLocalIdAvailable(int localId) {
        for (OldPointer value : pointers.values()) if (value.id == localId) return false;
        return true;
    }

    public void remove(int pointerId) {
        pointers.remove(pointerId);
    }

    public int update() {
        int i = 0;
        for (OldPointer value : pointers.values()) {
            pointerProperties[i].id = value.id;
            pointerCoords[i].x = value.x;
            pointerCoords[i].y = value.y;
            i++;
        }
        return i;
    }
}
