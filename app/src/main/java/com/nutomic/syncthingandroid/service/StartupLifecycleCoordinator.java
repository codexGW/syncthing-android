package com.nutomic.syncthingandroid.service;

/**
 * Coordinates startup generations, process-wide non-overlapping {@code StartupTask} worker
 * ownership across restarts and service recreations, per-task {@code --debug-reset-delta-idxs}
 * delivery, and main-daemon exit decisions across {@link SyncthingService.State#STARTING} and
 * {@link SyncthingService.State#ACTIVE}.
 */
final class StartupLifecycleCoordinator {

    /**
     * Process-wide startup worker gate shared across {@link SyncthingService} instances so
     * recreating the service while a previous {@code StartupTask} is still writing
     * {@code config.xml} cannot start an overlapping writer.
     */
    static final class WorkerGate {
        private long mNextToken;
        private long mActiveToken;
        private Object mPendingOwner;
        private Runnable mPendingAction;

        synchronized long tryAcquire() {
            if (mActiveToken != 0L) {
                return 0L;
            }
            mNextToken++;
            mActiveToken = mNextToken;
            mPendingOwner = null;
            mPendingAction = null;
            return mActiveToken;
        }

        synchronized boolean isWorkerActive() {
            return mActiveToken != 0L;
        }

        synchronized boolean runOrDeferAfterWorkerExit(Object owner, Runnable action) {
            if (mActiveToken == 0L) {
                return true;
            }
            mPendingOwner = owner;
            mPendingAction = action;
            return false;
        }

        synchronized void clearPendingForOwner(Object owner) {
            if (mPendingOwner == owner) {
                mPendingOwner = null;
                mPendingAction = null;
            }
        }

        synchronized Runnable onWorkerExited(long token) {
            if (token == 0L || token != mActiveToken) {
                return null;
            }
            mActiveToken = 0L;
            Runnable pending = mPendingAction;
            mPendingOwner = null;
            mPendingAction = null;
            return pending;
        }
    }

    enum ExitDecision {
        IGNORE,
        STOP,
        RESTART,
        NO_RESTART,
        CRASH_WITH_NOTIFICATION,
        CAP_EXHAUSTED_WITH_NOTIFICATION,
    }

    private final SyncthingRunnable.RestartRateLimiter mRestartLimiter;
    private final WorkerGate mWorkerGate;
    private long mCurrentGeneration;
    private long mActiveStartupTaskGeneration;
    private boolean mActiveStartupTaskResetDeltaIdxs;
    private long mOwnedWorkerGeneration;
    private long mOwnedWorkerToken;

    StartupLifecycleCoordinator(SyncthingRunnable.RestartRateLimiter restartLimiter) {
        this(restartLimiter, new WorkerGate());
    }

    StartupLifecycleCoordinator(
            SyncthingRunnable.RestartRateLimiter restartLimiter,
            WorkerGate sharedWorkerGate) {
        mRestartLimiter = restartLimiter;
        mWorkerGate = sharedWorkerGate;
    }

    WorkerGate getWorkerGate() {
        return mWorkerGate;
    }

    /**
     * Begins a new startup generation if no startup worker in the shared {@link WorkerGate}
     * is currently active. Returns {@code 0} if a previous worker has not yet confirmed exit.
     */
    synchronized long beginStartup(boolean resetDeltaIdxs) {
        long token = mWorkerGate.tryAcquire();
        if (token == 0L) {
            return 0L;
        }
        mCurrentGeneration++;
        mActiveStartupTaskGeneration = mCurrentGeneration;
        mActiveStartupTaskResetDeltaIdxs = resetDeltaIdxs;
        mOwnedWorkerGeneration = mCurrentGeneration;
        mOwnedWorkerToken = token;
        return mCurrentGeneration;
    }

    synchronized long getWorkerTokenForGeneration(long generation) {
        return (generation != 0L && generation == mOwnedWorkerGeneration) ? mOwnedWorkerToken : 0L;
    }

    boolean isWorkerActive() {
        return mWorkerGate.isWorkerActive();
    }

    synchronized void invalidateCurrentGeneration() {
        mCurrentGeneration++;
        mActiveStartupTaskGeneration = 0;
        mActiveStartupTaskResetDeltaIdxs = false;
    }

    void clearPendingPostWorkerAction() {
        mWorkerGate.clearPendingForOwner(this);
    }

    /**
     * If no startup worker is active in the shared gate, returns {@code true} so the caller
     * can run {@code action} immediately. Otherwise stores {@code action} owned by this
     * coordinator to be returned once the active worker confirms exit.
     */
    boolean runOrDeferAfterWorkerExit(Runnable action) {
        return mWorkerGate.runOrDeferAfterWorkerExit(this, action);
    }

    /**
     * Records confirmed exit of {@code taskGeneration}'s background worker and returns any
     * deferred post-exit action waiting on the shared gate. Idempotent for stale/cleared workers.
     */
    Runnable onWorkerExited(long taskGeneration) {
        final long token;
        synchronized (this) {
            if (taskGeneration == 0L || taskGeneration != mOwnedWorkerGeneration) {
                return null;
            }
            token = mOwnedWorkerToken;
            mOwnedWorkerGeneration = 0L;
            mOwnedWorkerToken = 0L;
        }
        return mWorkerGate.onWorkerExited(token);
    }

    synchronized boolean isCurrentGeneration(long generation) {
        return generation != 0 && generation == mCurrentGeneration;
    }

    synchronized void onStartupTaskCancelled(long taskGeneration) {
        if (taskGeneration != 0 && taskGeneration == mActiveStartupTaskGeneration) {
            mActiveStartupTaskGeneration = 0;
            mActiveStartupTaskResetDeltaIdxs = false;
        }
    }

    /**
     * Validates that the completing {@code StartupTask} still owns the active generation and
     * returns its one-shot {@code resetDeltaIdxs} flag, or {@code null} if superseded/cancelled.
     */
    synchronized Boolean consumeStartupTaskCompletion(long taskGeneration) {
        if (taskGeneration == 0
                || taskGeneration != mCurrentGeneration
                || taskGeneration != mActiveStartupTaskGeneration) {
            return null;
        }
        boolean resetDeltaIdxs = mActiveStartupTaskResetDeltaIdxs;
        mActiveStartupTaskGeneration = 0;
        mActiveStartupTaskResetDeltaIdxs = false;
        return resetDeltaIdxs;
    }

    synchronized ExitDecision onMainProcessExit(
            long generation,
            SyncthingService.State currentState,
            int exitCode,
            long nowMs) {
        return onMainProcessExit(generation, currentState, exitCode, nowMs, true);
    }

    synchronized ExitDecision onMainProcessExit(
            long generation,
            SyncthingService.State currentState,
            int exitCode,
            long nowMs,
            boolean shouldRun) {
        if (generation == 0 || generation != mCurrentGeneration) {
            return ExitDecision.IGNORE;
        }
        if (currentState != SyncthingService.State.STARTING
                && currentState != SyncthingService.State.ACTIVE) {
            return ExitDecision.IGNORE;
        }
        switch (SyncthingRunnable.classifyExitCode(exitCode)) {
            case STOP:
                return ExitDecision.STOP;
            case NO_RESTART:
                return ExitDecision.NO_RESTART;
            case RESTART:
                if (!shouldRun) {
                    return ExitDecision.STOP;
                }
                if (mRestartLimiter.allowRestart(nowMs)) {
                    return ExitDecision.RESTART;
                }
                return ExitDecision.CAP_EXHAUSTED_WITH_NOTIFICATION;
            case CRASH:
            default:
                return ExitDecision.CRASH_WITH_NOTIFICATION;
        }
    }
}
