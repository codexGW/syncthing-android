package com.nutomic.syncthingandroid.service;

/**
 * Coordinates startup generations, non-overlapping {@code StartupTask} worker execution,
 * per-task {@code --debug-reset-delta-idxs} delivery, and main-daemon exit decisions across
 * {@link SyncthingService.State#STARTING} and {@link SyncthingService.State#ACTIVE}.
 */
final class StartupLifecycleCoordinator {

    enum ExitDecision {
        IGNORE,
        STOP,
        RESTART,
        NO_RESTART,
        CRASH_WITH_NOTIFICATION,
        CAP_EXHAUSTED_WITH_NOTIFICATION,
    }

    private final SyncthingRunnable.RestartRateLimiter mRestartLimiter;
    private long mCurrentGeneration;
    private long mActiveStartupTaskGeneration;
    private boolean mActiveStartupTaskResetDeltaIdxs;
    private long mRunningWorkerGeneration;
    private Runnable mPendingPostWorkerAction;

    StartupLifecycleCoordinator(SyncthingRunnable.RestartRateLimiter restartLimiter) {
        mRestartLimiter = restartLimiter;
    }

    /**
     * Begins a new startup generation if no previous startup worker is still active.
     * Returns {@code 0} if a previous worker has not yet confirmed exit.
     */
    synchronized long beginStartup(boolean resetDeltaIdxs) {
        if (mRunningWorkerGeneration != 0) {
            return 0L;
        }
        mCurrentGeneration++;
        mActiveStartupTaskGeneration = mCurrentGeneration;
        mActiveStartupTaskResetDeltaIdxs = resetDeltaIdxs;
        mRunningWorkerGeneration = mCurrentGeneration;
        mPendingPostWorkerAction = null;
        return mCurrentGeneration;
    }

    synchronized boolean isWorkerActive() {
        return mRunningWorkerGeneration != 0;
    }

    synchronized void invalidateCurrentGeneration() {
        mCurrentGeneration++;
        mActiveStartupTaskGeneration = 0;
        mActiveStartupTaskResetDeltaIdxs = false;
    }

    synchronized void clearPendingPostWorkerAction() {
        mPendingPostWorkerAction = null;
    }

    /**
     * If no startup worker is active, returns {@code true} so the caller can run {@code action}
     * immediately. Otherwise stores {@code action} (replacing any older pending action) to be
     * returned once the active worker confirms exit via {@link #onWorkerExited(long)}.
     */
    synchronized boolean runOrDeferAfterWorkerExit(Runnable action) {
        if (mRunningWorkerGeneration == 0) {
            return true;
        }
        mPendingPostWorkerAction = action;
        return false;
    }

    /**
     * Records confirmed exit of {@code taskGeneration}'s background worker and returns any
     * deferred post-exit action waiting on it. Idempotent for stale or already-cleared workers.
     */
    synchronized Runnable onWorkerExited(long taskGeneration) {
        if (taskGeneration == 0 || taskGeneration != mRunningWorkerGeneration) {
            return null;
        }
        mRunningWorkerGeneration = 0;
        Runnable pending = mPendingPostWorkerAction;
        mPendingPostWorkerAction = null;
        return pending;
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
