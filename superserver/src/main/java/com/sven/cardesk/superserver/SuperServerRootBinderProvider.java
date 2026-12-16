package com.sven.cardesk.superserver;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;

import com.sven.cardesk.superserver.utils.MyLogUtils;

/**
 * 接收 root helper（app_process）回传 Binder 的 Provider。
 * 只接受 root/system/shell 或本进程的调用，并校验固定 token。
 */
public class SuperServerRootBinderProvider extends ContentProvider {

    private static final String TAG = "SuperServerRootBinderProvider";

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        if (!SuperServerConstants.METHOD_REGISTER_BINDER.equals(method)) {
            return null;
        }
        int callerUid = Binder.getCallingUid();
        int ownUid = android.os.Process.myUid();
        if (!(callerUid == 0 || callerUid == 1000 || callerUid == 2000 || callerUid == ownUid)) {
            MyLogUtils.logW(TAG + " reject caller uid=" + callerUid);
            return null;
        }
        String token = extras != null ? extras.getString(SuperServerConstants.KEY_TOKEN) : null;
        if (!SuperServerConstants.BINDER_TOKEN.equals(token)) {
            MyLogUtils.logW(TAG + " token mismatch callerUid=" + callerUid);
            return null;
        }
        android.os.IBinder binder = extras != null
                ? extras.getBinder(SuperServerConstants.KEY_BINDER) : null;
        if (binder == null) {
            MyLogUtils.logW(TAG + " binder null");
            return null;
        }
        SuperServerRootBridge.setRootBinder(binder);
        Bundle reply = new Bundle();
        reply.putBoolean(SuperServerConstants.KEY_SUCCESS, true);
        return reply;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        return null;
    }

    @Override
    public String getType(Uri uri) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}
