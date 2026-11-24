package com.sven.cardesk.core.base;

import android.graphics.drawable.Drawable;

import androidx.core.content.ContextCompat;

import com.sven.cardesk.core.system.AppExit;
import com.sven.cardesk.utils.Utils;

public class CommonUtils {

    public static int getColor(int color) {
        return ContextCompat.getColor(Utils.getContext(), color);
    }

    public static String getString(int string) {
        return Utils.getContext().getString(string);
    }

    public static Drawable getDrawable(int drawable) {
        return ContextCompat.getDrawable(Utils.getContext(), drawable);
    }

    public static int getDimen(int dimen) {
        return Utils.getContext().getResources().getDimensionPixelSize(dimen);
    }


    public static void exitApp() {
        // 兼容旧调用点：统一走 AppExit，停止全部 Service / Activity 并结束进程。
        AppExit.INSTANCE.exit(Utils.getContext());
    }
}
