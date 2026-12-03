package com.nutomic.syncthingandroid.service;

import com.nutomic.syncthingandroid.model.Config;
import com.nutomic.syncthingandroid.model.SystemInfo;

import org.junit.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

public class RestApiInitCoordinatorTest {

    private static final String VALID_VERSION = "{\"version\":\"v2.1.7\"}";
    private static final String VALID_CONFIG = "{"
            + "\"version\":37,"
            + "\"folders\":[],"
            + "\"devices\":[],"
            + "\"gui\":{\"enabled\":true,\"address\":\"127.0.0.1:8384\"},"
            + "\"options\":{\"urAccepted\":-1}"
            + "}";
    private static final String VALID_STATUS = "{\"myID\":\"ABCDEFG-HIJKLMN-OPQRSTU-VWXYZ01-2345678-9ABCDEF-GHIJKLM-NOPQRST\",\"urVersionMax\":3}";

    private static final class RecordingScheduler implements RestApiInitCoordinator.Scheduler {
        final Queue<Runnable> tasks = new ArrayDeque<>();
        final List<Long> delays = new ArrayList<>();
        int cancelCount;

        @Override
        public void schedule(Runnable task, long delayMs) {
            tasks.add(task);
            delays.add(delayMs);
        }

        @Override
        public void cancelAll() {
            tasks.clear();
            cancelCount++;
        }

        boolean runNext() {
            Runnable next = tasks.poll();
            if (next == null) {
                return false;
            }
            next.run();
            return true;
        }
    }

    private static final class RecordingListener implements RestApiInitCoordinator.CompletionListener {
        int successCount;
        int failureCount;
        String lastVersion;
        Config lastConfig;
        SystemInfo lastSystemInfo;
        String lastFailureReason;

        @Override
        public void onInitSuccess(String version, Config config, SystemInfo systemInfo) {
            successCount++;
            lastVersion = version;
            lastConfig = config;
            lastSystemInfo = systemInfo;
        }

        @Override
        public void onInitFailure(String reason) {
            failureCount++;
            lastFailureReason = reason;
        }
    }

    private static final class QueuedTransport implements RestApiInitCoordinator.Transport {
        final List<RestApiInitCoordinator.ResponseCallback> versionCallbacks = new ArrayList<>();
        final List<RestApiInitCoordinator.ResponseCallback> configCallbacks = new ArrayList<>();
        final List<RestApiInitCoordinator.ResponseCallback> statusCallbacks = new ArrayList<>();

        @Override
        public void fetchVersion(RestApiInitCoordinator.ResponseCallback callback) {
            versionCallbacks.add(callback);
        }

        @Override
        public void fetchConfig(RestApiInitCoordinator.ResponseCallback callback) {
            configCallbacks.add(callback);
        }

        @Override
        public void fetchSystemInfo(RestApiInitCoordinator.ResponseCallback callback) {
            statusCallbacks.add(callback);
        }
    }

    @Test
    public void succeedsWhenAllThreeAuthenticatedResponsesAreValid() {
        QueuedTransport transport = new QueuedTransport();
        RecordingScheduler scheduler = new RecordingScheduler();
        RecordingListener listener = new RecordingListener();
        RestApiInitCoordinator coordinator = new RestApiInitCoordinator(transport, scheduler, listener, 3, 100L);

        coordinator.start();
        assertEquals(1, transport.versionCallbacks.size());
        assertEquals(1, transport.configCallbacks.size());
        assertEquals(1, transport.statusCallbacks.size());

        transport.versionCallbacks.get(0).onResponse(VALID_VERSION);
        transport.configCallbacks.get(0).onResponse(VALID_CONFIG);
        assertEquals(0, listener.successCount);
        transport.statusCallbacks.get(0).onResponse(VALID_STATUS);

        assertEquals(1, listener.successCount);
        assertEquals(0, listener.failureCount);
        assertEquals("v2.1.7", listener.lastVersion);
        assertNotNull(listener.lastConfig);
        assertNotNull(listener.lastConfig.remoteIgnoredDevices);
        assertEquals("ABCDEFG-HIJKLMN-OPQRSTU-VWXYZ01-2345678-9ABCDEF-GHIJKLM-NOPQRST", listener.lastSystemInfo.myID);
    }

    @Test
    public void retriesHttpErrorWithExponentialBackoffAndRecovers() {
        QueuedTransport transport = new QueuedTransport();
        RecordingScheduler scheduler = new RecordingScheduler();
        RecordingListener listener = new RecordingListener();
        RestApiInitCoordinator coordinator = new RestApiInitCoordinator(transport, scheduler, listener, 3, 100L);

        coordinator.start();
        transport.versionCallbacks.get(0).onResponse(VALID_VERSION);
        transport.statusCallbacks.get(0).onResponse(VALID_STATUS);
        transport.configCallbacks.get(0).onError("HTTP 503");

        assertEquals(0, listener.successCount);
        assertEquals(0, listener.failureCount);
        assertEquals(1, scheduler.delays.size());
        assertEquals(Long.valueOf(100L), scheduler.delays.get(0));

        // Retry fetches only the missing config endpoint.
        scheduler.runNext();
        assertEquals(1, transport.versionCallbacks.size());
        assertEquals(1, transport.statusCallbacks.size());
        assertEquals(2, transport.configCallbacks.size());

        transport.configCallbacks.get(1).onResponse(VALID_CONFIG);
        assertEquals(1, listener.successCount);
        assertEquals(0, listener.failureCount);
    }

    @Test
    public void persistentHttpErrorsExhaustRetriesAndDeliverTerminalFailure() {
        QueuedTransport transport = new QueuedTransport();
        RecordingScheduler scheduler = new RecordingScheduler();
        RecordingListener listener = new RecordingListener();
        RestApiInitCoordinator coordinator = new RestApiInitCoordinator(transport, scheduler, listener, 2, 50L);

        coordinator.start();
        transport.versionCallbacks.get(0).onResponse(VALID_VERSION);
        transport.statusCallbacks.get(0).onResponse(VALID_STATUS);
        transport.configCallbacks.get(0).onError("HTTP 500");

        scheduler.runNext();
        transport.configCallbacks.get(1).onError("HTTP 500");

        scheduler.runNext();
        transport.configCallbacks.get(2).onError("HTTP 500");

        assertEquals(0, listener.successCount);
        assertEquals(1, listener.failureCount);
        assertEquals(2, scheduler.delays.size());
        assertEquals(Long.valueOf(50L), scheduler.delays.get(0));
        assertEquals(Long.valueOf(100L), scheduler.delays.get(1));
        assertNotNull(listener.lastFailureReason);
    }

    @Test
    public void malformedConfigOrLenientJsonNeverCrashesAndFailsCleanly() {
        QueuedTransport transport = new QueuedTransport();
        RecordingScheduler scheduler = new RecordingScheduler();
        RecordingListener listener = new RecordingListener();
        RestApiInitCoordinator coordinator = new RestApiInitCoordinator(transport, scheduler, listener, 1, 50L);

        coordinator.start();
        transport.versionCallbacks.get(0).onResponse(VALID_VERSION);
        transport.statusCallbacks.get(0).onResponse(VALID_STATUS);
        // Malformed / missing required config fields
        transport.configCallbacks.get(0).onResponse("{\"version\":37}");
        assertEquals(0, listener.successCount);
        assertEquals(0, listener.failureCount);

        scheduler.runNext();
        // Plain text or lenient JSON must also be rejected without crashing.
        transport.configCallbacks.get(1).onResponse("Database migration in progress");
        assertEquals(0, listener.successCount);
        assertEquals(1, listener.failureCount);
    }

    @Test
    public void supersededStartupAndCancelIgnoreLateCallbacks() {
        QueuedTransport transport = new QueuedTransport();
        RecordingScheduler scheduler = new RecordingScheduler();
        RecordingListener listener = new RecordingListener();
        RestApiInitCoordinator coordinator = new RestApiInitCoordinator(transport, scheduler, listener, 2, 50L);

        coordinator.start();
        RestApiInitCoordinator.ResponseCallback oldVersion = transport.versionCallbacks.get(0);
        RestApiInitCoordinator.ResponseCallback oldConfig = transport.configCallbacks.get(0);
        RestApiInitCoordinator.ResponseCallback oldStatus = transport.statusCallbacks.get(0);

        // Supersede with a new startup attempt.
        coordinator.start();

        // Late responses or errors from the superseded startup must be ignored.
        oldVersion.onError("stale error");
        oldConfig.onResponse(VALID_CONFIG);
        oldStatus.onResponse(VALID_STATUS);
        assertEquals(0, listener.successCount);
        assertEquals(0, listener.failureCount);
        assertEquals(0, scheduler.delays.size());

        // Cancel stops the newer attempt too.
        coordinator.cancel();
        transport.versionCallbacks.get(1).onResponse(VALID_VERSION);
        transport.configCallbacks.get(1).onResponse(VALID_CONFIG);
        transport.statusCallbacks.get(1).onResponse(VALID_STATUS);
        assertEquals(0, listener.successCount);
        assertEquals(0, listener.failureCount);
    }

    @Test
    public void strictParsersRejectLenientAndIncompleteResponses() {
        assertNull(RestApiInitCoordinator.parseVersion("{version:v2.1.7}"));
        assertNull(RestApiInitCoordinator.parseVersion("{\"version\":\"\"}"));
        assertNull(RestApiInitCoordinator.parseConfig("{folders:[],devices:[],gui:{},options:{}}"));
        assertNull(RestApiInitCoordinator.parseConfig("{\"folders\":[],\"devices\":[]}"));
        assertNull(RestApiInitCoordinator.parseSystemInfo("{\"myID\":\"\"}"));
        assertNull(RestApiInitCoordinator.parseSystemInfo("{myID:ABC}"));
    }
}
