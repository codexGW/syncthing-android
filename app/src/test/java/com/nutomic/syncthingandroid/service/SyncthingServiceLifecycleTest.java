package com.nutomic.syncthingandroid.service;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class SyncthingServiceLifecycleTest {

    @Test
    public void oldStartupTaskCancellationCannotClearReplacementDeltaResetFlag() {
        StartupLifecycleCoordinator coordinator =
                new StartupLifecycleCoordinator(new SyncthingRunnable.RestartRateLimiter());

        // Initial ordinary startup (generation 1).
        long oldGen = coordinator.beginStartup(false);

        // ACTION_RESET_DELTAS shuts down and launches replacement StartupTask with resetDeltaIdxs=true.
        coordinator.invalidateCurrentGeneration();
        long replacementGen = coordinator.beginStartup(true);

        // Queued onCancelled() and even a late completion from the old StartupTask arrive after
        // the replacement has started; neither may clear or consume the replacement's flag.
        coordinator.onStartupTaskCancelled(oldGen);
        assertNull(coordinator.consumeStartupTaskCompletion(oldGen));
        assertFalse(coordinator.isCurrentGeneration(oldGen));
        assertTrue(coordinator.isCurrentGeneration(replacementGen));

        // Replacement completes and receives resetDeltaIdxs == true exactly once.
        Boolean delivered = coordinator.consumeStartupTaskCompletion(replacementGen);
        assertEquals(Boolean.TRUE, delivered);
        assertNull(coordinator.consumeStartupTaskCompletion(replacementGen));
    }

    @Test
    public void exit3IsHandledInBothStartingAndActiveAndCapExhaustionEscalatesToErrorNotification() {
        SyncthingRunnable.RestartRateLimiter limiter =
                new SyncthingRunnable.RestartRateLimiter(3, 300_000L);
        StartupLifecycleCoordinator coordinator = new StartupLifecycleCoordinator(limiter);

        // 1st exit 3 during STARTING must NOT be dropped.
        long gen1 = coordinator.beginStartup(false);
        assertEquals(
                StartupLifecycleCoordinator.ExitDecision.RESTART,
                coordinator.onMainProcessExit(gen1, SyncthingService.State.STARTING, 3, 1_000L));

        // 2nd exit 3 during ACTIVE.
        coordinator.invalidateCurrentGeneration();
        long gen2 = coordinator.beginStartup(false);
        assertEquals(
                StartupLifecycleCoordinator.ExitDecision.RESTART,
                coordinator.onMainProcessExit(gen2, SyncthingService.State.ACTIVE, 3, 2_000L));

        // 3rd exit 3 during STARTING.
        coordinator.invalidateCurrentGeneration();
        long gen3 = coordinator.beginStartup(false);
        assertEquals(
                StartupLifecycleCoordinator.ExitDecision.RESTART,
                coordinator.onMainProcessExit(gen3, SyncthingService.State.STARTING, 3, 3_000L));

        // 4th exit 3 within 5 minutes exhausts the cap and escalates to ERROR + forced notification.
        coordinator.invalidateCurrentGeneration();
        long gen4 = coordinator.beginStartup(false);
        assertEquals(
                StartupLifecycleCoordinator.ExitDecision.CAP_EXHAUSTED_WITH_NOTIFICATION,
                coordinator.onMainProcessExit(gen4, SyncthingService.State.STARTING, 3, 4_000L));
    }

    @Test
    public void staleGenerationOrInactiveStateExitsAreIgnored() {
        StartupLifecycleCoordinator coordinator =
                new StartupLifecycleCoordinator(new SyncthingRunnable.RestartRateLimiter());

        long oldGen = coordinator.beginStartup(false);
        coordinator.invalidateCurrentGeneration();
        long newGen = coordinator.beginStartup(false);

        assertEquals(
                StartupLifecycleCoordinator.ExitDecision.IGNORE,
                coordinator.onMainProcessExit(oldGen, SyncthingService.State.ACTIVE, 3, 1_000L));
        assertEquals(
                StartupLifecycleCoordinator.ExitDecision.IGNORE,
                coordinator.onMainProcessExit(newGen, SyncthingService.State.DISABLED, 1, 2_000L));
        assertEquals(
                StartupLifecycleCoordinator.ExitDecision.CRASH_WITH_NOTIFICATION,
                coordinator.onMainProcessExit(newGen, SyncthingService.State.STARTING, 1, 3_000L));
        assertEquals(
                StartupLifecycleCoordinator.ExitDecision.NO_RESTART,
                coordinator.onMainProcessExit(newGen, SyncthingService.State.ACTIVE, 5, 4_000L));
    }

    @Test
    public void exit3DoesNotRestartWhenRunConditionsForbidRunning() {
        SyncthingRunnable.RestartRateLimiter limiter =
                new SyncthingRunnable.RestartRateLimiter(3, 300_000L);
        StartupLifecycleCoordinator coordinator = new StartupLifecycleCoordinator(limiter);

        long gen = coordinator.beginStartup(false);
        assertEquals(
                StartupLifecycleCoordinator.ExitDecision.STOP,
                coordinator.onMainProcessExit(gen, SyncthingService.State.ACTIVE, 3, 1_000L, false));
        // Must not consume a restart budget slot when suppressed by run conditions.
        assertEquals(
                StartupLifecycleCoordinator.ExitDecision.RESTART,
                coordinator.onMainProcessExit(gen, SyncthingService.State.ACTIVE, 3, 2_000L, true));
    }
}
