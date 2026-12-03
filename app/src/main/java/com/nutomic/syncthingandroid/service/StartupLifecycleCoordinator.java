package com.nutomic.syncthingandroid.service;

/**
 * Coordinates startup generations, per-task {@code --debug-reset-delta-idxs} delivery,
 * and main-daemon exit decisions across {@link SyncthingService.State#STARTING} and
 * {@link SyncthingService.State#ACTIVE}.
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

    StartupLifecycleCoordinator(SyncthingRunnable.RestartRateLimiter restartLimiter) {
        mRestartLimiter = restartLimiter;
    }

    synchronized long beginStartup(boolean resetDeltaIdxs) {
        mCurrentGeneration++;
        mActiveStartupTaskGeneration = mCurrentGeneration;
        mActiveStartupTaskResetDeltaIdxs = resetDeltaIdxs;
        return mCurrentGeneration;
    }

    synchronized void invalidateCurrentGeneration() {
        mCurrentGeneration++;
        mActiveStartupTaskGeneration = 0;
        mActiveStartupTaskResetDeltaIdxs = false;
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
