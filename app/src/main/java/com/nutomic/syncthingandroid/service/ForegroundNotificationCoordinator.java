package com.nutomic.syncthingandroid.service;

import android.annotation.SuppressLint;
import android.os.Build;

import androidx.annotation.Nullable;

final class ForegroundNotificationCoordinator {

    enum Outcome {
        OK,
        INITIAL_PROMOTION_REFUSED
    }

    interface Actions {
        boolean startForeground();
        void stopForeground();
        void notifyPersistent();
        void cancelShown();
        void cancelOther();
    }

    @Nullable
    private Object mForegroundOwner;

    boolean isForeground(@Nullable Object serviceToken) {
        return serviceToken != null && mForegroundOwner == serviceToken;
    }

    void onServiceCreated(@Nullable Object serviceToken) {
        if (mForegroundOwner != serviceToken) {
            mForegroundOwner = null;
        }
    }

    void onServiceDestroyed(@Nullable Object serviceToken) {
        if (mForegroundOwner == serviceToken) {
            mForegroundOwner = null;
        }
    }

    @SuppressLint("InlinedApi")
    Outcome update(
            Object serviceToken,
            int sdkInt,
            boolean appShutdownInProgress,
            boolean wantForeground,
            Actions actions) {
        boolean wasForeground = isForeground(serviceToken);
        boolean shouldBeForeground = !appShutdownInProgress && wantForeground;

        if (wasForeground && !shouldBeForeground) {
            actions.stopForeground();
            mForegroundOwner = null;
        }

        if (appShutdownInProgress) {
            actions.cancelShown();
            actions.cancelOther();
            return Outcome.OK;
        }

        if (!shouldBeForeground) {
            actions.notifyPersistent();
            actions.cancelOther();
            return Outcome.OK;
        }

        if (actions.startForeground()) {
            mForegroundOwner = serviceToken;
            actions.cancelOther();
            return Outcome.OK;
        }

        if (wasForeground) {
            return Outcome.OK;
        }

        if (sdkInt >= Build.VERSION_CODES.O) {
            return Outcome.INITIAL_PROMOTION_REFUSED;
        }

        actions.notifyPersistent();
        actions.cancelOther();
        return Outcome.OK;
    }
}
