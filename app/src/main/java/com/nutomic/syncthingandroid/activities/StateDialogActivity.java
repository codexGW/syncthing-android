package com.nutomic.syncthingandroid.activities;

import android.app.Dialog;
import android.content.ComponentName;
import android.content.Intent;
import androidx.databinding.DataBindingUtil;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.app.ActivityCompat;
import androidx.appcompat.app.AlertDialog;
import android.view.View;

import com.nutomic.syncthingandroid.R;
import com.nutomic.syncthingandroid.databinding.DialogLoadingBinding;
import com.nutomic.syncthingandroid.model.RunConditionCheckResult;
import com.nutomic.syncthingandroid.service.SyncthingService;
import com.nutomic.syncthingandroid.util.Util;

import java.util.Collection;
import java.util.concurrent.TimeUnit;

import static com.nutomic.syncthingandroid.model.RunConditionCheckResult.*;

/**
 * Handles loading/disabled dialogs.
 */
public abstract class StateDialogActivity extends SyncthingActivity {

    private static final long SLOW_LOADING_TIME = TimeUnit.SECONDS.toMillis(30);

    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private final SyncthingService.OnServiceStateChangeListener mServiceStateChangeListener =
            this::onServiceStateChange;
    private final SyncthingService.OnRunConditionCheckResultListener mRunConditionCheckResultListener =
            this::onRunConditionCheckResultChange;

    private final StateDialogCoordinator mDialogCoordinator = new StateDialogCoordinator(
            new StateDialogCoordinator.Host() {
                @Override
                public boolean isActivityAvailable() {
                    return !StateDialogActivity.this.isFinishing()
                            && !StateDialogActivity.this.isDestroyed();
                }

                @Override
                public boolean isDisabledDialogShowing() {
                    return mDisabledDialog != null && mDisabledDialog.isShowing();
                }

                @Override
                public boolean isLoadingDialogShowing() {
                    return mLoadingDialog != null && mLoadingDialog.isShowing();
                }

                @Override
                public void showDisabledDialog() {
                    StateDialogActivity.this.showDisabledDialog();
                }

                @Override
                public void updateDisabledDialogMessage() {
                    StateDialogActivity.this.updateDisabledDialogMessage();
                }

                @Override
                public void dismissDisabledDialog() {
                    StateDialogActivity.this.dismissDisabledDialog();
                }

                @Override
                public void showLoadingDialog() {
                    StateDialogActivity.this.showLoadingDialog();
                }

                @Override
                public void dismissLoadingDialog() {
                    StateDialogActivity.this.dismissLoadingDialog();
                }
            });

    private SyncthingService mRegisteredService;
    private AlertDialog mLoadingDialog;
    private AlertDialog mDisabledDialog;
    private Runnable mSlowLoadingRunnable;

    @Override
    public void onServiceConnected(ComponentName componentName, IBinder iBinder) {
        super.onServiceConnected(componentName, iBinder);
        registerServiceListeners(getService());
    }

    @Override
    public void onServiceDisconnected(ComponentName componentName) {
        unregisterServiceListeners();
        mDialogCoordinator.onServiceDisconnected();
        super.onServiceDisconnected(componentName);
    }

    @Override
    protected void onResume() {
        super.onResume();
        mDialogCoordinator.onResume();
    }

    @Override
    protected void onPause() {
        super.onPause();
        mDialogCoordinator.onPause();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        unregisterServiceListeners();
        mDialogCoordinator.onDestroy();
        mHandler.removeCallbacksAndMessages(null);
    }

    private void registerServiceListeners(@Nullable SyncthingService service) {
        if (service == null || this.isFinishing() || this.isDestroyed()) {
            return;
        }
        if (mRegisteredService == service) {
            return;
        }
        unregisterServiceListeners();
        mRegisteredService = service;
        service.registerOnServiceStateChangeListener(mServiceStateChangeListener);
        service.registerOnRunConditionCheckResultChange(mRunConditionCheckResultListener);
    }

    private void unregisterServiceListeners() {
        if (mRegisteredService != null) {
            mRegisteredService.unregisterOnServiceStateChangeListener(mServiceStateChangeListener);
            mRegisteredService.unregisterOnRunConditionCheckResultChange(mRunConditionCheckResultListener);
            mRegisteredService = null;
        }
    }

    private void onServiceStateChange(SyncthingService.State currentState) {
        mDialogCoordinator.onServiceStateChange(currentState);
    }

    private void onRunConditionCheckResultChange(RunConditionCheckResult result) {
        mDialogCoordinator.onRunConditionCheckResultChange();
    }

    private void showDisabledDialog() {
        if (this.isFinishing() || this.isDestroyed()) {
            return;
        }
        if (mDisabledDialog != null) {
            if (mDisabledDialog.isShowing()) {
                updateDisabledDialogMessage();
                return;
            }
            mDisabledDialog = null;
        }

        mDisabledDialog = Util.getAlertDialogBuilder(this)
                .setTitle(R.string.syncthing_disabled_title)
                .setMessage(getDisabledDialogMessage())
                .setPositiveButton(R.string.syncthing_disabled_change_settings,
                        (dialogInterface, i) -> {
                            Intent intent = new Intent(this, SettingsActivity.class);
                            intent.putExtra(SettingsActivity.EXTRA_OPEN_SUB_PREF_SCREEN, "category_run_conditions");
                            startActivity(intent);
                        }
                )
                .setNegativeButton(R.string.exit,
                        (dialogInterface, i) -> ActivityCompat.finishAffinity(this)
                )
                .setCancelable(false)
                .show();
    }

    private void updateDisabledDialogMessage() {
        if (mDisabledDialog != null && mDisabledDialog.isShowing()) {
            mDisabledDialog.setMessage(getDisabledDialogMessage());
        }
    }

    @NonNull
    private StringBuilder getDisabledDialogMessage() {
        StringBuilder message = new StringBuilder();
        message.append(this.getResources().getString(R.string.syncthing_disabled_message));
        SyncthingService service = getService() != null ? getService() : mRegisteredService;
        RunConditionCheckResult result = service != null ? service.getCurrentRunConditionCheckResult() : null;
        Collection<BlockerReason> reasons = result != null ? result.getBlockReasons() : null;
        if (reasons != null && !reasons.isEmpty()) {
            message.append("\n");
            message.append("\n");
            message.append(this.getResources().getString(R.string.syncthing_disabled_reason_heading));
            int count = 0;
            for (BlockerReason reason : reasons) {
                count++;
                message.append("\n");
                if (reasons.size() > 1) message.append(count + ". ");
                message.append(this.getString(reason.getResId()));
            }
        }
        return message;
    }

    private void dismissDisabledDialog() {
        dismissDialogIfAttached(mDisabledDialog, this.isDestroyed());
        mDisabledDialog = null;
    }

    /**
     * Shows the loading dialog with the correct text ("creating keys" or "loading").
     */
    private void showLoadingDialog() {
        if (this.isFinishing() || this.isDestroyed()) {
            return;
        }
        if (mLoadingDialog != null) {
            if (mLoadingDialog.isShowing()) {
                return;
            }
            mLoadingDialog = null;
        }

        DialogLoadingBinding binding = DataBindingUtil.inflate(
                getLayoutInflater(), R.layout.dialog_loading, null, false);
        boolean isGeneratingKeys = getIntent().getBooleanExtra(EXTRA_KEY_GENERATION_IN_PROGRESS, false);
        binding.loadingText.setText((isGeneratingKeys)
                ? R.string.web_gui_creating_key
                : R.string.api_loading);

        AlertDialog loadingDialog = Util.getAlertDialogBuilder(this)
                .setCancelable(false)
                .setView(binding.getRoot())
                .show();
        mLoadingDialog = loadingDialog;

        cancelSlowLoadingCallback();
        if (!isGeneratingKeys) {
            mSlowLoadingRunnable = () -> {
                if (this.isFinishing() || this.isDestroyed() || mLoadingDialog != loadingDialog) {
                    return;
                }

                binding.loadingSlowMessage.setVisibility(View.VISIBLE);
                binding.viewLogs.setOnClickListener(v ->
                        startActivity(new Intent(this, LogActivity.class)));
            };
            mHandler.postDelayed(mSlowLoadingRunnable, SLOW_LOADING_TIME);
        }
    }

    private void dismissLoadingDialog() {
        cancelSlowLoadingCallback();
        dismissDialogIfAttached(mLoadingDialog, this.isDestroyed());
        mLoadingDialog = null;
    }

    /**
     * Dismisses an activity-owned dialog even when {@link #isFinishing()} is already true,
     * so teardown paths (such as {@code finish()} on {@code ERROR}) do not leak the dialog
     * window while its token is still valid.
     */
    static void dismissDialogIfAttached(@Nullable Dialog dialog, boolean activityDestroyed) {
        if (dialog == null || !dialog.isShowing() || activityDestroyed) {
            return;
        }
        try {
            dialog.dismiss();
        } catch (IllegalArgumentException ignored) {
            // Window was already detached during activity teardown.
        }
    }

    private void cancelSlowLoadingCallback() {
        if (mSlowLoadingRunnable != null) {
            mHandler.removeCallbacks(mSlowLoadingRunnable);
            mSlowLoadingRunnable = null;
        }
    }
}
