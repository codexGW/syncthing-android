package com.nutomic.syncthingandroid.service;

import org.junit.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class SyncthingServiceLifecycleTest {

    @Test
    public void oldStartupTaskCancellationCannotClearReplacementDeltaResetFlag() {
        StartupLifecycleCoordinator coordinator =
                new StartupLifecycleCoordinator(new SyncthingRunnable.RestartRateLimiter());

        // Initial ordinary startup (generation 1).
        long oldGen = coordinator.beginStartup(false);

        // ACTION_RESET_DELTAS shuts down, old worker exits, replacement starts with resetDeltaIdxs=true.
        coordinator.invalidateCurrentGeneration();
        coordinator.onWorkerExited(oldGen);
        long replacementGen = coordinator.beginStartup(true);
        assertTrue(replacementGen > 0L);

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
        coordinator.onWorkerExited(gen1);
        long gen2 = coordinator.beginStartup(false);
        assertEquals(
                StartupLifecycleCoordinator.ExitDecision.RESTART,
                coordinator.onMainProcessExit(gen2, SyncthingService.State.ACTIVE, 3, 2_000L));

        // 3rd exit 3 during STARTING.
        coordinator.invalidateCurrentGeneration();
        coordinator.onWorkerExited(gen2);
        long gen3 = coordinator.beginStartup(false);
        assertEquals(
                StartupLifecycleCoordinator.ExitDecision.RESTART,
                coordinator.onMainProcessExit(gen3, SyncthingService.State.STARTING, 3, 3_000L));

        // 4th exit 3 within 5 minutes exhausts the cap and escalates to ERROR + forced notification.
        coordinator.invalidateCurrentGeneration();
        coordinator.onWorkerExited(gen3);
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
        coordinator.onWorkerExited(oldGen);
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

    @Test
    public void cancelledStartupWorkerHeldPastTimeoutDefersReplacementUntilWorkerExits() throws Exception {
        StartupLifecycleCoordinator coordinator =
                new StartupLifecycleCoordinator(new SyncthingRunnable.RestartRateLimiter());

        CountDownLatch worker1EnteredConfigWrite = new CountDownLatch(1);
        CountDownLatch releaseWorker1ConfigWrite = new CountDownLatch(1);
        CountDownLatch worker1Exited = new CountDownLatch(1);
        CountDownLatch worker2Finished = new CountDownLatch(1);

        AtomicInteger activeConfigWriters = new AtomicInteger(0);
        AtomicBoolean overlapDetected = new AtomicBoolean(false);
        AtomicBoolean replacementStarted = new AtomicBoolean(false);
        AtomicReference<Runnable> deliveredPending = new AtomicReference<>();

        long gen1 = coordinator.beginStartup(false);
        assertTrue(gen1 > 0L);

        Thread worker1 = new Thread(() -> {
            try {
                if (activeConfigWriters.incrementAndGet() > 1) {
                    overlapDetected.set(true);
                }
                worker1EnteredConfigWrite.countDown();
                // Hold the simulated ConfigXml write past the shutdown await timeout.
                assertTrue(releaseWorker1ConfigWrite.await(5, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                activeConfigWriters.decrementAndGet();
                deliveredPending.set(coordinator.onWorkerExited(gen1));
                worker1Exited.countDown();
            }
        });
        worker1.start();

        assertTrue(worker1EnteredConfigWrite.await(5, TimeUnit.SECONDS));

        // Simulate shutdown cancelling Worker 1 and timing out while Worker 1 is still writing config.
        coordinator.invalidateCurrentGeneration();
        coordinator.clearPendingPostWorkerAction();
        assertFalse("Worker 1 must still be held past timeout", worker1Exited.await(50, TimeUnit.MILLISECONDS));
        assertTrue(coordinator.isWorkerActive());

        // Attempting to start a replacement directly while Worker 1 is active must be refused.
        assertEquals(0L, coordinator.beginStartup(true));

        // Defer replacement until Worker 1 confirms exit.
        Runnable replacementAction = () -> {
            replacementStarted.set(true);
            long gen2 = coordinator.beginStartup(true);
            assertTrue(gen2 > 0L);
            if (activeConfigWriters.incrementAndGet() > 1) {
                overlapDetected.set(true);
            }
            activeConfigWriters.decrementAndGet();
            assertEquals(Boolean.TRUE, coordinator.consumeStartupTaskCompletion(gen2));
            coordinator.onWorkerExited(gen2);
            worker2Finished.countDown();
        };
        assertFalse(coordinator.runOrDeferAfterWorkerExit(replacementAction));

        // Verify replacement remains pending while Worker 1 is still inside the config write.
        assertFalse(worker1Exited.await(50, TimeUnit.MILLISECONDS));
        assertFalse(replacementStarted.get());
        assertFalse(overlapDetected.get());

        // Release Worker 1; once it exits, the deferred replacement executes with zero overlap.
        releaseWorker1ConfigWrite.countDown();
        assertTrue(worker1Exited.await(5, TimeUnit.SECONDS));
        assertFalse(coordinator.isWorkerActive());

        Runnable pending = deliveredPending.get();
        assertNotNull(pending);
        pending.run();

        assertTrue(worker2Finished.await(5, TimeUnit.SECONDS));
        assertTrue(replacementStarted.get());
        assertFalse(overlapDetected.get());
        assertFalse(coordinator.isWorkerActive());
    }

    @Test
    public void subsequentShutdownClearsDeferredReplacementBeforeWorkerExits() {
        StartupLifecycleCoordinator coordinator =
                new StartupLifecycleCoordinator(new SyncthingRunnable.RestartRateLimiter());

        long gen1 = coordinator.beginStartup(false);
        coordinator.invalidateCurrentGeneration();
        AtomicBoolean staleReplacementRan = new AtomicBoolean(false);
        assertFalse(coordinator.runOrDeferAfterWorkerExit(() -> staleReplacementRan.set(true)));

        // A later stop (e.g., run conditions disabled or service destroyed) clears the pending action.
        coordinator.clearPendingPostWorkerAction();
        Runnable pending = coordinator.onWorkerExited(gen1);
        assertNull(pending);
        assertFalse(staleReplacementRan.get());
        assertFalse(coordinator.isWorkerActive());
    }

    @Test
    public void serviceRecreationDefersSecondStartupUntilDestroyedServiceWorkerExits() throws Exception {
        StartupLifecycleCoordinator.WorkerGate sharedGate = new StartupLifecycleCoordinator.WorkerGate();
        StartupLifecycleCoordinator service1 =
                new StartupLifecycleCoordinator(new SyncthingRunnable.RestartRateLimiter(), sharedGate);
        StartupLifecycleCoordinator service2 =
                new StartupLifecycleCoordinator(new SyncthingRunnable.RestartRateLimiter(), sharedGate);

        CountDownLatch service1EnteredConfigWrite = new CountDownLatch(1);
        CountDownLatch releaseService1ConfigWrite = new CountDownLatch(1);
        CountDownLatch service1WorkerExited = new CountDownLatch(1);
        CountDownLatch service2WorkerCompleted = new CountDownLatch(1);

        AtomicInteger activeWriters = new AtomicInteger(0);
        AtomicBoolean overlapDetected = new AtomicBoolean(false);
        AtomicBoolean service2Started = new AtomicBoolean(false);
        AtomicReference<Runnable> deliveredToMain = new AtomicReference<>();

        // Service 1 starts Worker 1 and acquires the shared process-wide gate.
        long gen1 = service1.beginStartup(false);
        assertTrue(gen1 > 0L);
        long token1 = service1.getWorkerTokenForGeneration(gen1);
        assertTrue(token1 > 0L);

        Thread service1Worker = new Thread(() -> {
            try {
                if (activeWriters.incrementAndGet() > 1) {
                    overlapDetected.set(true);
                }
                service1EnteredConfigWrite.countDown();
                // Hold the simulated ConfigXml write past Service 1's onDestroy() and until
                // Service 2 has already requested startup.
                assertTrue(releaseService1ConfigWrite.await(5, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                activeWriters.decrementAndGet();
                // Releases the shared gate directly (even if Service 1 was destroyed/GC'd).
                deliveredToMain.set(sharedGate.onWorkerExited(token1));
                service1WorkerExited.countDown();
            }
        });
        service1Worker.start();
        assertTrue(service1EnteredConfigWrite.await(5, TimeUnit.SECONDS));

        // Service 1 is destroyed while Worker 1 is still inside ConfigXml past timeout.
        service1.invalidateCurrentGeneration();
        service1.clearPendingPostWorkerAction();
        assertFalse(service1WorkerExited.await(50, TimeUnit.MILLISECONDS));
        assertTrue(sharedGate.isWorkerActive());

        // Android recreates SyncthingService (service2) on the same process-wide WorkerGate.
        assertTrue(service2.isWorkerActive());
        assertEquals(0L, service2.beginStartup(false));

        Runnable service2DeferredLaunch = () -> {
            service2Started.set(true);
            long gen2 = service2.beginStartup(false);
            assertTrue(gen2 > 0L);
            if (activeWriters.incrementAndGet() > 1) {
                overlapDetected.set(true);
            }
            activeWriters.decrementAndGet();
            assertEquals(Boolean.FALSE, service2.consumeStartupTaskCompletion(gen2));
            service2.onWorkerExited(gen2);
            service2WorkerCompleted.countDown();
        };
        assertFalse(service2.runOrDeferAfterWorkerExit(service2DeferredLaunch));

        // Clearing Service 1's pending actions later must never drop Service 2's pending launch.
        service1.clearPendingPostWorkerAction();

        // Service 2 must stay deferred while Service 1's worker is still writing ConfigXml.
        assertFalse(service1WorkerExited.await(50, TimeUnit.MILLISECONDS));
        assertFalse(service2Started.get());
        assertFalse(overlapDetected.get());

        // Release Service 1's worker; the shared gate delivers Service 2's deferred launch.
        releaseService1ConfigWrite.countDown();
        assertTrue(service1WorkerExited.await(5, TimeUnit.SECONDS));
        assertFalse(sharedGate.isWorkerActive());

        Runnable pending = deliveredToMain.get();
        assertNotNull(pending);
        pending.run();

        assertTrue(service2WorkerCompleted.await(5, TimeUnit.SECONDS));
        assertTrue(service2Started.get());
        assertFalse(overlapDetected.get());
        assertFalse(sharedGate.isWorkerActive());
    }
}
