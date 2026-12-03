package com.nutomic.syncthingandroid.activities;

import android.app.Dialog;

import com.nutomic.syncthingandroid.service.SyncthingService.State;

import org.junit.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class StateDialogCoordinatorTest {

    private static final class RecordingHost implements StateDialogCoordinator.Host {
        boolean activityAvailable = true;
        int activeDisabledDialogs = 0;
        int activeLoadingDialogs = 0;
        int showDisabledCalls = 0;
        int updateDisabledCalls = 0;
        int dismissDisabledCalls = 0;
        int showLoadingCalls = 0;
        int dismissLoadingCalls = 0;

        @Override
        public boolean isActivityAvailable() {
            return activityAvailable;
        }

        @Override
        public boolean isDisabledDialogShowing() {
            return activeDisabledDialogs > 0;
        }

        @Override
        public boolean isLoadingDialogShowing() {
            return activeLoadingDialogs > 0;
        }

        @Override
        public void showDisabledDialog() {
            showDisabledCalls++;
            activeDisabledDialogs++;
        }

        @Override
        public void updateDisabledDialogMessage() {
            updateDisabledCalls++;
        }

        @Override
        public void dismissDisabledDialog() {
            dismissDisabledCalls++;
            if (activeDisabledDialogs > 0) {
                activeDisabledDialogs--;
            }
        }

        @Override
        public void showLoadingDialog() {
            showLoadingCalls++;
            activeLoadingDialogs++;
        }

        @Override
        public void dismissLoadingDialog() {
            dismissLoadingCalls++;
            if (activeLoadingDialogs > 0) {
                activeLoadingDialogs--;
            }
        }
    }

    @Test
    public void repeatedDisabledCallbacksAfterResumeDoNotLeakSecondDialog() {
        RecordingHost host = new RecordingHost();
        StateDialogCoordinator coordinator = new StateDialogCoordinator(host);

        // Initial connect while DISABLED and paused -> resumed -> queued DISABLED re-delivery.
        coordinator.onServiceStateChange(State.DISABLED);
        assertEquals(0, host.activeDisabledDialogs);

        coordinator.onResume();
        assertEquals(1, host.showDisabledCalls);
        assertEquals(1, host.activeDisabledDialogs);

        // Matches MainActivity.onResume() calling evaluateRunConditions(), which posts DISABLED again.
        coordinator.onServiceStateChange(State.DISABLED);
        assertEquals(1, host.showDisabledCalls);
        assertEquals(1, host.updateDisabledCalls);
        assertEquals(1, host.activeDisabledDialogs);

        // Transitioning to STARTING and ACTIVE must leave zero disabled dialogs showing.
        coordinator.onServiceStateChange(State.STARTING);
        assertEquals(0, host.activeDisabledDialogs);
        assertEquals(1, host.activeLoadingDialogs);

        coordinator.onServiceStateChange(State.ACTIVE);
        assertEquals(0, host.activeDisabledDialogs);
        assertEquals(0, host.activeLoadingDialogs);
    }

    @Test
    public void resumeBeforeInitialServiceStateDoesNotFlashLoadingDialog() {
        RecordingHost host = new RecordingHost();
        StateDialogCoordinator coordinator = new StateDialogCoordinator(host);

        coordinator.onResume();
        assertEquals(0, host.showLoadingCalls);
        assertEquals(0, host.showDisabledCalls);

        coordinator.onServiceStateChange(State.ACTIVE);
        assertEquals(0, host.showLoadingCalls);
        assertEquals(0, host.showDisabledCalls);
    }

    @Test
    public void startingToDisabledDismissesLoadingDialogBeforeShowingDisabledDialog() {
        RecordingHost host = new RecordingHost();
        StateDialogCoordinator coordinator = new StateDialogCoordinator(host);

        coordinator.onResume();
        coordinator.onServiceStateChange(State.STARTING);
        assertEquals(1, host.activeLoadingDialogs);
        assertEquals(0, host.activeDisabledDialogs);

        // Repeated STARTING must not stack loading dialogs.
        coordinator.onServiceStateChange(State.STARTING);
        assertEquals(1, host.showLoadingCalls);
        assertEquals(1, host.activeLoadingDialogs);

        coordinator.onServiceStateChange(State.DISABLED);
        assertEquals(0, host.activeLoadingDialogs);
        assertEquals(1, host.activeDisabledDialogs);
    }

    @Test
    public void errorStateDismissesBothDialogs() {
        RecordingHost host = new RecordingHost();
        StateDialogCoordinator coordinator = new StateDialogCoordinator(host);

        coordinator.onResume();
        coordinator.onServiceStateChange(State.DISABLED);
        assertEquals(1, host.activeDisabledDialogs);

        coordinator.onServiceStateChange(State.ERROR);
        assertEquals(0, host.activeDisabledDialogs);
        assertEquals(0, host.activeLoadingDialogs);

        coordinator.onServiceStateChange(State.STARTING);
        assertEquals(1, host.activeLoadingDialogs);

        coordinator.onServiceStateChange(State.ERROR);
        assertEquals(0, host.activeDisabledDialogs);
        assertEquals(0, host.activeLoadingDialogs);
    }

    @Test
    public void runConditionUpdatesOnlyRefreshVisibleDisabledDialogWhenActive() {
        RecordingHost host = new RecordingHost();
        StateDialogCoordinator coordinator = new StateDialogCoordinator(host);

        coordinator.onResume();
        coordinator.onRunConditionCheckResultChange();
        assertEquals(0, host.updateDisabledCalls);

        coordinator.onServiceStateChange(State.DISABLED);
        coordinator.onRunConditionCheckResultChange();
        assertEquals(1, host.updateDisabledCalls);

        coordinator.onPause();
        assertEquals(0, host.activeDisabledDialogs);
        coordinator.onRunConditionCheckResultChange();
        assertEquals(1, host.updateDisabledCalls);
    }

    @Test
    public void unavailableActivityNeverShowsDialogs() {
        RecordingHost host = new RecordingHost();
        host.activityAvailable = false;
        StateDialogCoordinator coordinator = new StateDialogCoordinator(host);

        coordinator.onResume();
        coordinator.onServiceStateChange(State.DISABLED);
        coordinator.onServiceStateChange(State.STARTING);
        coordinator.onRunConditionCheckResultChange();

        assertEquals(0, host.showDisabledCalls);
        assertEquals(0, host.showLoadingCalls);
        assertEquals(0, host.updateDisabledCalls);
    }

    @Test
    public void serviceDisconnectClearsCachedStateAndDismissesDialogs() {
        RecordingHost host = new RecordingHost();
        StateDialogCoordinator coordinator = new StateDialogCoordinator(host);

        coordinator.onResume();
        coordinator.onServiceStateChange(State.DISABLED);
        assertEquals(1, host.activeDisabledDialogs);

        coordinator.onServiceDisconnected();
        assertEquals(0, host.activeDisabledDialogs);

        // Resuming before the service reconnects must not show a stale DISABLED dialog.
        coordinator.onPause();
        coordinator.onResume();
        assertEquals(0, host.activeDisabledDialogs);
        assertEquals(1, host.showDisabledCalls);
    }

    @Test
    public void pauseAndDestroyDismissVisibleDialogsAndRestoreOnResume() {
        RecordingHost host = new RecordingHost();
        StateDialogCoordinator coordinator = new StateDialogCoordinator(host);

        coordinator.onResume();
        coordinator.onServiceStateChange(State.STARTING);
        assertTrue(host.isLoadingDialogShowing());

        coordinator.onPause();
        assertFalse(host.isLoadingDialogShowing());

        coordinator.onResume();
        assertTrue(host.isLoadingDialogShowing());

        coordinator.onDestroy();
        assertFalse(host.isLoadingDialogShowing());
    }

    @Test
    public void finishingActivityStillDismissesVisibleDialogsDuringTeardown() {
        RecordingHost host = new RecordingHost();
        StateDialogCoordinator coordinator = new StateDialogCoordinator(host);

        coordinator.onResume();
        coordinator.onServiceStateChange(State.STARTING);
        assertEquals(1, host.activeLoadingDialogs);

        // Simulate a subclass calling finish() before StateDialogActivity receives ERROR.
        host.activityAvailable = false;
        coordinator.onServiceStateChange(State.ERROR);
        assertEquals(0, host.activeLoadingDialogs);

        // Same sequence for a visible disabled dialog when activity begins finishing.
        host.activityAvailable = true;
        coordinator.onServiceStateChange(State.DISABLED);
        assertEquals(1, host.activeDisabledDialogs);

        host.activityAvailable = false;
        coordinator.onPause();
        assertEquals(0, host.activeDisabledDialogs);
    }

    @Test
    public void dismissDialogIfAttachedDismissesWhileFinishingButSkipsWhenDestroyed() {
        AtomicInteger dismissCalls = new AtomicInteger(0);
        Dialog showingDialog = new Dialog(null) {
            private boolean mShowing = true;

            @Override
            public boolean isShowing() {
                return mShowing;
            }

            @Override
            public void dismiss() {
                dismissCalls.incrementAndGet();
                mShowing = false;
            }
        };

        // Activity is finishing but not destroyed: dialog must still be dismissed.
        StateDialogActivity.dismissDialogIfAttached(showingDialog, false);
        assertEquals(1, dismissCalls.get());
        assertFalse(showingDialog.isShowing());

        // Already-dismissed dialog is a no-op.
        StateDialogActivity.dismissDialogIfAttached(showingDialog, false);
        assertEquals(1, dismissCalls.get());

        // Destroyed activity must not call dismiss().
        AtomicInteger destroyedDismissCalls = new AtomicInteger(0);
        Dialog destroyedActivityDialog = new Dialog(null) {
            @Override
            public boolean isShowing() {
                return true;
            }

            @Override
            public void dismiss() {
                destroyedDismissCalls.incrementAndGet();
            }
        };
        StateDialogActivity.dismissDialogIfAttached(destroyedActivityDialog, true);
        assertEquals(0, destroyedDismissCalls.get());

        // Detached window IllegalArgumentException during teardown is absorbed safely.
        AtomicInteger detachedDismissCalls = new AtomicInteger(0);
        Dialog detachedDialog = new Dialog(null) {
            @Override
            public boolean isShowing() {
                return true;
            }

            @Override
            public void dismiss() {
                detachedDismissCalls.incrementAndGet();
                throw new IllegalArgumentException("View not attached to window manager");
            }
        };
        StateDialogActivity.dismissDialogIfAttached(detachedDialog, false);
        assertEquals(1, detachedDismissCalls.get());
    }
}
