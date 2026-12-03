package com.nutomic.syncthingandroid.activities;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.nutomic.syncthingandroid.service.SyncthingService.State;

/**
 * Coordinates showing, updating, and dismissing the loading and disabled dialogs for
 * {@link StateDialogActivity}.
 */
final class StateDialogCoordinator {

    interface Host {
        boolean isActivityAvailable();

        boolean isDisabledDialogShowing();

        boolean isLoadingDialogShowing();

        void showDisabledDialog();

        void updateDisabledDialogMessage();

        void dismissDisabledDialog();

        void showLoadingDialog();

        void dismissLoadingDialog();
    }

    private final Host mHost;
    private State mServiceState = State.INIT;
    private boolean mHasReceivedServiceState = false;
    private boolean mIsPaused = true;

    StateDialogCoordinator(@NonNull Host host) {
        mHost = host;
    }

    void onResume() {
        mIsPaused = false;
        syncDialogsToState();
    }

    void onPause() {
        mIsPaused = true;
        mHost.dismissDisabledDialog();
        mHost.dismissLoadingDialog();
    }

    void onDestroy() {
        mIsPaused = true;
        mHasReceivedServiceState = false;
        mServiceState = State.INIT;
        mHost.dismissDisabledDialog();
        mHost.dismissLoadingDialog();
    }

    void onServiceDisconnected() {
        mHasReceivedServiceState = false;
        mServiceState = State.INIT;
        mHost.dismissDisabledDialog();
        mHost.dismissLoadingDialog();
    }

    void onServiceStateChange(@Nullable State currentState) {
        if (currentState == null) {
            return;
        }
        mHasReceivedServiceState = true;
        mServiceState = currentState;
        syncDialogsToState();
    }

    void onRunConditionCheckResultChange() {
        if (!mIsPaused && mHost.isActivityAvailable() && mHost.isDisabledDialogShowing()) {
            mHost.updateDisabledDialogMessage();
        }
    }

    private void syncDialogsToState() {
        if (!mHasReceivedServiceState) {
            return;
        }
        switch (mServiceState) {
            case INIT: // fallthrough
            case STARTING:
                mHost.dismissDisabledDialog();
                if (!mIsPaused && mHost.isActivityAvailable() && !mHost.isLoadingDialogShowing()) {
                    mHost.showLoadingDialog();
                }
                break;
            case ACTIVE:
                mHost.dismissDisabledDialog();
                mHost.dismissLoadingDialog();
                break;
            case DISABLED:
                mHost.dismissLoadingDialog();
                if (!mIsPaused && mHost.isActivityAvailable()) {
                    if (mHost.isDisabledDialogShowing()) {
                        mHost.updateDisabledDialogMessage();
                    } else {
                        mHost.showDisabledDialog();
                    }
                }
                break;
            case ERROR: // fallthrough
            default:
                mHost.dismissDisabledDialog();
                mHost.dismissLoadingDialog();
                break;
        }
    }
}
