package com.nutomic.syncthingandroid.service;

import android.app.Service;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.AsyncTask;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.Nullable;

import com.nutomic.syncthingandroid.R;
import com.nutomic.syncthingandroid.SyncthingApp;
import com.nutomic.syncthingandroid.http.PollWebGuiAvailableTask;
import com.nutomic.syncthingandroid.model.RunConditionCheckResult;
import com.nutomic.syncthingandroid.util.ConfigXml;
import com.nutomic.syncthingandroid.util.PermissionUtil;

import java.lang.ref.WeakReference;
import java.net.URL;
import java.util.HashSet;
import java.util.Iterator;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import javax.inject.Inject;

/**
 * Holds the native syncthing instance and provides an API to access it.
 */
public class SyncthingService extends Service {

    private static final String TAG = "SyncthingService";

    /**
     * Intent action to perform a Syncthing restart.
     */
    public static final String ACTION_RESTART =
            "com.nutomic.syncthingandroid.service.SyncthingService.RESTART";

    /**
     * Intent action to reset Syncthing's database.
     */
    public static final String ACTION_RESET_DATABASE =
            "com.nutomic.syncthingandroid.service.SyncthingService.RESET_DATABASE";

    /**
     * Intent action to reset Syncthing's delta indexes.
     */
    public static final String ACTION_RESET_DELTAS =
            "com.nutomic.syncthingandroid.service.SyncthingService.RESET_DELTAS";

    public static final String ACTION_REFRESH_NETWORK_INFO =
            "com.nutomic.syncthingandroid.service.SyncthingService.REFRESH_NETWORK_INFO";

    /**
     * Intent action to permanently ignore a device connection request.
     */
    public static final String ACTION_IGNORE_DEVICE =
            "com.nutomic.syncthingandroid.service.SyncthingService.IGNORE_DEVICE";

    /**
     * Intent action to permanently ignore a folder share request.
     */
    public static final String ACTION_IGNORE_FOLDER =
            "com.nutomic.syncthingandroid.service.SyncthingService.IGNORE_FOLDER";

    /**
     * Intent action to override folder changes.
     */
    public static final String ACTION_OVERRIDE_CHANGES =
            "com.nutomic.syncthingandroid.service.SyncthingService.OVERRIDE_CHANGES";

    /**
     * Extra used together with ACTION_IGNORE_DEVICE, ACTION_IGNORE_FOLDER.
     */
    public static final String EXTRA_NOTIFICATION_ID =
            "com.nutomic.syncthingandroid.service.SyncthingService.EXTRA_NOTIFICATION_ID";

    /**
     * Extra used together with ACTION_IGNORE_DEVICE
     */
    public static final String EXTRA_DEVICE_ID =
            "com.nutomic.syncthingandroid.service.SyncthingService.EXTRA_DEVICE_ID";

    /**
     * Extra used together with ACTION_IGNORE_DEVICE
     */
    public static final String EXTRA_DEVICE_NAME =
            "com.nutomic.syncthingandroid.service.SyncthingService.EXTRA_DEVICE_NAME";

    /**
     * Extra used together with ACTION_IGNORE_DEVICE
     */
    public static final String EXTRA_DEVICE_ADDRESS =
            "com.nutomic.syncthingandroid.service.SyncthingService.EXTRA_DEVICE_ADDRESS";

    /**
     * Extra used together with ACTION_IGNORE_FOLDER
     */
    public static final String EXTRA_FOLDER_ID =
            "com.nutomic.syncthingandroid.service.SyncthingService.EXTRA_FOLDER_ID";

    /**
     * Extra used together with ACTION_IGNORE_FOLDER
     */
    public static final String EXTRA_FOLDER_LABEL =
            "com.nutomic.syncthingandroid.service.SyncthingService.EXTRA_FOLDER_LABEL";

    public interface OnServiceStateChangeListener {
        void onServiceStateChange(State currentState);
    }

    public interface OnRunConditionCheckResultListener {
        void onRunConditionCheckResultChanged(RunConditionCheckResult result);
    }

    /**
     * Indicates the current state of SyncthingService and of Syncthing itself.
     */
    public enum State {
        /** Service is initializing, Syncthing was not started yet. */
        INIT,
        /** Syncthing binary is starting. */
        STARTING,
        /** Syncthing binary is running,
         * Rest API is available,
         * RestApi class read the config and is fully initialized.
         */
        ACTIVE,
        /** Syncthing binary is shutting down. */
        DISABLED,
        /** There is some problem that prevents Syncthing from running. */
        ERROR,
    }

    /**
     * Initialize the service with State.DISABLED as {@link RunConditionMonitor} will
     * send an update if we should run the binary after it got instantiated in
     * {@link onStartCommand}.
     */
    private static final StartupLifecycleCoordinator.WorkerGate sStartupWorkerGate =
            new StartupLifecycleCoordinator.WorkerGate();
    private static final Handler sMainHandler = new Handler(Looper.getMainLooper());

    private State mCurrentState = State.DISABLED;
    private AtomicReference<RunConditionCheckResult> mCurrentCheckResult = new AtomicReference<>(RunConditionCheckResult.SHOULD_RUN);
    private final StartupLifecycleCoordinator mLifecycle =
            new StartupLifecycleCoordinator(SyncthingRunnable.getMainRestartLimiter(), sStartupWorkerGate);
    private final Handler mMainHandler = sMainHandler;

    private ConfigXml mConfig;
    private @Nullable PollWebGuiAvailableTask mPollWebGuiAvailableTask = null;
    private @Nullable RestApi mApi = null;
    private @Nullable EventProcessor mEventProcessor = null;
    private @Nullable RunConditionMonitor mRunConditionMonitor = null;
    private @Nullable SyncthingRunnable mSyncthingRunnable = null;
    private StartupTask mStartupTask = null;
    private Thread mSyncthingRunnableThread = null;
    private Handler mHandler;

    private final HashSet<OnServiceStateChangeListener> mOnServiceStateChangeListeners = new HashSet<>();
    private final HashSet<OnRunConditionCheckResultListener> mOnRunConditionCheckResultListeners = new HashSet<>();
    private final SyncthingServiceBinder mBinder = new SyncthingServiceBinder(this);

    @Inject NotificationHandler mNotificationHandler;
    @Inject SharedPreferences mPreferences;

    /**
     * Object that must be locked upon accessing mCurrentState
     */
    private final Object mStateLock = new Object();

    /**
     * Stores the result of the last should run decision received by OnDeviceStateChangedListener.
     */
    private boolean mLastDeterminedShouldRun = false;

    /**
     * True if a service {@link onDestroy} was requested while syncthing is starting,
     * in that case, perform stop in {@link onApiAvailable}.
     */
    private boolean mDestroyScheduled = false;
    private boolean mDestroyed = false;

    /**
     * True if the user granted the storage permission.
     */
    private boolean mStoragePermissionGranted = false;

    /**
     * Starts the native binary.
     */
    @Override
    public void onCreate() {
        Log.v(TAG, "onCreate");
        super.onCreate();
        ((SyncthingApp) getApplication()).component().inject(this);
        mHandler = new Handler();

        /**
         * If runtime permissions are revoked, android kills and restarts the service.
         * see issue: https://github.com/syncthing/syncthing-android/issues/871
         * We need to recheck if we still have the storage permission.
         */
        mStoragePermissionGranted = PermissionUtil.haveStoragePermission(this);

        if (mNotificationHandler != null) {
            mNotificationHandler.onServiceCreated(this);
        }
    }

    /**
     * Handles intent actions, e.g. {@link #ACTION_RESTART}
     */
    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        Log.v(TAG, "onStartCommand");
        mStoragePermissionGranted = PermissionUtil.haveStoragePermission(this);
        if (!mStoragePermissionGranted) {
            Log.e(TAG, "User revoked storage permission. Stopping service.");
            if (mNotificationHandler != null) {
                mNotificationHandler.showStoragePermissionRevokedNotification(this);
            }
            stopSelf(startId);
            return START_NOT_STICKY;
        }

        mNotificationHandler.cancelStoragePermissionRevokedNotification();

        if (!mNotificationHandler.updatePersistentNotification(this)) {
            Log.e(TAG, "Stopping SyncthingService because it could not enter the foreground.");
            stopSelf(startId);
            return START_NOT_STICKY;
        }

        /**
         * Send current service state to listening endpoints.
         * This is required that components know about the service State.DISABLED
         * if RunConditionMonitor does not send a "shouldRun = true" callback
         * to start the binary according to preferences shortly after its creation.
         * See {@link mLastDeterminedShouldRun} defaulting to "false".
         */
        if (mCurrentState == State.DISABLED) {
            synchronized(mStateLock) {
                onServiceStateChange(mCurrentState);
            }
        }
        if (mRunConditionMonitor == null) {
            /**
             * Instantiate the run condition monitor on first onStartCommand and
             * enable callback on run condition change affecting the final decision to
             * run/terminate syncthing. After initial run conditions are collected
             * the first decision is sent to {@link onUpdatedShouldRunDecision}.
             */
            mRunConditionMonitor = new RunConditionMonitor(SyncthingService.this, this::onUpdatedShouldRunDecision);
        }
        mNotificationHandler.updatePersistentNotification(this);

        if (intent == null)
            return START_STICKY;

        if (ACTION_RESTART.equals(intent.getAction())
                && (mCurrentState == State.ACTIVE || mCurrentState == State.STARTING)) {
            shutdown(State.INIT, () -> launchStartupTask(false));
        } else if (ACTION_RESET_DATABASE.equals(intent.getAction())) {
            shutdown(State.INIT, () -> {
                new SyncthingRunnable(this, SyncthingRunnable.Command.resetdatabase).run();
                launchStartupTask(false);
            });
        } else if (ACTION_RESET_DELTAS.equals(intent.getAction())) {
            shutdown(State.INIT, () -> launchStartupTask(true));
        } else if (ACTION_REFRESH_NETWORK_INFO.equals(intent.getAction())) {
            mRunConditionMonitor.updateShouldRunDecision();
        } else if (ACTION_IGNORE_DEVICE.equals(intent.getAction()) && mCurrentState == State.ACTIVE) {
            // mApi is not null due to State.ACTIVE
            mApi.ignoreDevice(intent.getStringExtra(EXTRA_DEVICE_ID), intent.getStringExtra(EXTRA_DEVICE_NAME), intent.getStringExtra(EXTRA_DEVICE_ADDRESS));
            mNotificationHandler.cancelConsentNotification(intent.getIntExtra(EXTRA_NOTIFICATION_ID, 0));
        } else if (ACTION_IGNORE_FOLDER.equals(intent.getAction()) && mCurrentState == State.ACTIVE) {
            // mApi is not null due to State.ACTIVE
            mApi.ignoreFolder(intent.getStringExtra(EXTRA_DEVICE_ID), intent.getStringExtra(EXTRA_FOLDER_ID), intent.getStringExtra(EXTRA_FOLDER_LABEL));
            mNotificationHandler.cancelConsentNotification(intent.getIntExtra(EXTRA_NOTIFICATION_ID, 0));
        } else if (ACTION_OVERRIDE_CHANGES.equals(intent.getAction()) && mCurrentState == State.ACTIVE) {
            mApi.overrideChanges(intent.getStringExtra(EXTRA_FOLDER_ID));
        }
        return START_STICKY;
    }

    /**
     * After run conditions monitored by {@link RunConditionMonitor} changed and
     * it had an influence on the decision to run/terminate syncthing, this
     * function is called to notify this class to run/terminate the syncthing binary.
     * {@link #onServiceStateChange} is called while applying the decision change.
     */
    private void onUpdatedShouldRunDecision(RunConditionCheckResult result) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mMainHandler.post(() -> applyShouldRunDecision(result));
            return;
        }
        applyShouldRunDecision(result);
    }

    private void applyShouldRunDecision(RunConditionCheckResult result) {
        if (mDestroyed || mDestroyScheduled) {
            return;
        }
        boolean newShouldRunDecision = result.isShouldRun();
        boolean reasonsChanged = !mCurrentCheckResult.getAndSet(result).equals(result);
        if (reasonsChanged) {
            onRunConditionCheckResultChange(result);
        }

        if (newShouldRunDecision != mLastDeterminedShouldRun) {
            Log.i(TAG, "shouldRun decision changed to " + newShouldRunDecision + " according to configured run conditions.");
            mLastDeterminedShouldRun = newShouldRunDecision;

            // React to the shouldRun condition change.
            if (newShouldRunDecision) {
                // Start syncthing.
                switch (mCurrentState) {
                    case DISABLED:
                    case INIT:
                        // HACK: Make sure there is no syncthing binary left running from an improper
                        // shutdown (eg Play Store update).
                        shutdown(State.INIT, () -> {
                            if (mLastDeterminedShouldRun && !mDestroyed && !mDestroyScheduled) {
                                launchStartupTask();
                            }
                        });
                        break;
                    case STARTING:
                    case ACTIVE:
                    case ERROR:
                        break;
                    default:
                        break;
                }
            } else {
                // Stop syncthing.
                if (mCurrentState == State.DISABLED) {
                    return;
                }
                Log.v(TAG, "Stopping syncthing");
                shutdown(State.DISABLED, () -> {});
            }
        }
    }

    /**
     * Prepares to launch the syncthing binary.
     */
    private void launchStartupTask() {
        launchStartupTask(false);
    }

    private void launchStartupTask(boolean resetDeltaIdxs) {
        Log.v(TAG, "Starting syncthing (resetDeltaIdxs=" + resetDeltaIdxs + ")");
        synchronized (mStateLock) {
            if (mCurrentState != State.INIT) {
                Log.e(TAG, "launchStartupTask: Wrong state " + mCurrentState + " detected. Cancelling.");
                return;
            }
        }

        // Safety check: Never overlap a replacement StartupTask while any previous worker
        // (from this or a destroyed service instance) is still inside ConfigXml; keep the
        // replacement pending until exit is confirmed on the shared process-wide gate.
        Runnable deferredLaunch = () -> {
            if (!mDestroyed && !mDestroyScheduled && mLastDeterminedShouldRun) {
                launchStartupTask(resetDeltaIdxs);
            }
        };
        if (startupTaskIsRunning() || mLifecycle.isWorkerActive()) {
            Log.w(TAG, "launchStartupTask: Previous StartupTask worker is still active; deferring launch.");
            if (!mLifecycle.runOrDeferAfterWorkerExit(deferredLaunch)) {
                return;
            }
        }
        long generation = mLifecycle.beginStartup(resetDeltaIdxs);
        if (generation == 0L) {
            Log.w(TAG, "launchStartupTask: Startup worker gate busy; deferring launch.");
            if (!mLifecycle.runOrDeferAfterWorkerExit(deferredLaunch)) {
                return;
            }
            generation = mLifecycle.beginStartup(resetDeltaIdxs);
            if (generation == 0L) {
                mLifecycle.runOrDeferAfterWorkerExit(deferredLaunch);
                return;
            }
        }
        long workerToken = mLifecycle.getWorkerTokenForGeneration(generation);
        onServiceStateChange(State.STARTING);
        mStartupTask = new StartupTask(this, generation, workerToken, sStartupWorkerGate);
        try {
            mStartupTask.executeOnExecutor(AsyncTask.THREAD_POOL_EXECUTOR);
        } catch (RuntimeException e) {
            mStartupTask = null;
            Runnable pending = mLifecycle.onWorkerExited(generation);
            if (pending != null) {
                sMainHandler.post(pending);
            }
            throw e;
        }
    }

    private boolean startupTaskIsRunning() {
        return mStartupTask != null
                && (mStartupTask.getStatus() == AsyncTask.Status.RUNNING || mStartupTask.isWorkerRunning());
    }

    private static final class StartupResult {
        final @Nullable ConfigXml config;
        final @Nullable ConfigXml.OpenConfigException error;

        StartupResult(@Nullable ConfigXml config, @Nullable ConfigXml.OpenConfigException error) {
            this.config = config;
            this.error = error;
        }
    }

    /**
     * Sets up the initial configuration, and updates the config when coming from an old
     * version. Keeps the loaded {@link ConfigXml} and any error task-local so a cancelled
     * or superseded worker thread can never mutate service state or overwrite a replacement,
     * and reports confirmed background exit so replacements never overlap config writes.
     */
    private static class StartupTask extends AsyncTask<Void, Void, StartupResult> {
        private static final int STATE_PENDING = 0;
        private static final int STATE_RUNNING = 1;
        private static final int STATE_SKIPPED = 2;
        private static final int STATE_FINISHED = 3;

        private final WeakReference<SyncthingService> refSyncthingService;
        private final long mGeneration;
        private final long mWorkerToken;
        private final StartupLifecycleCoordinator.WorkerGate mWorkerGate;
        private final CountDownLatch mBackgroundDone = new CountDownLatch(1);
        private final AtomicInteger mRunState = new AtomicInteger(STATE_PENDING);

        StartupTask(
                SyncthingService context,
                long generation,
                long workerToken,
                StartupLifecycleCoordinator.WorkerGate workerGate) {
            refSyncthingService = new WeakReference<>(context);
            mGeneration = generation;
            mWorkerToken = workerToken;
            mWorkerGate = workerGate;
        }

        long getGeneration() {
            return mGeneration;
        }

        long getWorkerToken() {
            return mWorkerToken;
        }

        boolean isWorkerRunning() {
            return mRunState.get() == STATE_RUNNING;
        }

        /**
         * Cancels the task and waits up to {@code timeoutMs} for confirmed background exit.
         * Returns {@code true} only if {@code doInBackground} either never started or has
         * completely exited its {@code finally} block; returns {@code false} if the worker
         * is still unwinding past the timeout.
         */
        boolean cancelAndAwaitExit(long timeoutMs) {
            cancel(true);
            if (mRunState.compareAndSet(STATE_PENDING, STATE_SKIPPED)) {
                mBackgroundDone.countDown();
                return true;
            }
            if (mRunState.get() == STATE_SKIPPED || mRunState.get() == STATE_FINISHED) {
                return true;
            }
            try {
                return mBackgroundDone.await(timeoutMs, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return mRunState.get() == STATE_FINISHED;
            }
        }

        @Override
        protected StartupResult doInBackground(Void... voids) {
            if (!mRunState.compareAndSet(STATE_PENDING, STATE_RUNNING)) {
                return null;
            }
            try {
                SyncthingService syncthingService = refSyncthingService.get();
                if (syncthingService == null || isCancelled()) {
                    return null;
                }
                try {
                    ConfigBackupManager.recoverInterruptedImportIfNeeded(syncthingService.getFilesDir());
                    if (isCancelled()) {
                        return null;
                    }
                    ConfigXml config = new ConfigXml(syncthingService);
                    if (isCancelled()) {
                        return null;
                    }
                    config.updateIfNeeded();
                    return new StartupResult(config, null);
                } catch (ConfigXml.OpenConfigException e) {
                    return new StartupResult(null, e);
                }
            } finally {
                mRunState.set(STATE_FINISHED);
                mBackgroundDone.countDown();
                // Always release the process-wide gate on the main looper even if the owning
                // SyncthingService instance was already destroyed or garbage-collected.
                sMainHandler.post(() -> {
                    SyncthingService owner = refSyncthingService.get();
                    if (owner != null) {
                        owner.clearStartupTaskIfMatching(mGeneration);
                    }
                    Runnable pending = mWorkerGate.onWorkerExited(mWorkerToken);
                    if (pending != null) {
                        pending.run();
                    }
                });
            }
        }

        @Override
        protected void onCancelled(StartupResult result) {
            onCancelled();
        }

        @Override
        protected void onCancelled() {
            SyncthingService syncthingService = refSyncthingService.get();
            if (syncthingService != null) {
                syncthingService.onStartupTaskCancelled(mGeneration);
            }
        }

        @Override
        protected void onPostExecute(StartupResult result) {
            // Get a reference to the service if it is still there.
            SyncthingService syncthingService = refSyncthingService.get();
            if (syncthingService != null) {
                syncthingService.onStartupTaskCompleteListener(mGeneration, result);
            }
        }
    }

    private void clearStartupTaskIfMatching(final long generation) {
        if (mStartupTask != null && mStartupTask.getGeneration() == generation) {
            mStartupTask = null;
        }
    }

    private void onStartupTaskCancelled(final long generation) {
        mLifecycle.onStartupTaskCancelled(generation);
        if (mDestroyScheduled && mLifecycle.isCurrentGeneration(generation)) {
            mDestroyScheduled = false;
            shutdown(State.DISABLED, () -> {});
            stopSelf();
        }
    }

    /**
     * Callback on {@link StartupTask#onPostExecute}, always running on the main thread.
     */
    private void onStartupTaskCompleteListener(final long generation, @Nullable StartupResult result) {
        clearStartupTaskIfMatching(generation);
        Runnable pending = mLifecycle.onWorkerExited(generation);
        if (pending != null) {
            sMainHandler.post(pending);
        }
        Boolean resetDeltaIdxsObj = mLifecycle.consumeStartupTaskCompletion(generation);
        if (resetDeltaIdxsObj == null) {
            Log.v(TAG, "onStartupTaskCompleteListener: Ignoring superseded StartupTask generation " + generation);
            return;
        }
        mStartupTask = null;
        if (mDestroyScheduled || mDestroyed) {
            Log.i(TAG, "onStartupTaskCompleteListener: Executing deferred shutdown before daemon launch");
            mDestroyScheduled = false;
            shutdown(State.DISABLED, () -> {});
            stopSelf();
            return;
        }
        if (!mLastDeterminedShouldRun) {
            Log.i(TAG, "onStartupTaskCompleteListener: Run conditions disabled during startup; stopping");
            shutdown(State.DISABLED, () -> {});
            return;
        }
        if (result == null || result.error != null || result.config == null) {
            synchronized (mStateLock) {
                if (mCurrentState != State.STARTING) {
                    return;
                }
                onServiceStateChange(State.ERROR);
            }
            mNotificationHandler.showCrashedNotification(R.string.config_create_failed, true);
            return;
        }
        mConfig = result.config;
        boolean resetDeltaIdxs = resetDeltaIdxsObj;

         if (mApi == null) {
             mApi = new RestApi(
                     this,
                     mConfig.getWebGuiUrl(),
                     mConfig.getApiKey(),
                     () -> onApiAvailable(generation),
                     reason -> onApiInitFailed(generation, reason),
                     () -> onServiceStateChange(mCurrentState));
             Log.i(TAG, "Web GUI will be available at " + mConfig.getWebGuiUrl());
         }

         // Start the syncthing binary.
         if (mSyncthingRunnable != null || mSyncthingRunnableThread != null) {
             Log.e(TAG, "onStartupTaskCompleteListener: Syncthing binary lifecycle violated");
             return;
         }
         mSyncthingRunnable = new SyncthingRunnable(
                 this,
                 SyncthingRunnable.Command.main,
                 resetDeltaIdxs,
                 (runnable, exitCode) -> mMainHandler.post(() -> onMainProcessExit(runnable, generation, exitCode)));
         mSyncthingRunnableThread = new Thread(mSyncthingRunnable);
         mSyncthingRunnableThread.start();

         /**
          * Wait for the web-gui of the native syncthing binary to come online.
          *
          * In case the binary is to be stopped, also be aware that another thread could request
          * to stop the binary in the time while waiting for the GUI to become active. See the comment
          * for {@link SyncthingService#onDestroy} for details.
          */
         if (mPollWebGuiAvailableTask == null) {
             mPollWebGuiAvailableTask = new PollWebGuiAvailableTask(
                this, getWebGuiUrl(), mConfig.getApiKey(), healthBody -> {
                    if (!mLifecycle.isCurrentGeneration(generation)) {
                        Log.v(TAG, "Ignoring health callback from superseded generation " + generation);
                        return;
                    }
                    Log.i(TAG, "Web GUI has come online at " + mConfig.getWebGuiUrl());
                    if (mApi != null) {
                        mApi.readConfigFromRestApi();
                    }
                }
             );
         }
     }

    /**
     * Called when authenticated REST initialization fails terminally after bounded retries.
     */
    private void onApiInitFailed(long generation, String reason) {
        if (!mLifecycle.isCurrentGeneration(generation)) {
            Log.v(TAG, "onApiInitFailed: Ignoring superseded generation " + generation);
            return;
        }
        Log.e(TAG, "Authenticated REST initialization failed (" + reason + "); stopping daemon");
        if (mDestroyScheduled || mDestroyed) {
            mDestroyScheduled = false;
            shutdown(State.DISABLED, () -> {});
            stopSelf();
            return;
        }
        shutdown(State.ERROR, () -> {});
        mNotificationHandler.showCrashedNotification(R.string.notification_crash_title, true);
    }

    /**
     * Handles exit of the current managed Syncthing daemon in both STARTING and ACTIVE states.
     */
    private void onMainProcessExit(SyncthingRunnable source, long generation, int exitCode) {
        if (source != mSyncthingRunnable) {
            Log.v(TAG, "onMainProcessExit: Ignoring exit from non-current runnable");
            return;
        }
        State stateSnapshot;
        synchronized (mStateLock) {
            stateSnapshot = mCurrentState;
        }
        StartupLifecycleCoordinator.ExitDecision decision = mLifecycle.onMainProcessExit(
                generation, stateSnapshot, exitCode, SystemClock.elapsedRealtime(), mLastDeterminedShouldRun);
        if (decision == StartupLifecycleCoordinator.ExitDecision.IGNORE) {
            return;
        }
        if (mDestroyScheduled || mDestroyed) {
            Log.i(TAG, "onMainProcessExit: Completing deferred shutdown after daemon exit " + exitCode);
            mDestroyScheduled = false;
            shutdown(State.DISABLED, () -> {});
            stopSelf();
            return;
        }
        switch (decision) {
            case RESTART:
                Log.i(TAG, "Syncthing requested restart (exit code " + exitCode + "); restarting via confirmed shutdown");
                shutdown(State.INIT, () -> {
                    if (mLastDeterminedShouldRun && !mDestroyScheduled && !mDestroyed) {
                        launchStartupTask(false);
                    } else {
                        synchronized (mStateLock) {
                            onServiceStateChange(State.DISABLED);
                        }
                    }
                });
                break;
            case CAP_EXHAUSTED_WITH_NOTIFICATION:
                Log.e(TAG, "Syncthing restart rate limit exceeded; entering ERROR and showing crash notification");
                shutdown(State.ERROR, () -> {});
                mNotificationHandler.showCrashedNotification(R.string.notification_crash_title, true);
                break;
            case CRASH_WITH_NOTIFICATION:
                Log.w(TAG, "Syncthing crashed (exit code " + exitCode + "); entering ERROR and showing crash notification");
                shutdown(State.ERROR, () -> {});
                mNotificationHandler.showCrashedNotification(R.string.notification_crash_title, true);
                break;
            case NO_RESTART:
                Log.w(TAG, "Syncthing exited with no-restart (exit code " + exitCode + "); entering DISABLED");
                shutdown(State.DISABLED, () -> {});
                break;
            case STOP:
                Log.i(TAG, "Syncthing stopped (exit code " + exitCode + "); cleaning up service state");
                shutdown(State.DISABLED, () -> {});
                break;
            case IGNORE:
            default:
                break;
        }
    }

    /**
     * Called when {@link RestApi} authenticated initialization completes.
     */
    private void onApiAvailable(long generation) {
        if (!mLifecycle.isCurrentGeneration(generation)) {
            Log.v(TAG, "onApiAvailable: Ignoring superseded generation " + generation);
            return;
        }
        if (mApi == null) {
            Log.e(TAG, "onApiAvailable: Did we stop the binary during startup? mApi == null");
            return;
        }
        synchronized (mStateLock) {
            if (mCurrentState != State.STARTING) {
                Log.e(TAG, "onApiAvailable: Wrong state " + mCurrentState + " detected. Cancelling callback.");
                return;
            }
            onServiceStateChange(State.ACTIVE);
        }

        /**
         * If the service instance got an onDestroy() event while being in
         * State.STARTING we'll shut down the syncthing binary now.
         */
        if (mDestroyScheduled || mDestroyed) {
            mDestroyScheduled = false;
            shutdown(State.DISABLED, () -> {});
            stopSelf();
            return;
        }

        if (mEventProcessor == null) {
            mEventProcessor = new EventProcessor(SyncthingService.this, mApi);
            mEventProcessor.start();
        }
    }

    @Override
    public SyncthingServiceBinder onBind(Intent intent) {
        return mBinder;
    }

    /**
     * Stops the native binary.
     * Shuts down RunConditionMonitor instance.
     */
    @Override
    public void onDestroy() {
        Log.v(TAG, "onDestroy");
        mDestroyed = true;
        if (mRunConditionMonitor != null) {
            /**
             * Shut down the OnDeviceStateChangedListener so we won't get interrupted by run
             * condition events that occur during shutdown.
             */
            mRunConditionMonitor.shutdown();
        }
        if (mNotificationHandler != null) {
            mNotificationHandler.setAppShutdownInProgress(true);
        }
        if (mStoragePermissionGranted) {
            Log.i(TAG, "Shutting down syncthing binary immediately");
            shutdown(State.DISABLED, () -> {});
        } else {
            // If the storage permission got revoked, we did not start the binary and
            // are in State.INIT requiring an immediate shutdown of this service class.
            Log.i(TAG, "Shutting down syncthing binary due to missing storage permission.");
            shutdown(State.DISABLED, () -> {});
        }
        if (mNotificationHandler != null) {
            mNotificationHandler.updatePersistentNotification(this);
            mNotificationHandler.onServiceDestroyed(this);
        }
        super.onDestroy();
    }

    /**
     * Stop Syncthing and all helpers like event processor and api handler.
     *
     * Sets {@link #mCurrentState} to newState, and calls onKilledListener once Syncthing is killed.
     */
    private void shutdown(State newState, SyncthingRunnable.OnSyncthingKilled onKilledListener) {
        shutdown(newState, onKilledListener, null);
    }

    private void shutdown(
            State newState,
            SyncthingRunnable.OnSyncthingKilled onKilledListener,
            @Nullable Runnable onShutdownFailed) {
        Log.i(TAG, "Shutting down background service");
        mLifecycle.invalidateCurrentGeneration();
        mLifecycle.clearPendingPostWorkerAction();
        synchronized(mStateLock) {
            onServiceStateChange(newState);
        }

        if (mPollWebGuiAvailableTask != null) {
            mPollWebGuiAvailableTask.cancelRequestsAndCallback();
            mPollWebGuiAvailableTask = null;
        }

        if (mEventProcessor != null) {
            mEventProcessor.stop();
            mEventProcessor = null;
        }

        if (mApi != null) {
            mApi.shutdown();
            mApi = null;
        }

        boolean shutdownConfirmed = true;
        if (mSyncthingRunnable != null) {
            boolean killed = mSyncthingRunnable.killSyncthing();
            boolean threadStopped = true;
            if (mSyncthingRunnableThread != null) {
                Log.v(TAG, "Waiting for mSyncthingRunnableThread to finish after killSyncthing ...");
                try {
                    mSyncthingRunnableThread.join(10000);
                    if (mSyncthingRunnableThread.isAlive()) {
                        Log.w(TAG, "mSyncthingRunnableThread still alive after join timeout; retrying killSyncthing");
                        killed = mSyncthingRunnable.killSyncthing();
                        mSyncthingRunnableThread.join(5000);
                    }
                } catch (InterruptedException e) {
                    Log.w(TAG, "mSyncthingRunnableThread InterruptedException");
                    Thread.currentThread().interrupt();
                }
                threadStopped = !mSyncthingRunnableThread.isAlive();
            }
            boolean stopConfirmed = killed && threadStopped && mSyncthingRunnable.isStopConfirmed();
            if (stopConfirmed) {
                Log.v(TAG, "Finished mSyncthingRunnableThread.");
                mSyncthingRunnableThread = null;
                mSyncthingRunnable = null;
            } else {
                Log.e(TAG, "Failed to confirm Syncthing shutdown (killed=" + killed
                        + ", threadStopped=" + threadStopped
                        + ", runnableStopConfirmed=" + mSyncthingRunnable.isStopConfirmed()
                        + "); retaining lifecycle references");
                shutdownConfirmed = false;
            }
        } else {
            // Clean up any verified orphan Syncthing process owned by this package/profile
            // even on a fresh service instance before mSyncthingRunnable is created.
            shutdownConfirmed = SyncthingRunnable.killOrphanSyncthing(this, mPreferences);
            if (!shutdownConfirmed) {
                Log.e(TAG, "Failed to confirm orphan Syncthing cleanup during shutdown");
            }
        }
        if (mStartupTask != null) {
            StartupTask taskToCancel = mStartupTask;
            Log.v(TAG, "Waiting for mStartupTask worker to exit after cancelling ...");
            boolean workerExited = taskToCancel.cancelAndAwaitExit(2000);
            if (workerExited) {
                mStartupTask = null;
                Runnable pending = mLifecycle.onWorkerExited(taskToCancel.getGeneration());
                if (pending != null) {
                    sMainHandler.post(pending);
                }
            } else {
                Log.w(TAG, "Previous StartupTask worker still unwinding past timeout; deferring replacement until exit");
            }
        }
        if (!shutdownConfirmed) {
            mLifecycle.clearPendingPostWorkerAction();
            synchronized(mStateLock) {
                onServiceStateChange(State.ERROR);
            }
            if (onShutdownFailed != null) {
                onShutdownFailed.run();
            }
            return;
        }
        if (mDestroyed || mDestroyScheduled) {
            mLifecycle.clearPendingPostWorkerAction();
            if (onShutdownFailed != null) {
                onShutdownFailed.run();
            }
            return;
        }
        if (mLifecycle.runOrDeferAfterWorkerExit(() -> {
            if (!mDestroyed && !mDestroyScheduled) {
                onKilledListener.onKilled();
            } else if (onShutdownFailed != null) {
                onShutdownFailed.run();
            }
        })) {
            onKilledListener.onKilled();
        }
    }

    public @Nullable RestApi getApi() {
        return mApi;
    }

    /**
     * Force re-evaluating run conditions immediately e.g. after
     * preferences were modified by {@link SettingsActivity}.
     */
    public void evaluateRunConditions() {
        if (mRunConditionMonitor == null) {
            return;
        }
        Log.v(TAG, "Forced re-evaluating run conditions ...");
        mRunConditionMonitor.updateShouldRunDecision();
    }

    /**
     * Register a listener for the syncthing API state changing.
     *
     * The listener is called immediately with the current state, and again whenever the state
     * changes. The call is always from the GUI thread.
     *
     * @see #unregisterOnServiceStateChangeListener
     */
    public void registerOnServiceStateChangeListener(OnServiceStateChangeListener listener) {
        // Make sure we don't send an invalid state or syncthing might show a "disabled" message
        // when it's just starting up.
        listener.onServiceStateChange(mCurrentState);
        mOnServiceStateChangeListeners.add(listener);
    }

    /**
     * Unregisters a previously registered listener.
     *
     * @see #registerOnServiceStateChangeListener
     */
    public void unregisterOnServiceStateChangeListener(OnServiceStateChangeListener listener) {
        mOnServiceStateChangeListeners.remove(listener);
    }

    /**
     * Called to notify listeners of an API change.
     */
    private void onServiceStateChange(State newState) {
        Log.v(TAG, "onServiceStateChange: from " + mCurrentState + " to " + newState);
        mCurrentState = newState;
        mHandler.post(() -> {
            if (!mDestroyed) {
                mNotificationHandler.updatePersistentNotification(this);
            }
            for (Iterator<OnServiceStateChangeListener> i = mOnServiceStateChangeListeners.iterator();
                 i.hasNext(); ) {
                OnServiceStateChangeListener listener = i.next();
                if (listener != null) {
                    listener.onServiceStateChange(mCurrentState);
                } else {
                    i.remove();
                }
            }
        });
    }

    public void registerOnRunConditionCheckResultChange(OnRunConditionCheckResultListener listener) {
        listener.onRunConditionCheckResultChanged(mCurrentCheckResult.get());
        mOnRunConditionCheckResultListeners.add(listener);
    }

    public void unregisterOnRunConditionCheckResultChange(OnRunConditionCheckResultListener listener) {
        mOnRunConditionCheckResultListeners.remove(listener);
    }

    private void onRunConditionCheckResultChange(RunConditionCheckResult result) {
        mHandler.post(() -> {
            for (Iterator<OnRunConditionCheckResultListener> i = mOnRunConditionCheckResultListeners.iterator();
                 i.hasNext(); ) {
                OnRunConditionCheckResultListener listener = i.next();
                if (listener != null) {
                    listener.onRunConditionCheckResultChanged(result);
                } else {
                    i.remove();
                }
            }
        });
    }


    public URL getWebGuiUrl() {
        return mConfig.getWebGuiUrl();
    }

    public State getCurrentState() {
        return mCurrentState;
    }

    public RunConditionCheckResult getCurrentRunConditionCheckResult() {
        return mCurrentCheckResult.get();
    }

    public NotificationHandler getNotificationHandler() {
        return mNotificationHandler;
    }

    public interface OnConfigImportListener {
        void onImportComplete(boolean success);
    }

    /**
     * Exports all 5 local config and key files to {@link Constants#EXPORT_PATH} via a validated
     * staging copy and atomic swap.
     *
     * @return True if export completed and verified cleanly, false otherwise.
     */
    public boolean exportConfig() {
        boolean exported = ConfigBackupManager.exportConfig(getFilesDir(), Constants.EXPORT_PATH);
        if (!exported) {
            Log.w(TAG, "Failed to export config");
        }
        return exported;
    }

    /**
     * Validates all 5 backup files in {@link Constants#EXPORT_PATH}, confirms the Syncthing core
     * is stopped, atomically commits the replacement files (preserving or resetting the index
     * strictly according to device certificate identity), and delivers the real outcome on the
     * main thread.
     */
    public void importConfig(@Nullable OnConfigImportListener listener) {
        if (ConfigBackupManager.recoverInterruptedExport(Constants.EXPORT_PATH)
                == ConfigBackupManager.RecoveryResult.FAILED) {
            Log.e(TAG, "Refusing to import config because an interrupted export could not be recovered");
            deliverImportResult(listener, false);
            return;
        }
        if (!ConfigBackupManager.isValidBackupSet(Constants.EXPORT_PATH)) {
            deliverImportResult(listener, false);
            return;
        }
        shutdown(State.INIT, () -> {
            boolean committed = ConfigBackupManager.importConfig(getFilesDir(), Constants.EXPORT_PATH);
            if (committed) {
                launchStartupTask();
            } else {
                Log.w(TAG, "Failed to import config; leaving Syncthing stopped");
                if (!mDestroyed && !mDestroyScheduled) {
                    boolean unrecovered = ConfigBackupManager.hasUnrecoveredImport(getFilesDir());
                    synchronized (mStateLock) {
                        onServiceStateChange(unrecovered ? State.ERROR : State.DISABLED);
                    }
                }
            }
            deliverImportResult(listener, committed);
        }, () -> {
            Log.e(TAG, "Refusing to import config because Syncthing shutdown was not confirmed");
            deliverImportResult(listener, false);
        });
    }

    private void deliverImportResult(@Nullable OnConfigImportListener listener, boolean success) {
        if (listener == null) {
            return;
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            listener.onImportComplete(success);
        } else {
            mMainHandler.post(() -> listener.onImportComplete(success));
        }
    }
}
