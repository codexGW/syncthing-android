package com.nutomic.syncthingandroid.service;

import android.annotation.SuppressLint;
import android.annotation.TargetApi;
import android.app.Notification;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.util.Log;

import androidx.annotation.Nullable;

import com.nutomic.syncthingandroid.DaggerComponent;
import com.nutomic.syncthingandroid.SyncthingApp;
import com.nutomic.syncthingandroid.util.PermissionUtil;

public final class ForegroundServiceCompat {

    private static final String TAG = "ForegroundServiceCompat";

    interface ForegroundStarter {
        void startForeground(int id, Notification notification);
        void startForegroundWithType(int id, Notification notification, int foregroundServiceType);
    }

    interface ServiceStarter {
        void startService();
        void startForegroundService();
    }

    private ForegroundServiceCompat() {
    }

    public static boolean startForegroundSpecialUse(Service service, int id, Notification notification) {
        return startForegroundSpecialUse(
                Build.VERSION.SDK_INT,
                id,
                notification,
                new ForegroundStarter() {
                    @Override
                    public void startForeground(int notificationId, Notification notif) {
                        service.startForeground(notificationId, notif);
                    }

                    @Override
                    @TargetApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
                    public void startForegroundWithType(int notificationId, Notification notif, int type) {
                        service.startForeground(notificationId, notif, type);
                    }
                });
    }

    @SuppressLint("InlinedApi")
    static boolean startForegroundSpecialUse(
            int sdkInt,
            int id,
            Notification notification,
            ForegroundStarter starter) {
        try {
            if (sdkInt >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                starter.startForegroundWithType(
                        id, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                starter.startForeground(id, notification);
            }
            return true;
        } catch (IllegalStateException | SecurityException e) {
            Log.e(TAG, "Failed to enter foreground service state (sdk=" + sdkInt + ")", e);
            return false;
        }
    }

    public static boolean startSyncthingService(Context context) {
        return startSyncthingService(context, resolveNotificationHandler(context));
    }

    public static boolean startSyncthingService(
            Context context,
            @Nullable NotificationHandler notificationHandler) {
        Intent serviceIntent = new Intent(context, SyncthingService.class);
        return startSyncthingService(
                Build.VERSION.SDK_INT,
                PermissionUtil.haveStoragePermission(context),
                notificationHandler != null
                        ? notificationHandler::showStoragePermissionRevokedNotification
                        : null,
                new ServiceStarter() {
                    @Override
                    public void startService() {
                        context.startService(serviceIntent);
                    }

                    @Override
                    @TargetApi(Build.VERSION_CODES.O)
                    public void startForegroundService() {
                        context.startForegroundService(serviceIntent);
                    }
                });
    }

    @SuppressLint("InlinedApi")
    static boolean startSyncthingService(
            int sdkInt,
            boolean hasStoragePermission,
            @Nullable Runnable onMissingStoragePermission,
            ServiceStarter starter) {
        if (!hasStoragePermission) {
            Log.w(TAG, "Skipping SyncthingService start: storage permission not granted");
            if (onMissingStoragePermission != null) {
                onMissingStoragePermission.run();
            }
            return false;
        }
        try {
            if (sdkInt >= Build.VERSION_CODES.O) {
                starter.startForegroundService();
            } else {
                starter.startService();
            }
            return true;
        } catch (IllegalStateException | SecurityException e) {
            Log.e(TAG, "Failed to start SyncthingService (sdk=" + sdkInt + ")", e);
            return false;
        }
    }

    @Nullable
    private static NotificationHandler resolveNotificationHandler(Context context) {
        Context appContext = context.getApplicationContext();
        if (appContext instanceof SyncthingApp) {
            DaggerComponent component = ((SyncthingApp) appContext).component();
            if (component != null) {
                return component.notificationHandler();
            }
        }
        return null;
    }
}
