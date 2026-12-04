package com.nutomic.syncthingandroid.service;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.content.pm.ServiceInfo;
import android.os.Build;

import org.junit.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

public class ForegroundServiceCompatTest {

    private static final class RecordingForegroundStarter implements ForegroundServiceCompat.ForegroundStarter {
        int twoArgCalls;
        int threeArgCalls;
        int lastId;
        Notification lastNotification;
        int lastType;
        RuntimeException failure;

        @Override
        public void startForeground(int id, Notification notification) {
            twoArgCalls++;
            lastId = id;
            lastNotification = notification;
            if (failure != null) {
                throw failure;
            }
        }

        @Override
        public void startForegroundWithType(int id, Notification notification, int foregroundServiceType) {
            threeArgCalls++;
            lastId = id;
            lastNotification = notification;
            lastType = foregroundServiceType;
            if (failure != null) {
                throw failure;
            }
        }
    }

    private static final class RecordingServiceStarter implements ForegroundServiceCompat.ServiceStarter {
        int startServiceCalls;
        int startForegroundServiceCalls;
        RuntimeException failure;

        @Override
        public void startService() {
            startServiceCalls++;
            if (failure != null) {
                throw failure;
            }
        }

        @Override
        public void startForegroundService() {
            startForegroundServiceCalls++;
            if (failure != null) {
                throw failure;
            }
        }
    }

    @Test
    public void startForegroundSpecialUse_usesTwoArgCallBelowApi34() {
        Notification notification = new Notification();
        for (int sdkInt : new int[]{Build.VERSION_CODES.LOLLIPOP, Build.VERSION_CODES.Q, Build.VERSION_CODES.TIRAMISU}) {
            RecordingForegroundStarter starter = new RecordingForegroundStarter();
            boolean started = ForegroundServiceCompat.startForegroundSpecialUse(sdkInt, 1, notification, starter);

            assertTrue(started);
            assertEquals(1, starter.twoArgCalls);
            assertEquals(0, starter.threeArgCalls);
            assertEquals(1, starter.lastId);
            assertSame(notification, starter.lastNotification);
        }
    }

    @Test
    @SuppressLint("InlinedApi")
    public void startForegroundSpecialUse_passesSpecialUseTypeOnApi34AndAbove() {
        Notification notification = new Notification();
        for (int sdkInt : new int[]{Build.VERSION_CODES.UPSIDE_DOWN_CAKE, 37}) {
            RecordingForegroundStarter starter = new RecordingForegroundStarter();
            boolean started = ForegroundServiceCompat.startForegroundSpecialUse(sdkInt, 4, notification, starter);

            assertTrue(started);
            assertEquals(0, starter.twoArgCalls);
            assertEquals(1, starter.threeArgCalls);
            assertEquals(4, starter.lastId);
            assertSame(notification, starter.lastNotification);
            assertEquals(0x40000000, starter.lastType);
            assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, starter.lastType);
        }
    }

    @Test
    public void startForegroundSpecialUse_handlesIllegalStateAndSecurityExceptionsWithoutCrashing() {
        Notification notification = new Notification();

        RecordingForegroundStarter illegalStateStarter = new RecordingForegroundStarter();
        illegalStateStarter.failure = new IllegalStateException("background start refused");
        assertFalse(ForegroundServiceCompat.startForegroundSpecialUse(
                Build.VERSION_CODES.UPSIDE_DOWN_CAKE, 1, notification, illegalStateStarter));
        assertEquals(1, illegalStateStarter.threeArgCalls);

        RecordingForegroundStarter securityStarter = new RecordingForegroundStarter();
        securityStarter.failure = new SecurityException("missing permission");
        assertFalse(ForegroundServiceCompat.startForegroundSpecialUse(
                Build.VERSION_CODES.UPSIDE_DOWN_CAKE, 1, notification, securityStarter));
        assertEquals(1, securityStarter.threeArgCalls);
    }

    @Test
    public void startSyncthingService_shortCircuitsWhenStoragePermissionMissing() {
        RecordingServiceStarter starter = new RecordingServiceStarter();
        AtomicInteger missingPermissionNotified = new AtomicInteger();

        boolean started = ForegroundServiceCompat.startSyncthingService(
                Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
                false,
                missingPermissionNotified::incrementAndGet,
                starter);

        assertFalse(started);
        assertEquals(0, starter.startForegroundServiceCalls);
        assertEquals(0, starter.startServiceCalls);
        assertEquals(1, missingPermissionNotified.get());

        // Null callback must also be handled safely.
        assertFalse(ForegroundServiceCompat.startSyncthingService(
                Build.VERSION_CODES.LOLLIPOP, false, null, starter));
        assertEquals(0, starter.startForegroundServiceCalls);
        assertEquals(0, starter.startServiceCalls);
    }

    @Test
    public void startSyncthingService_dispatchesBySdkLevelWhenPermissionGranted() {
        RecordingServiceStarter preOreoStarter = new RecordingServiceStarter();
        AtomicInteger missingCalls = new AtomicInteger();
        assertTrue(ForegroundServiceCompat.startSyncthingService(
                Build.VERSION_CODES.N_MR1, true, missingCalls::incrementAndGet, preOreoStarter));
        assertEquals(1, preOreoStarter.startServiceCalls);
        assertEquals(0, preOreoStarter.startForegroundServiceCalls);
        assertEquals(0, missingCalls.get());

        RecordingServiceStarter oreoAndAboveStarter = new RecordingServiceStarter();
        assertTrue(ForegroundServiceCompat.startSyncthingService(
                Build.VERSION_CODES.UPSIDE_DOWN_CAKE, true, missingCalls::incrementAndGet, oreoAndAboveStarter));
        assertEquals(0, oreoAndAboveStarter.startServiceCalls);
        assertEquals(1, oreoAndAboveStarter.startForegroundServiceCalls);
        assertEquals(0, missingCalls.get());
    }

    @Test
    public void startSyncthingService_handlesRefusedStartWithoutCrashing() {
        AtomicInteger missingCalls = new AtomicInteger();

        RecordingServiceStarter refusedStarter = new RecordingServiceStarter();
        refusedStarter.failure = new IllegalStateException("ForegroundServiceStartNotAllowed");
        assertFalse(ForegroundServiceCompat.startSyncthingService(
                Build.VERSION_CODES.UPSIDE_DOWN_CAKE, true, missingCalls::incrementAndGet, refusedStarter));
        assertEquals(1, refusedStarter.startForegroundServiceCalls);
        assertEquals(0, missingCalls.get());

        RecordingServiceStarter securityStarter = new RecordingServiceStarter();
        securityStarter.failure = new SecurityException("denied");
        assertFalse(ForegroundServiceCompat.startSyncthingService(
                Build.VERSION_CODES.UPSIDE_DOWN_CAKE, true, missingCalls::incrementAndGet, securityStarter));
        assertEquals(1, securityStarter.startForegroundServiceCalls);
        assertEquals(0, missingCalls.get());
    }
}
