package com.nutomic.syncthingandroid.service;

import com.nutomic.syncthingandroid.model.Config;
import com.nutomic.syncthingandroid.model.Device;
import com.nutomic.syncthingandroid.model.Folder;
import com.nutomic.syncthingandroid.model.IgnoredFolder;
import com.nutomic.syncthingandroid.model.RemoteIgnoredDevice;
import com.nutomic.syncthingandroid.model.SystemInfo;

import org.junit.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class RestApiInitCoordinatorTest {

    private static final String LOCAL_ID = "ABCDEFG-HIJKLMN-OPQRSTU-VWXYZ01-2345678-9ABCDEF-GHIJKLM-NOPQRST";
    private static final String OTHER_ID = "1111111-2222222-3333333-4444444-5555555-6666666-7777777-8888888";

    private static final String VALID_VERSION = "{\"version\":\"v2.1.7\"}";
    private static final String VALID_CONFIG = "{"
            + "\"version\":37,"
            + "\"folders\":[{\"id\":\"default\",\"label\":\"Default\",\"type\":\"sendreceive\","
            + "\"versioning\":{\"type\":\"\",\"params\":{}},"
            + "\"devices\":[{\"deviceID\":\"" + LOCAL_ID + "\"}]}],"
            + "\"devices\":[{\"deviceID\":\"" + LOCAL_ID + "\",\"name\":\"Phone\",\"addresses\":[\"dynamic\"],\"ignoredFolders\":[]}],"
            + "\"gui\":{\"enabled\":true,\"address\":\"127.0.0.1:8384\"},"
            + "\"options\":{\"urAccepted\":-1,\"listenAddresses\":[\"default\"],\"globalAnnounceServers\":[\"default\"]}"
            + "}";
    private static final String CONFIG_MISSING_LOCAL_DEVICE = "{"
            + "\"version\":37,"
            + "\"folders\":[],"
            + "\"devices\":[{\"deviceID\":\"" + OTHER_ID + "\",\"name\":\"Peer\"}],"
            + "\"gui\":{\"enabled\":true,\"address\":\"127.0.0.1:8384\"},"
            + "\"options\":{\"urAccepted\":-1,\"listenAddresses\":[\"default\"],\"globalAnnounceServers\":[\"default\"]}"
            + "}";
    private static final String VALID_STATUS = "{\"myID\":\"" + LOCAL_ID + "\",\"urVersionMax\":3}";

    private static final class RecordingCancellable implements RestApiInitCoordinator.Cancellable {
        int cancelCount;

        @Override
        public void cancel() {
            cancelCount++;
        }
    }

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
        final List<RecordingCancellable> versionHandles = new ArrayList<>();
        final List<RecordingCancellable> configHandles = new ArrayList<>();
        final List<RecordingCancellable> statusHandles = new ArrayList<>();

        @Override
        public RestApiInitCoordinator.Cancellable fetchVersion(RestApiInitCoordinator.ResponseCallback callback) {
            versionCallbacks.add(callback);
            RecordingCancellable handle = new RecordingCancellable();
            versionHandles.add(handle);
            return handle;
        }

        @Override
        public RestApiInitCoordinator.Cancellable fetchConfig(RestApiInitCoordinator.ResponseCallback callback) {
            configCallbacks.add(callback);
            RecordingCancellable handle = new RecordingCancellable();
            configHandles.add(handle);
            return handle;
        }

        @Override
        public RestApiInitCoordinator.Cancellable fetchSystemInfo(RestApiInitCoordinator.ResponseCallback callback) {
            statusCallbacks.add(callback);
            RecordingCancellable handle = new RecordingCancellable();
            statusHandles.add(handle);
            return handle;
        }
    }

    @Test
    public void succeedsWhenAllThreeAuthenticatedResponsesAreValidAndLocalDeviceMatches() {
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
        assertEquals(LOCAL_ID, listener.lastSystemInfo.myID);
    }

    @Test
    public void retriesHttpErrorWithExponentialBackoffWithoutDuplicatingInFlightEndpoints() {
        QueuedTransport transport = new QueuedTransport();
        RecordingScheduler scheduler = new RecordingScheduler();
        RecordingListener listener = new RecordingListener();
        RestApiInitCoordinator coordinator = new RestApiInitCoordinator(transport, scheduler, listener, 3, 100L);

        coordinator.start();
        // version fails quickly while config and status are still in flight.
        transport.versionCallbacks.get(0).onError("HTTP 503");
        assertEquals(1, scheduler.delays.size());
        assertEquals(Long.valueOf(100L), scheduler.delays.get(0));

        // Retry wave must re-fetch ONLY version, NOT duplicate still-in-flight config/status.
        scheduler.runNext();
        assertEquals(2, transport.versionCallbacks.size());
        assertEquals(1, transport.configCallbacks.size());
        assertEquals(1, transport.statusCallbacks.size());

        // Now version & status succeed, then the original in-flight config fails.
        transport.versionCallbacks.get(1).onResponse(VALID_VERSION);
        transport.statusCallbacks.get(0).onResponse(VALID_STATUS);
        transport.configCallbacks.get(0).onError("HTTP 503");

        assertEquals(2, scheduler.delays.size());
        assertEquals(Long.valueOf(200L), scheduler.delays.get(1));

        // Follow-up retry fetches ONLY config.
        scheduler.runNext();
        assertEquals(2, transport.versionCallbacks.size());
        assertEquals(2, transport.configCallbacks.size());
        assertEquals(1, transport.statusCallbacks.size());

        transport.configCallbacks.get(1).onResponse(VALID_CONFIG);
        assertEquals(1, listener.successCount);
        assertEquals(0, listener.failureCount);
    }

    @Test
    public void persistentHttpErrorsExhaustRetriesCancelInFlightAndDeliverTerminalFailure() {
        QueuedTransport transport = new QueuedTransport();
        RecordingScheduler scheduler = new RecordingScheduler();
        RecordingListener listener = new RecordingListener();
        RestApiInitCoordinator coordinator = new RestApiInitCoordinator(transport, scheduler, listener, 2, 50L);

        coordinator.start();
        transport.versionCallbacks.get(0).onResponse(VALID_VERSION);
        // Leave status in flight while config exhausts retries.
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
        assertEquals(1, transport.statusHandles.get(0).cancelCount);
    }

    @Test
    public void configMissingLocalDeviceRoutesThroughRetryAndFailsOrRecoversCleanly() {
        QueuedTransport transport = new QueuedTransport();
        RecordingScheduler scheduler = new RecordingScheduler();
        RecordingListener listener = new RecordingListener();
        RestApiInitCoordinator coordinator = new RestApiInitCoordinator(transport, scheduler, listener, 1, 50L);

        coordinator.start();
        transport.versionCallbacks.get(0).onResponse(VALID_VERSION);
        transport.configCallbacks.get(0).onResponse(CONFIG_MISSING_LOCAL_DEVICE);
        transport.statusCallbacks.get(0).onResponse(VALID_STATUS);

        // Must NOT publish ACTIVE when local device is absent from config.devices.
        assertEquals(0, listener.successCount);
        assertEquals(0, listener.failureCount);
        assertEquals(1, scheduler.delays.size());

        // Retry re-fetches both config and status (not version, which already succeeded).
        scheduler.runNext();
        assertEquals(1, transport.versionCallbacks.size());
        assertEquals(2, transport.configCallbacks.size());
        assertEquals(2, transport.statusCallbacks.size());

        // Second mismatch exhausts retries and delivers terminal failure.
        transport.configCallbacks.get(1).onResponse(CONFIG_MISSING_LOCAL_DEVICE);
        transport.statusCallbacks.get(1).onResponse(VALID_STATUS);
        assertEquals(0, listener.successCount);
        assertEquals(1, listener.failureCount);
        assertTrue(listener.lastFailureReason.contains(LOCAL_ID));
    }

    @Test
    public void malformedConfigOrNullEntriesNeverCrashAndFailCleanly() {
        QueuedTransport transport = new QueuedTransport();
        RecordingScheduler scheduler = new RecordingScheduler();
        RecordingListener listener = new RecordingListener();
        RestApiInitCoordinator coordinator = new RestApiInitCoordinator(transport, scheduler, listener, 1, 50L);

        coordinator.start();
        transport.versionCallbacks.get(0).onResponse(VALID_VERSION);
        transport.statusCallbacks.get(0).onResponse(VALID_STATUS);
        // Empty devices array would crash SettingsActivity.getLocalDevice().
        transport.configCallbacks.get(0).onResponse(
                "{\"version\":37,\"folders\":[],\"devices\":[],\"gui\":{\"address\":\"127.0.0.1:8384\"},"
                        + "\"options\":{\"listenAddresses\":[\"default\"],\"globalAnnounceServers\":[\"default\"]}}");
        assertEquals(0, listener.successCount);
        assertEquals(0, listener.failureCount);

        scheduler.runNext();
        // Null element in devices array would crash getDevices(true).
        transport.configCallbacks.get(1).onResponse(
                "{\"version\":37,\"folders\":[],\"devices\":[null],\"gui\":{\"address\":\"127.0.0.1:8384\"},"
                        + "\"options\":{\"listenAddresses\":[\"default\"],\"globalAnnounceServers\":[\"default\"]}}");
        assertEquals(0, listener.successCount);
        assertEquals(1, listener.failureCount);
    }

    @Test
    public void supersededStartupAndCancelCancelInFlightHandlesAndIgnoreLateCallbacks() {
        QueuedTransport transport = new QueuedTransport();
        RecordingScheduler scheduler = new RecordingScheduler();
        RecordingListener listener = new RecordingListener();
        RestApiInitCoordinator coordinator = new RestApiInitCoordinator(transport, scheduler, listener, 2, 50L);

        coordinator.start();
        RestApiInitCoordinator.ResponseCallback oldVersion = transport.versionCallbacks.get(0);
        RestApiInitCoordinator.ResponseCallback oldConfig = transport.configCallbacks.get(0);
        RestApiInitCoordinator.ResponseCallback oldStatus = transport.statusCallbacks.get(0);

        // Supersede with a new startup attempt; old in-flight handles must be cancelled.
        coordinator.start();
        assertEquals(1, transport.versionHandles.get(0).cancelCount);
        assertEquals(1, transport.configHandles.get(0).cancelCount);
        assertEquals(1, transport.statusHandles.get(0).cancelCount);

        // Late responses or errors from the superseded startup must be ignored.
        oldVersion.onError("stale error");
        oldConfig.onResponse(VALID_CONFIG);
        oldStatus.onResponse(VALID_STATUS);
        assertEquals(0, listener.successCount);
        assertEquals(0, listener.failureCount);
        assertEquals(0, scheduler.delays.size());

        // Cancel stops the newer attempt and cancels all of its in-flight handles too.
        coordinator.cancel();
        assertEquals(1, transport.versionHandles.get(1).cancelCount);
        assertEquals(1, transport.configHandles.get(1).cancelCount);
        assertEquals(1, transport.statusHandles.get(1).cancelCount);

        transport.versionCallbacks.get(1).onResponse(VALID_VERSION);
        transport.configCallbacks.get(1).onResponse(VALID_CONFIG);
        transport.statusCallbacks.get(1).onResponse(VALID_STATUS);
        assertEquals(0, listener.successCount);
        assertEquals(0, listener.failureCount);
    }

    @Test
    public void strictParsersRejectLenientInvalidAndIncompleteResponses() {
        assertNull(RestApiInitCoordinator.parseVersion("{version:v2.1.7}"));
        assertNull(RestApiInitCoordinator.parseVersion("{\"version\":\"v2.1.7\",\"ok\":TRUE}"));
        assertNull(RestApiInitCoordinator.parseVersion("{\"version\":\"\"}"));
        assertNull(RestApiInitCoordinator.parseConfig("{folders:[],devices:[],gui:{},options:{}}"));
        assertNull(RestApiInitCoordinator.parseConfig("{\"folders\":[],\"devices\":[]}"));
        // Empty devices rejected
        assertNull(RestApiInitCoordinator.parseConfig(
                "{\"folders\":[],\"devices\":[],\"gui\":{\"address\":\"127.0.0.1:8384\"},"
                        + "\"options\":{\"listenAddresses\":[\"default\"],\"globalAnnounceServers\":[\"default\"]}}"));
        // Null device entry rejected
        assertNull(RestApiInitCoordinator.parseConfig(
                "{\"folders\":[],\"devices\":[null],\"gui\":{\"address\":\"127.0.0.1:8384\"},"
                        + "\"options\":{\"listenAddresses\":[\"default\"],\"globalAnnounceServers\":[\"default\"]}}"));
        // Null folder entry rejected
        assertNull(RestApiInitCoordinator.parseConfig(
                "{\"folders\":[null],\"devices\":[{\"deviceID\":\"" + LOCAL_ID + "\"}],"
                        + "\"gui\":{\"address\":\"127.0.0.1:8384\"},"
                        + "\"options\":{\"listenAddresses\":[\"default\"],\"globalAnnounceServers\":[\"default\"]}}"));
        // Folder with null devices array rejected
        assertNull(RestApiInitCoordinator.parseConfig(
                "{\"folders\":[{\"id\":\"f1\",\"devices\":null}],\"devices\":[{\"deviceID\":\"" + LOCAL_ID + "\"}],"
                        + "\"gui\":{\"address\":\"127.0.0.1:8384\"},"
                        + "\"options\":{\"listenAddresses\":[\"default\"],\"globalAnnounceServers\":[\"default\"]}}"));
        // Missing listenAddresses / globalAnnounceServers rejected
        assertNull(RestApiInitCoordinator.parseConfig(
                "{\"folders\":[],\"devices\":[{\"deviceID\":\"" + LOCAL_ID + "\"}],"
                        + "\"gui\":{\"address\":\"127.0.0.1:8384\"},"
                        + "\"options\":{\"urAccepted\":-1}}"));
        // Reload check enforces matching local device ID
        assertNull(RestApiInitCoordinator.parseConfig(CONFIG_MISSING_LOCAL_DEVICE, LOCAL_ID));
        assertNotNull(RestApiInitCoordinator.parseConfig(VALID_CONFIG, LOCAL_ID));

        // Folder missing versioning or with null versioning / invalid staggered maxAge rejected on startup and reload
        String folderMissingVersioning = "{"
                + "\"version\":37,"
                + "\"folders\":[{\"id\":\"default\",\"type\":\"sendreceive\",\"devices\":[{\"deviceID\":\"" + LOCAL_ID + "\"}]}],"
                + "\"devices\":[{\"deviceID\":\"" + LOCAL_ID + "\",\"name\":\"Phone\"}],"
                + "\"gui\":{\"address\":\"127.0.0.1:8384\"},"
                + "\"options\":{\"listenAddresses\":[\"default\"],\"globalAnnounceServers\":[\"default\"]}"
                + "}";
        assertNull(RestApiInitCoordinator.parseConfig(folderMissingVersioning));
        assertNull(RestApiInitCoordinator.parseConfig(folderMissingVersioning, LOCAL_ID));

        String folderNullVersioning = "{"
                + "\"version\":37,"
                + "\"folders\":[{\"id\":\"default\",\"type\":\"sendreceive\",\"versioning\":null,\"devices\":[]}],"
                + "\"devices\":[{\"deviceID\":\"" + LOCAL_ID + "\",\"name\":\"Phone\"}],"
                + "\"gui\":{\"address\":\"127.0.0.1:8384\"},"
                + "\"options\":{\"listenAddresses\":[\"default\"],\"globalAnnounceServers\":[\"default\"]}"
                + "}";
        assertNull(RestApiInitCoordinator.parseConfig(folderNullVersioning));
        assertNull(RestApiInitCoordinator.parseConfig(folderNullVersioning, LOCAL_ID));

        String folderStaggeredEmptyParams = "{"
                + "\"version\":37,"
                + "\"folders\":[{\"id\":\"default\",\"type\":\"sendreceive\","
                + "\"versioning\":{\"type\":\"staggered\",\"params\":{}},\"devices\":[]}],"
                + "\"devices\":[{\"deviceID\":\"" + LOCAL_ID + "\",\"name\":\"Phone\"}],"
                + "\"gui\":{\"address\":\"127.0.0.1:8384\"},"
                + "\"options\":{\"listenAddresses\":[\"default\"],\"globalAnnounceServers\":[\"default\"]}"
                + "}";
        Config staggeredParsed = RestApiInitCoordinator.parseConfig(folderStaggeredEmptyParams);
        assertNotNull(staggeredParsed);
        assertNotNull(RestApiInitCoordinator.parseConfig(folderStaggeredEmptyParams, LOCAL_ID));
        assertEquals(31536000L, Folder.Versioning.parseStaggeredMaxAgeSeconds(
                staggeredParsed.folders.get(0).versioning.params.get("maxAge")));

        String folderSimpleNonNumericKeep = "{"
                + "\"version\":37,"
                + "\"folders\":[{\"id\":\"default\",\"type\":\"sendreceive\","
                + "\"versioning\":{\"type\":\"simple\",\"params\":{\"keep\":\"abc\"}},\"devices\":[]}],"
                + "\"devices\":[{\"deviceID\":\"" + LOCAL_ID + "\",\"name\":\"Phone\"}],"
                + "\"gui\":{\"address\":\"127.0.0.1:8384\"},"
                + "\"options\":{\"listenAddresses\":[\"default\"],\"globalAnnounceServers\":[\"default\"]}"
                + "}";
        Config simpleParsed = RestApiInitCoordinator.parseConfig(folderSimpleNonNumericKeep);
        assertNotNull(simpleParsed);
        assertNotNull(RestApiInitCoordinator.parseConfig(folderSimpleNonNumericKeep, LOCAL_ID));
        assertEquals(5, Folder.Versioning.parseSimpleKeep(
                simpleParsed.folders.get(0).versioning.params.get("keep")));

        // Non-string param value inside versioning.params is still structurally invalid.
        String folderNonStringParam = "{"
                + "\"version\":37,"
                + "\"folders\":[{\"id\":\"default\",\"type\":\"sendreceive\","
                + "\"versioning\":{\"type\":\"simple\",\"params\":{\"keep\":5}},\"devices\":[]}],"
                + "\"devices\":[{\"deviceID\":\"" + LOCAL_ID + "\",\"name\":\"Phone\"}],"
                + "\"gui\":{\"address\":\"127.0.0.1:8384\"},"
                + "\"options\":{\"listenAddresses\":[\"default\"],\"globalAnnounceServers\":[\"default\"]}"
                + "}";
        assertNull(RestApiInitCoordinator.parseConfig(folderNonStringParam));
        assertNull(RestApiInitCoordinator.parseConfig(folderNonStringParam, LOCAL_ID));

        // Unnamed peer with 1-character deviceID alongside valid local device rejected on startup and reload
        String shortPeerDeviceId = "{"
                + "\"version\":37,"
                + "\"folders\":[],"
                + "\"devices\":["
                + "{\"deviceID\":\"" + LOCAL_ID + "\",\"name\":\"Phone\"},"
                + "{\"deviceID\":\"X\",\"name\":\"\"}"
                + "],"
                + "\"gui\":{\"address\":\"127.0.0.1:8384\"},"
                + "\"options\":{\"listenAddresses\":[\"default\"],\"globalAnnounceServers\":[\"default\"]}"
                + "}";
        assertNull(RestApiInitCoordinator.parseConfig(shortPeerDeviceId));
        assertNull(RestApiInitCoordinator.parseConfig(shortPeerDeviceId, LOCAL_ID));

        assertNull(RestApiInitCoordinator.parseSystemInfo("{\"myID\":\"\"}"));
        assertNull(RestApiInitCoordinator.parseSystemInfo("{\"myID\":\"SHORT\"}"));
        assertNull(RestApiInitCoordinator.parseSystemInfo("{myID:ABC}"));
        assertNull(RestApiInitCoordinator.parseSystemInfo("{\"myID\":\"" + LOCAL_ID + "\",\"flag\":TRUE}"));
    }

    @Test
    public void startupRejectsFolderWithoutVersioningAndShortPeerDeviceId() {
        QueuedTransport transport = new QueuedTransport();
        RecordingScheduler scheduler = new RecordingScheduler();
        RecordingListener listener = new RecordingListener();
        RestApiInitCoordinator coordinator = new RestApiInitCoordinator(transport, scheduler, listener, 1, 50L);

        String missingVersioning = "{"
                + "\"version\":37,"
                + "\"folders\":[{\"id\":\"default\",\"type\":\"sendreceive\",\"devices\":[]}],"
                + "\"devices\":[{\"deviceID\":\"" + LOCAL_ID + "\",\"name\":\"Phone\"}],"
                + "\"gui\":{\"address\":\"127.0.0.1:8384\"},"
                + "\"options\":{\"listenAddresses\":[\"default\"],\"globalAnnounceServers\":[\"default\"]}"
                + "}";
        String shortPeer = "{"
                + "\"version\":37,"
                + "\"folders\":[],"
                + "\"devices\":[{\"deviceID\":\"" + LOCAL_ID + "\"},{\"deviceID\":\"A\",\"name\":\"\"}],"
                + "\"gui\":{\"address\":\"127.0.0.1:8384\"},"
                + "\"options\":{\"listenAddresses\":[\"default\"],\"globalAnnounceServers\":[\"default\"]}"
                + "}";

        coordinator.start();
        transport.versionCallbacks.get(0).onResponse(VALID_VERSION);
        transport.statusCallbacks.get(0).onResponse(VALID_STATUS);
        transport.configCallbacks.get(0).onResponse(missingVersioning);
        assertEquals(0, listener.successCount);
        assertEquals(0, listener.failureCount);

        scheduler.runNext();
        transport.configCallbacks.get(1).onResponse(shortPeer);
        assertEquals(0, listener.successCount);
        assertEquals(1, listener.failureCount);
    }

    @Test
    public void startupAcceptsCoreSupportedVersioningDefaultsAndDisplayParsersUseCoreDefaults() {
        String configWithBoth = "{"
                + "\"version\":37,"
                + "\"folders\":["
                + "{\"id\":\"stag\",\"type\":\"sendreceive\",\"versioning\":{\"type\":\"staggered\",\"params\":{}},\"devices\":[]},"
                + "{\"id\":\"simp\",\"type\":\"sendreceive\",\"versioning\":{\"type\":\"simple\",\"params\":{\"keep\":\"abc\"}},\"devices\":[]},"
                + "{\"id\":\"trash\",\"type\":\"sendreceive\",\"versioning\":{\"type\":\"trashcan\",\"params\":{\"cleanoutDays\":\"bad\"}},\"devices\":[]}"
                + "],"
                + "\"devices\":[{\"deviceID\":\"" + LOCAL_ID + "\",\"name\":\"Phone\"}],"
                + "\"gui\":{\"address\":\"127.0.0.1:8384\"},"
                + "\"options\":{\"listenAddresses\":[\"default\"],\"globalAnnounceServers\":[\"default\"]}"
                + "}";

        QueuedTransport transport = new QueuedTransport();
        RecordingScheduler scheduler = new RecordingScheduler();
        RecordingListener listener = new RecordingListener();
        RestApiInitCoordinator coordinator = new RestApiInitCoordinator(transport, scheduler, listener, 1, 50L);

        coordinator.start();
        transport.versionCallbacks.get(0).onResponse(VALID_VERSION);
        transport.configCallbacks.get(0).onResponse(configWithBoth);
        transport.statusCallbacks.get(0).onResponse(VALID_STATUS);

        assertEquals(1, listener.successCount);
        assertEquals(0, listener.failureCount);
        assertEquals(3, listener.lastConfig.folders.size());

        // Reload path also accepts the exact same core-supported payload.
        assertNotNull(RestApiInitCoordinator.parseConfig(configWithBoth, LOCAL_ID));

        // Display/editor parsers fall back to Syncthing v2.1.7 core defaults without throwing.
        assertEquals(31536000L, Folder.Versioning.parseStaggeredMaxAgeSeconds(
                listener.lastConfig.folders.get(0).versioning.params.get("maxAge")));
        assertEquals(5, Folder.Versioning.parseSimpleKeep(
                listener.lastConfig.folders.get(1).versioning.params.get("keep")));
        assertEquals(0, Folder.Versioning.parseTrashcanCleanoutDays(
                listener.lastConfig.folders.get(2).versioning.params.get("cleanoutDays")));
        assertEquals(42, Folder.Versioning.parseSimpleKeep("42"));
        assertEquals(86400L, Folder.Versioning.parseStaggeredMaxAgeSeconds("86400"));
        assertEquals(0L, Folder.Versioning.parseStaggeredMaxAgeSeconds("0"));
        assertEquals(14, Folder.Versioning.parseTrashcanCleanoutDays("14"));

        // Match Go strconv signed ASCII decimal rules: padded whitespace and non-ASCII digits
        // are rejected by core and must fall back to core defaults.
        assertEquals(31536000L, Folder.Versioning.parseStaggeredMaxAgeSeconds(" 0 "));
        assertEquals(5, Folder.Versioning.parseSimpleKeep(" 10 "));
        assertEquals(0, Folder.Versioning.parseTrashcanCleanoutDays(" 7 "));
        assertEquals(31536000L, Folder.Versioning.parseStaggeredMaxAgeSeconds("\u0660"));
        assertEquals(5, Folder.Versioning.parseSimpleKeep("\u0665"));
        assertEquals(0, Folder.Versioning.parseTrashcanCleanoutDays("\u0667"));
    }

    @Test
    public void modelDisplayHelpersDoNotThrowOnShortIds() {
        Device d = new Device();
        d.deviceID = "A";
        d.name = "";
        assertEquals("A", d.getDisplayName());

        RemoteIgnoredDevice rid = new RemoteIgnoredDevice();
        rid.deviceID = "B";
        rid.name = "";
        assertEquals("B", rid.getDisplayName());

        IgnoredFolder ig = new IgnoredFolder();
        ig.id = "docs";
        ig.label = "";
        assertEquals("docs", ig.getDisplayLabel());
    }
}
