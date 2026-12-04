package com.nutomic.syncthingandroid.service;

import android.os.Build;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class ForegroundNotificationCoordinatorTest {

    private static final class RecordingActions implements ForegroundNotificationCoordinator.Actions {
        boolean startForegroundResult = true;
        int startForegroundCalls;
        int stopForegroundCalls;
        int notifyPersistentCalls;
        int cancelShownCalls;
        int cancelOtherCalls;

        @Override
        public boolean startForeground() {
            startForegroundCalls++;
            return startForegroundResult;
        }

        @Override
        public void stopForeground() {
            stopForegroundCalls++;
        }

        @Override
        public void notifyPersistent() {
            notifyPersistentCalls++;
        }

        @Override
        public void cancelShown() {
            cancelShownCalls++;
        }

        @Override
        public void cancelOther() {
            cancelOtherCalls++;
        }
    }

    @Test
    public void firstPromotionRefusedOnApi26Plus_abortsStartWithoutPostingPersistentNotification() {
        ForegroundNotificationCoordinator coordinator = new ForegroundNotificationCoordinator();
        Object service = new Object();
        coordinator.onServiceCreated(service);
        RecordingActions actions = new RecordingActions();
        actions.startForegroundResult = false;

        ForegroundNotificationCoordinator.Outcome outcome = coordinator.update(
                service, Build.VERSION_CODES.UPSIDE_DOWN_CAKE, false, true, actions);

        assertEquals(ForegroundNotificationCoordinator.Outcome.INITIAL_PROMOTION_REFUSED, outcome);
        assertFalse(coordinator.isForeground(service));
        assertEquals(1, actions.startForegroundCalls);
        assertEquals(0, actions.stopForegroundCalls);
        assertEquals(0, actions.notifyPersistentCalls);
        assertEquals(0, actions.cancelShownCalls);
        assertEquals(0, actions.cancelOtherCalls);
    }

    @Test
    public void promotedThenRefreshRefused_remainsForegroundAndDemotesOnShutdown() {
        ForegroundNotificationCoordinator coordinator = new ForegroundNotificationCoordinator();
        Object service = new Object();
        coordinator.onServiceCreated(service);

        RecordingActions promote = new RecordingActions();
        assertEquals(
                ForegroundNotificationCoordinator.Outcome.OK,
                coordinator.update(service, Build.VERSION_CODES.UPSIDE_DOWN_CAKE, false, true, promote));
        assertTrue(coordinator.isForeground(service));
        assertEquals(1, promote.startForegroundCalls);
        assertEquals(1, promote.cancelOtherCalls);

        RecordingActions failedRefresh = new RecordingActions();
        failedRefresh.startForegroundResult = false;
        assertEquals(
                ForegroundNotificationCoordinator.Outcome.OK,
                coordinator.update(service, Build.VERSION_CODES.UPSIDE_DOWN_CAKE, false, true, failedRefresh));
        assertTrue(coordinator.isForeground(service));
        assertEquals(1, failedRefresh.startForegroundCalls);
        assertEquals(0, failedRefresh.stopForegroundCalls);
        assertEquals(0, failedRefresh.notifyPersistentCalls);
        assertEquals(0, failedRefresh.cancelOtherCalls);

        RecordingActions shutdown = new RecordingActions();
        assertEquals(
                ForegroundNotificationCoordinator.Outcome.OK,
                coordinator.update(service, Build.VERSION_CODES.UPSIDE_DOWN_CAKE, true, false, shutdown));
        assertFalse(coordinator.isForeground(service));
        assertEquals(1, shutdown.stopForegroundCalls);
        assertEquals(1, shutdown.cancelShownCalls);
        assertEquals(1, shutdown.cancelOtherCalls);
    }

    @Test
    public void newServiceInstanceStartsFromNotForeground() {
        ForegroundNotificationCoordinator coordinator = new ForegroundNotificationCoordinator();
        Object firstService = new Object();
        Object secondService = new Object();
        coordinator.onServiceCreated(firstService);

        RecordingActions promoteFirst = new RecordingActions();
        assertEquals(
                ForegroundNotificationCoordinator.Outcome.OK,
                coordinator.update(firstService, Build.VERSION_CODES.UPSIDE_DOWN_CAKE, false, true, promoteFirst));
        assertTrue(coordinator.isForeground(firstService));

        // Even before explicit destroy, a new service instance must not inherit foreground state.
        assertFalse(coordinator.isForeground(secondService));
        coordinator.onServiceCreated(secondService);
        assertFalse(coordinator.isForeground(firstService));
        assertFalse(coordinator.isForeground(secondService));

        RecordingActions refusedSecond = new RecordingActions();
        refusedSecond.startForegroundResult = false;
        assertEquals(
                ForegroundNotificationCoordinator.Outcome.INITIAL_PROMOTION_REFUSED,
                coordinator.update(secondService, Build.VERSION_CODES.UPSIDE_DOWN_CAKE, false, true, refusedSecond));
        assertFalse(coordinator.isForeground(secondService));
        assertEquals(0, refusedSecond.notifyPersistentCalls);
    }

    @Test
    public void preOreoBehavior_allowsNonForegroundNotificationAndExplicitDemotion() {
        ForegroundNotificationCoordinator coordinator = new ForegroundNotificationCoordinator();
        Object service = new Object();
        coordinator.onServiceCreated(service);

        // API 25 disabled & !startOnBoot -> normal notification, no startForeground.
        RecordingActions disabled = new RecordingActions();
        assertEquals(
                ForegroundNotificationCoordinator.Outcome.OK,
                coordinator.update(service, Build.VERSION_CODES.N_MR1, false, false, disabled));
        assertFalse(coordinator.isForeground(service));
        assertEquals(0, disabled.startForegroundCalls);
        assertEquals(1, disabled.notifyPersistentCalls);
        assertEquals(1, disabled.cancelOtherCalls);

        // API 25 starting -> promoted.
        RecordingActions starting = new RecordingActions();
        assertEquals(
                ForegroundNotificationCoordinator.Outcome.OK,
                coordinator.update(service, Build.VERSION_CODES.N_MR1, false, true, starting));
        assertTrue(coordinator.isForeground(service));
        assertEquals(1, starting.startForegroundCalls);

        // API 25 back to disabled -> demoted to normal notification.
        RecordingActions demoted = new RecordingActions();
        assertEquals(
                ForegroundNotificationCoordinator.Outcome.OK,
                coordinator.update(service, Build.VERSION_CODES.N_MR1, false, false, demoted));
        assertFalse(coordinator.isForeground(service));
        assertEquals(1, demoted.stopForegroundCalls);
        assertEquals(1, demoted.notifyPersistentCalls);
        assertEquals(1, demoted.cancelOtherCalls);
    }

    @Test
    public void staleServiceInstanceUpdate_isIgnoredWithoutAffectingLiveForegroundOwner() {
        ForegroundNotificationCoordinator coordinator = new ForegroundNotificationCoordinator();
        Object serviceA = new Object();
        Object serviceB = new Object();

        coordinator.onServiceCreated(serviceA);
        coordinator.onServiceDestroyed(serviceA);
        coordinator.onServiceCreated(serviceB);

        RecordingActions promoteB = new RecordingActions();
        assertEquals(
                ForegroundNotificationCoordinator.Outcome.OK,
                coordinator.update(serviceB, Build.VERSION_CODES.UPSIDE_DOWN_CAKE, false, true, promoteB));
        assertTrue(coordinator.isForeground(serviceB));
        assertEquals(1, promoteB.startForegroundCalls);

        RecordingActions staleApi34 = new RecordingActions();
        assertEquals(
                ForegroundNotificationCoordinator.Outcome.OK,
                coordinator.update(serviceA, Build.VERSION_CODES.UPSIDE_DOWN_CAKE, false, true, staleApi34));
        assertEquals(0, staleApi34.startForegroundCalls);
        assertEquals(0, staleApi34.stopForegroundCalls);
        assertEquals(0, staleApi34.notifyPersistentCalls);
        assertEquals(0, staleApi34.cancelShownCalls);
        assertEquals(0, staleApi34.cancelOtherCalls);
        assertTrue(coordinator.isForeground(serviceB));
        assertFalse(coordinator.isForeground(serviceA));

        RecordingActions stalePreOreo = new RecordingActions();
        assertEquals(
                ForegroundNotificationCoordinator.Outcome.OK,
                coordinator.update(serviceA, Build.VERSION_CODES.N_MR1, false, false, stalePreOreo));
        assertEquals(0, stalePreOreo.startForegroundCalls);
        assertEquals(0, stalePreOreo.stopForegroundCalls);
        assertEquals(0, stalePreOreo.notifyPersistentCalls);
        assertEquals(0, stalePreOreo.cancelShownCalls);
        assertEquals(0, stalePreOreo.cancelOtherCalls);
        assertTrue(coordinator.isForeground(serviceB));
    }
}
