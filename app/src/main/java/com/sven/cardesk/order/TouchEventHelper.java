package com.sven.cardesk.order;

import android.os.SystemClock;
import android.view.InputDevice;
import android.view.MotionEvent;

import com.sven.cardesk.core.base.CommonLogUtils;

import java.util.ArrayList;
import java.util.List;

public class TouchEventHelper {

    private static final int DEFAULT_DEVICE_ID = 0;
    private static long lastTouchDown;
    private static long lastInjectedEventTime;
    private static final PointersState pointersState = new PointersState();
    private static final MotionEvent.PointerProperties[] pointerProperties = new MotionEvent.PointerProperties[PointersState.MAX_POINTERS];
    private static final MotionEvent.PointerCoords[] pointerCoords = new MotionEvent.PointerCoords[PointersState.MAX_POINTERS];

    static {
        initPointers();
    }


    public static void initPointers() {
        for (int i = 0; i < PointersState.MAX_POINTERS; ++i) {
            MotionEvent.PointerProperties props = new MotionEvent.PointerProperties();
            props.toolType = MotionEvent.TOOL_TYPE_FINGER;

            MotionEvent.PointerCoords coords = new MotionEvent.PointerCoords();
            coords.orientation = 0;
            coords.size = 1.0F;
            coords.pressure = 1.0F;

            pointerProperties[i] = props;
            pointerCoords[i] = coords;
        }
    }


    public static MyTouchBean handleTouch(String touchDataStr) {
        String[] itemSplit = touchDataStr.split(";");
        if (itemSplit.length == 0) {
            return null;
        }
        MyTouchBean myTouchBean = new MyTouchBean();
        myTouchBean.setKey(MyTouchBean.KEY_TYPE_FINGER);
        List<MyTouchItemBean> list = new ArrayList<>();

        for (String item : itemSplit) {
            String[] split = item.split("_");
            if (split.length == 6) {
                int action = Integer.parseInt(split[0]);
                int pointerId = Integer.parseInt(split[1]);
                float x = Float.parseFloat(split[2]);
                float y = Float.parseFloat(split[3]);
                int offTime = Integer.parseInt(split[4]);
                int windowUUID = Integer.parseInt(split[5]);

                if (x > 0.99F) {
                    x = 0.99F;
                }

                if (y > 0.99F) {
                    y = 0.99F;
                }
                myTouchBean.setAction(action);
                myTouchBean.setWindowUUID(windowUUID);
                list.add(new MyTouchItemBean(
                        action,
                        pointerId,
                        x,
                        y,
                        offTime));
            }
        }
        myTouchBean.setList(list);
        return myTouchBean;
    }

    public static MotionEvent handleTouch(MyTouchBean myTouchBean) {
        long now = SystemClock.uptimeMillis();
        int source = InputDevice.SOURCE_TOUCHSCREEN;
        int buttons = 0;

        List<MyTouchItemBean> list = myTouchBean.getList();
        if (list == null || list.isEmpty()) {
            return null;
        }

        int pointerCount = list.size();
        int action = myTouchBean.getAction();
        int actionIndex = 0;

        // 准备指针数据数组
        MotionEvent.PointerProperties[] pointerProperties =
                new MotionEvent.PointerProperties[pointerCount];
        MotionEvent.PointerCoords[] pointerCoords =
                new MotionEvent.PointerCoords[pointerCount];

        // 初始化数组
        for (int i = 0; i < pointerCount; i++) {
            pointerProperties[i] = new MotionEvent.PointerProperties();
            pointerCoords[i] = new MotionEvent.PointerCoords();
        }

        for (int i = 0; i < pointerCount; i++) {
            MyTouchItemBean touchItemBean = list.get(i);
            int pointerId = touchItemBean.getPointerId();

            // 设置指针属性
            pointerProperties[i].id = i; // 重要：使用实际的pointerId，不是索引
            pointerProperties[i].toolType = MotionEvent.TOOL_TYPE_FINGER;

            // 设置坐标
            pointerCoords[i].x = touchItemBean.getX();
            pointerCoords[i].y = touchItemBean.getY();
            pointerCoords[i].pressure = 1.0f;
            pointerCoords[i].size = 1.0f;

            int itemAction = touchItemBean.getAction();

            // 记录第一个DOWN的指针作为主指针
            if (itemAction == MotionEvent.ACTION_DOWN) {
                lastTouchDown = now;
            }

            // 如果是多指的DOWN/UP事件，记录actionIndex
            if (touchItemBean.getAction() == MotionEvent.ACTION_POINTER_DOWN ||
                    touchItemBean.getAction() == MotionEvent.ACTION_POINTER_UP) {
                // 这里的actionIndex就是当前的pointerIndex
                actionIndex = i;
            }
        }

        if (pointerCount > 1) {
            // 检查是否有特殊的指针动作（POINTER_DOWN或POINTER_UP）
            if (action == MotionEvent.ACTION_POINTER_DOWN) {
                action = MotionEvent.ACTION_POINTER_DOWN | (actionIndex << MotionEvent.ACTION_POINTER_INDEX_SHIFT);
            } else if (action == MotionEvent.ACTION_POINTER_UP) {
                action = MotionEvent.ACTION_POINTER_UP | (actionIndex << MotionEvent.ACTION_POINTER_INDEX_SHIFT);
            }
        }

        // 计算事件时间（使用第一个item的offsetTime）
        int offsetTime = list.get(0).getOffTime();
        long downTime = lastTouchDown;
        long eventTimeWithOffset = downTime + offsetTime;
        // 如果计算出的时间落后于系统当前时间，强制同步
        if (eventTimeWithOffset <= lastInjectedEventTime) {
            eventTimeWithOffset = lastInjectedEventTime + 1;
        }
        lastInjectedEventTime = eventTimeWithOffset;

        // 创建MotionEvent
        MotionEvent event = MotionEvent.obtain(
                downTime,                   // downTime
                eventTimeWithOffset,        // eventTime
                action,                     // action (包含指针索引)
                pointerCount,               // pointerCount
                pointerProperties,          // pointerProperties
                pointerCoords,              // pointerCoords
                0,                          // metaState
                buttons,                    // buttonState
                1.0f,                       // xPrecision
                1.0f,                       // yPrecision
                DEFAULT_DEVICE_ID,          // deviceId
                0,                          // edgeFlags
                source,                     // source
                0                           // flags
        );

        return event;
    }


    public static MotionEvent translateEvent(MotionEvent originalEvent, float videoWidth, float videoHeight) {
        int pointerCount = originalEvent.getPointerCount();

        // 获取指针属性
        MotionEvent.PointerProperties[] pointerProperties =
                new MotionEvent.PointerProperties[pointerCount];
        for (int i = 0; i < pointerCount; i++) {
            pointerProperties[i] = new MotionEvent.PointerProperties();
            originalEvent.getPointerProperties(i, pointerProperties[i]);
        }

        // 获取并修改坐标
        MotionEvent.PointerCoords[] pointerCoords =
                new MotionEvent.PointerCoords[pointerCount];
        for (int i = 0; i < pointerCount; i++) {
            pointerCoords[i] = new MotionEvent.PointerCoords();
            originalEvent.getPointerCoords(i, pointerCoords[i]);
            // 修改坐标
            pointerCoords[i].x *= videoWidth;
            pointerCoords[i].y *= videoHeight;
        }

        // 创建新的事件
        return MotionEvent.obtain(
                originalEvent.getDownTime(),
                originalEvent.getEventTime(),
                originalEvent.getAction(),
                pointerCount,
                pointerProperties,
                pointerCoords,
                originalEvent.getMetaState(),
                originalEvent.getButtonState(),
                originalEvent.getXPrecision(),
                originalEvent.getYPrecision(),
                originalEvent.getDeviceId(),
                originalEvent.getEdgeFlags(),
                originalEvent.getSource(),
                originalEvent.getFlags()
        );
    }


    public static MotionEvent handleTouch(
            int actionTemp,
            float x,
            float y,
            int pointerId,
            int offsetTime,
            int displayId
    ) {
        int action = actionTemp;
        long now = SystemClock.uptimeMillis();
        int pointerIndex = pointersState.getPointerIndex(pointerId);
        if (pointerIndex == -1) {
            CommonLogUtils.logI("Too many pointers for touch event");
            return null;
        }
        Pointer pointer = pointersState.get(pointerIndex);
        pointer.setPoint(new Point((int) x, (int) y));
        pointer.setPressure(1F);


        // POINTER_ID_GENERIC_FINGER, POINTER_ID_VIRTUAL_FINGER or real touch from device
        pointerProperties[pointerIndex].toolType = MotionEvent.TOOL_TYPE_FINGER;
        int source = InputDevice.SOURCE_TOUCHSCREEN;
        // Buttons must not be set for touch events
        int buttons = 0;
        pointer.setUp(action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP);

        int pointerCount = pointersState.update(pointerProperties, pointerCoords);
        if (pointerCount == 1) {
            if (action == MotionEvent.ACTION_DOWN) {
                lastTouchDown = now;
            }
        } else {
            // secondary pointers must use ACTION_POINTER_* ORed with the pointerIndex
            if (action == MotionEvent.ACTION_POINTER_UP) {
                action = MotionEvent.ACTION_POINTER_UP | (pointerIndex << MotionEvent.ACTION_POINTER_INDEX_SHIFT);
            } else if (action == MotionEvent.ACTION_POINTER_DOWN) {
                action = MotionEvent.ACTION_POINTER_DOWN | (pointerIndex << MotionEvent.ACTION_POINTER_INDEX_SHIFT);
            }
        }

        // offsetTime 这里需要用offsetTime；不然会出现惯性滑动不丝滑
        MotionEvent event = MotionEvent.obtain(lastTouchDown, lastTouchDown + offsetTime, action, pointerCount, pointerProperties, pointerCoords, 0, buttons, 1f, 1f,
                DEFAULT_DEVICE_ID, 0, source, 0);
        return event;
    }


    private static final OldPointersState oldPointersState = new OldPointersState();

    public static MotionEvent handleTouchForOld(
            int actionTemp,
            float x,
            float y,
            int pointerId,
            int offsetTime,
            int displayId
    ) {
        OldPointer pointer = oldPointersState.get(pointerId);
        int action = actionTemp;
        long now = SystemClock.uptimeMillis();
        if (pointer == null) {
            if (action != MotionEvent.ACTION_DOWN) {
                return null;
            }
            pointer = oldPointersState.newPointer(pointerId, now);
        }

        if (pointer == null) {
            return null;
        }

        pointer.x = x;
        pointer.y = y;

        int pointerCount = oldPointersState.update();

        if (action == MotionEvent.ACTION_UP) {
            oldPointersState.remove(pointerId);
            if (pointerCount > 1) {
                action = MotionEvent.ACTION_POINTER_UP |
                        (pointer.id << MotionEvent.ACTION_POINTER_INDEX_SHIFT);
            }
        } else if (action == MotionEvent.ACTION_DOWN) {
            if (pointerCount > 1) {
                action = MotionEvent.ACTION_POINTER_DOWN |
                        (pointer.id << MotionEvent.ACTION_POINTER_INDEX_SHIFT);
            }
        }

        MotionEvent event = MotionEvent.obtain(
                pointer.downTime,
                pointer.downTime + offsetTime,
                action,
                pointerCount,
                oldPointersState.pointerProperties,
                oldPointersState.pointerCoords,
                0,
                0,
                1f,
                1f,
                0,
                0,
                InputDevice.SOURCE_TOUCHSCREEN,
                0
        );
        return event;
    }
}
