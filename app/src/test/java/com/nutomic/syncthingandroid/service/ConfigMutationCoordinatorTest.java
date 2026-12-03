package com.nutomic.syncthingandroid.service;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.nutomic.syncthingandroid.activities.FolderActivity;
import com.nutomic.syncthingandroid.activities.SettingsActivity;
import com.nutomic.syncthingandroid.http.ConfigRequest;
import com.nutomic.syncthingandroid.http.StrictJson;
import com.nutomic.syncthingandroid.model.Config;
import com.nutomic.syncthingandroid.model.Device;
import com.nutomic.syncthingandroid.model.Folder;
import com.nutomic.syncthingandroid.model.Options;

import org.junit.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Pure-JVM regression tests covering lossless v2 config writes, conflict detection, compound
 * atomicity, FIFO serialization, and shutdown cancellation for {@link ConfigMutationCoordinator}
 * and {@link ConfigJsonPatcher}.
 */
public class ConfigMutationCoordinatorTest {

    private static final String LOCAL_ID = "AAAAAAA-AAAAAAA-AAAAAAA-AAAAAAA-AAAAAAA-AAAAAAA-AAAAAAA-AAAAAAA";
    private static final String PEER_1 = "BBBBBBB-BBBBBBB-BBBBBBB-BBBBBBB-BBBBBBB-BBBBBBB-BBBBBBB-BBBBBBB";
    private static final String PEER_2 = "CCCCCCC-CCCCCCC-CCCCCCC-CCCCCCC-CCCCCCC-CCCCCCC-CCCCCCC-CCCCCCC";
    private static final String PEER_3 = "DDDDDDD-DDDDDDD-DDDDDDD-DDDDDDD-DDDDDDD-DDDDDDD-DDDDDDD-DDDDDDD";
    private static final String INTRODUCER_ID = "EEEEEEE-EEEEEEE-EEEEEEE-EEEEEEE-EEEEEEE-EEEEEEE-EEEEEEE-EEEEEEE";
    private static final String IGNORED_DEV_1 = "FFFFFFF-FFFFFFF-FFFFFFF-FFFFFFF-FFFFFFF-FFFFFFF-FFFFFFF-FFFFFFF";
    private static final String IGNORED_DEV_2 = "GGGGGGG-GGGGGGG-GGGGGGG-GGGGGGG-GGGGGGG-GGGGGGG-GGGGGGG-GGGGGGG";

    private static final Gson GSON = new Gson();

    private static final class RecordedRequest {
        final String method;
        final String basePath;
        final List<String> segments;
        final String body;

        RecordedRequest(String method, String basePath, List<String> segments, String body) {
            this.method = method;
            this.basePath = basePath;
            this.segments = segments != null ? new ArrayList<>(segments) : Collections.emptyList();
            this.body = body;
        }
    }

    private static final class RecordingHooks implements ConfigMutationCoordinator.Hooks {
        int successCount;
        int restartCount;
        int reloadCount;
        final List<ConfigMutationCoordinator.ErrorType> errors = new ArrayList<>();

        @Override
        public void onMutationSucceeded(boolean restartRequired) {
            successCount++;
            if (restartRequired) {
                restartCount++;
            }
        }

        @Override
        public void onReloadRequested() {
            reloadCount++;
        }

        @Override
        public void onMutationFailed(ConfigMutationCoordinator.ErrorType errorType, String message) {
            errors.add(errorType);
        }
    }

    private static final class RecordingCallback implements ConfigMutationCoordinator.MutationCallback {
        int successCount;
        int errorCount;
        ConfigMutationCoordinator.ErrorType lastErrorType;
        String lastErrorMessage;

        @Override
        public void onSuccess() {
            successCount++;
        }

        @Override
        public void onError(ConfigMutationCoordinator.ErrorType errorType, String message) {
            errorCount++;
            lastErrorType = errorType;
            lastErrorMessage = message;
        }
    }

    /**
     * In-memory Syncthing v2.1.7 REST config server implementing {@code /rest/config/*}, including
     * Syncthing's {@code VersioningConfiguration.UnmarshalJSON} default-reset behavior when fields
     * like {@code cleanupIntervalS} are omitted from a versioning patch.
     */
    private static final class FakeSyncthingConfigServer implements ConfigMutationCoordinator.ConfigTransport {
        JsonObject config;
        final List<RecordedRequest> history = new ArrayList<>();
        String failNextWriteError;
        boolean deferResponses;
        final Deque<Runnable> pendingResponses = new ArrayDeque<>();
        int cancelCount;

        FakeSyncthingConfigServer(JsonObject initialConfig) {
            this.config = initialConfig.deepCopy();
        }

        private ConfigMutationCoordinator.Cancellable dispatch(Runnable action) {
            final boolean[] cancelled = new boolean[]{false};
            Runnable guarded = () -> {
                if (!cancelled[0]) {
                    action.run();
                }
            };
            if (deferResponses) {
                pendingResponses.addLast(guarded);
            } else {
                guarded.run();
            }
            return () -> {
                cancelled[0] = true;
                cancelCount++;
            };
        }

        boolean runNextDeferred() {
            Runnable r = pendingResponses.pollFirst();
            if (r == null) {
                return false;
            }
            r.run();
            return true;
        }

        @Override
        public ConfigMutationCoordinator.Cancellable get(
                String basePath, List<String> pathSegments,
                ConfigMutationCoordinator.ResponseCallback callback) {
            history.add(new RecordedRequest("GET", basePath, pathSegments, null));
            return dispatch(() -> {
                if (ConfigRequest.URI_CONFIG.equals(basePath)) {
                    callback.onSuccess(config.deepCopy().toString());
                } else if (ConfigRequest.URI_DEFAULT_FOLDER.equals(basePath)) {
                    callback.onSuccess(config.getAsJsonObject("defaults").getAsJsonObject("folder").deepCopy().toString());
                } else if (ConfigRequest.URI_FOLDERS.equals(basePath) && pathSegments.isEmpty()) {
                    callback.onSuccess(config.getAsJsonArray("folders").deepCopy().toString());
                } else if (ConfigRequest.URI_FOLDERS.equals(basePath) && pathSegments.size() == 1) {
                    JsonObject f = findById(config.getAsJsonArray("folders"), "id", pathSegments.get(0));
                    if (f == null) {
                        callback.onError("HTTP 404: No folder with given ID");
                    } else {
                        callback.onSuccess(f.deepCopy().toString());
                    }
                } else if (ConfigRequest.URI_DEVICES.equals(basePath) && pathSegments.isEmpty()) {
                    callback.onSuccess(config.getAsJsonArray("devices").deepCopy().toString());
                } else if (ConfigRequest.URI_DEVICES.equals(basePath) && pathSegments.size() == 1) {
                    JsonObject d = findById(config.getAsJsonArray("devices"), "deviceID", pathSegments.get(0));
                    if (d == null) {
                        callback.onError("HTTP 404: No device with given ID");
                    } else {
                        callback.onSuccess(d.deepCopy().toString());
                    }
                } else if (ConfigRequest.URI_OPTIONS.equals(basePath)) {
                    callback.onSuccess(config.getAsJsonObject("options").deepCopy().toString());
                } else if (ConfigRequest.URI_GUI.equals(basePath)) {
                    callback.onSuccess(config.getAsJsonObject("gui").deepCopy().toString());
                } else {
                    callback.onError("HTTP 404: Unknown GET path " + basePath);
                }
            });
        }

        @Override
        public ConfigMutationCoordinator.Cancellable post(
                String basePath, List<String> pathSegments, String jsonBody,
                ConfigMutationCoordinator.ResponseCallback callback) {
            history.add(new RecordedRequest("POST", basePath, pathSegments, jsonBody));
            return dispatch(() -> {
                if (failNextWriteError != null) {
                    String err = failNextWriteError;
                    failNextWriteError = null;
                    callback.onError(err);
                    return;
                }
                JsonObject parsed = StrictJson.parseObject(jsonBody);
                if (parsed == null) {
                    callback.onError("HTTP 400: Invalid JSON");
                    return;
                }
                if (ConfigRequest.URI_FOLDERS.equals(basePath)) {
                    JsonObject base = config.getAsJsonObject("defaults").getAsJsonObject("folder").deepCopy();
                    mergeJsonObject(base, parsed, true);
                    String id = base.get("id").getAsString();
                    removeById(config.getAsJsonArray("folders"), "id", id);
                    config.getAsJsonArray("folders").add(base);
                    callback.onSuccess("");
                } else if (ConfigRequest.URI_DEVICES.equals(basePath)) {
                    JsonObject base = config.getAsJsonObject("defaults").getAsJsonObject("device").deepCopy();
                    mergeJsonObject(base, parsed, false);
                    String id = base.get("deviceID").getAsString();
                    removeById(config.getAsJsonArray("devices"), "deviceID", id);
                    config.getAsJsonArray("devices").add(base);
                    callback.onSuccess("");
                } else {
                    callback.onError("HTTP 404: Unknown POST path " + basePath);
                }
            });
        }

        @Override
        public ConfigMutationCoordinator.Cancellable put(
                String basePath, List<String> pathSegments, String jsonBody,
                ConfigMutationCoordinator.ResponseCallback callback) {
            history.add(new RecordedRequest("PUT", basePath, pathSegments, jsonBody));
            return dispatch(() -> {
                if (failNextWriteError != null) {
                    String err = failNextWriteError;
                    failNextWriteError = null;
                    callback.onError(err);
                    return;
                }
                JsonObject parsed = StrictJson.parseObject(jsonBody);
                if (parsed == null) {
                    callback.onError("HTTP 400: Invalid JSON");
                    return;
                }
                if (ConfigRequest.URI_CONFIG.equals(basePath)) {
                    config = parsed.deepCopy();
                    callback.onSuccess("");
                } else {
                    callback.onError("HTTP 404: Unknown PUT path " + basePath);
                }
            });
        }

        @Override
        public ConfigMutationCoordinator.Cancellable patch(
                String basePath, List<String> pathSegments, String jsonBody,
                ConfigMutationCoordinator.ResponseCallback callback) {
            history.add(new RecordedRequest("PATCH", basePath, pathSegments, jsonBody));
            return dispatch(() -> {
                if (failNextWriteError != null) {
                    String err = failNextWriteError;
                    failNextWriteError = null;
                    callback.onError(err);
                    return;
                }
                JsonObject parsed = StrictJson.parseObject(jsonBody);
                if (parsed == null) {
                    callback.onError("HTTP 400: Invalid JSON");
                    return;
                }
                if (ConfigRequest.URI_FOLDERS.equals(basePath) && pathSegments.size() == 1) {
                    JsonObject f = findById(config.getAsJsonArray("folders"), "id", pathSegments.get(0));
                    if (f == null) {
                        callback.onError("HTTP 404: No folder");
                        return;
                    }
                    mergeJsonObject(f, parsed, true);
                    callback.onSuccess("");
                } else if (ConfigRequest.URI_DEVICES.equals(basePath) && pathSegments.size() == 1) {
                    JsonObject d = findById(config.getAsJsonArray("devices"), "deviceID", pathSegments.get(0));
                    if (d == null) {
                        callback.onError("HTTP 404: No device");
                        return;
                    }
                    mergeJsonObject(d, parsed, false);
                    callback.onSuccess("");
                } else if (ConfigRequest.URI_OPTIONS.equals(basePath)) {
                    mergeJsonObject(config.getAsJsonObject("options"), parsed, false);
                    callback.onSuccess("");
                } else if (ConfigRequest.URI_GUI.equals(basePath)) {
                    mergeJsonObject(config.getAsJsonObject("gui"), parsed, false);
                    callback.onSuccess("");
                } else {
                    callback.onError("HTTP 404: Unknown PATCH path " + basePath);
                }
            });
        }

        @Override
        public ConfigMutationCoordinator.Cancellable delete(
                String basePath, List<String> pathSegments,
                ConfigMutationCoordinator.ResponseCallback callback) {
            history.add(new RecordedRequest("DELETE", basePath, pathSegments, null));
            return dispatch(() -> {
                if (failNextWriteError != null) {
                    String err = failNextWriteError;
                    failNextWriteError = null;
                    callback.onError(err);
                    return;
                }
                if (ConfigRequest.URI_FOLDERS.equals(basePath) && pathSegments.size() == 1) {
                    removeById(config.getAsJsonArray("folders"), "id", pathSegments.get(0));
                    callback.onSuccess("");
                } else if (ConfigRequest.URI_DEVICES.equals(basePath) && pathSegments.size() == 1) {
                    removeById(config.getAsJsonArray("devices"), "deviceID", pathSegments.get(0));
                    callback.onSuccess("");
                } else {
                    callback.onError("HTTP 404: Unknown DELETE path " + basePath);
                }
            });
        }

        @Override
        public ConfigMutationCoordinator.Cancellable normalizeDeviceId(
                String rawDeviceId,
                ConfigMutationCoordinator.ResponseCallback callback) {
            history.add(new RecordedRequest("GET", "/rest/svc/deviceid",
                    Collections.singletonList(rawDeviceId != null ? rawDeviceId : ""), null));
            return dispatch(() -> {
                String trimmed = rawDeviceId != null ? rawDeviceId.trim().toUpperCase(java.util.Locale.US) : "";
                if (trimmed.isEmpty() || "INVALID".equals(trimmed)) {
                    callback.onSuccess("{\"error\":\"Invalid device ID\"}");
                } else {
                    JsonObject resp = new JsonObject();
                    resp.addProperty("id", trimmed);
                    callback.onSuccess(resp.toString());
                }
            });
        }

        private static void mergeJsonObject(JsonObject target, JsonObject patch, boolean simulateFolderUnmarshal) {
            for (Map.Entry<String, JsonElement> entry : patch.entrySet()) {
                if (simulateFolderUnmarshal && "versioning".equals(entry.getKey()) && entry.getValue().isJsonObject()) {
                    // Simulate Syncthing's VersioningConfiguration.UnmarshalJSON calling SetDefaults:
                    // cleanupIntervalS resets to 3600 unless explicitly carried in the patch object!
                    JsonObject incomingV = entry.getValue().getAsJsonObject().deepCopy();
                    if (!incomingV.has("cleanupIntervalS")) {
                        incomingV.addProperty("cleanupIntervalS", 3600);
                    }
                    if (!incomingV.has("fsType")) {
                        incomingV.addProperty("fsType", "basic");
                    }
                    target.add("versioning", incomingV);
                } else if (simulateFolderUnmarshal && "devices".equals(entry.getKey()) && entry.getValue().isJsonArray()) {
                    // Simulate Go's encoding/json reusing existing slice elements when decoding
                    // PATCHed FolderConfiguration.Devices: omitted fields inherit the prior slot!
                    JsonArray existing = target.has("devices") && target.get("devices").isJsonArray()
                            ? target.getAsJsonArray("devices")
                            : new JsonArray();
                    JsonArray incoming = entry.getValue().getAsJsonArray();
                    JsonArray decoded = new JsonArray();
                    for (int i = 0; i < incoming.size(); i++) {
                        JsonObject slot = (i < existing.size() && existing.get(i).isJsonObject())
                                ? existing.get(i).getAsJsonObject().deepCopy()
                                : new JsonObject();
                        JsonObject inObj = incoming.get(i).getAsJsonObject();
                        for (Map.Entry<String, JsonElement> fe : inObj.entrySet()) {
                            slot.add(fe.getKey(), fe.getValue().deepCopy());
                        }
                        decoded.add(slot);
                    }
                    target.add("devices", decoded);
                } else {
                    target.add(entry.getKey(), entry.getValue().deepCopy());
                }
            }
        }

        private static JsonObject findById(JsonArray arr, String key, String id) {
            for (JsonElement el : arr) {
                if (el.isJsonObject() && id.equals(el.getAsJsonObject().get(key).getAsString())) {
                    return el.getAsJsonObject();
                }
            }
            return null;
        }

        private static void removeById(JsonArray arr, String key, String id) {
            for (int i = 0; i < arr.size(); i++) {
                JsonElement el = arr.get(i);
                if (el.isJsonObject() && id.equals(el.getAsJsonObject().get(key).getAsString())) {
                    arr.remove(i);
                    return;
                }
            }
        }
    }

    private static JsonObject buildSeededV2Config() {
        String json = "{"
                + "\"version\":37,"
                + "\"defaults\":{"
                + "  \"folder\":{"
                + "    \"path\":\"/srv/custom-default-path\","
                + "    \"group\":\"default-grp\","
                + "    \"blockIndexing\":false,"
                + "    \"rescanIntervalS\":3600,"
                + "    \"fsWatcherEnabled\":true,"
                + "    \"fsWatcherDelayS\":10,"
                + "    \"versioning\":{\"type\":\"\",\"params\":{},\"cleanupIntervalS\":3600,\"fsPath\":\"\",\"fsType\":\"basic\"},"
                + "    \"devices\":[]"
                + "  },"
                + "  \"device\":{"
                + "    \"addresses\":[\"dynamic\"],"
                + "    \"compression\":\"metadata\","
                + "    \"autoAcceptFolders\":true,"
                + "    \"maxRecvKbps\":1234,"
                + "    \"ignoredFolders\":[]"
                + "  }"
                + "},"
                + "\"folders\":[{"
                + "  \"id\":\"docs\","
                + "  \"label\":\"Docs\","
                + "  \"path\":\"/data/docs\","
                + "  \"type\":\"sendreceive\","
                + "  \"group\":\"work\","
                + "  \"blockIndexing\":false,"
                + "  \"fsWatcherEnabled\":true,"
                + "  \"fsWatcherDelayS\":10,"
                + "  \"rescanIntervalS\":3600,"
                + "  \"ignorePerms\":true,"
                + "  \"autoNormalize\":true,"
                + "  \"paused\":false,"
                + "  \"order\":\"random\","
                + "  \"maxConflicts\":10,"
                + "  \"weakHashThresholdPct\":25,"
                + "  \"markerName\":\".stfolder\","
                + "  \"filesystemType\":\"basic\","
                + "  \"customV2Flag\":42,"
                + "  \"versioning\":{"
                + "    \"type\":\"simple\","
                + "    \"params\":{\"keep\":\"5\"},"
                + "    \"cleanupIntervalS\":1800,"
                + "    \"fsPath\":\"/srv/versions\","
                + "    \"fsType\":\"basic\","
                + "    \"unknownVersioningKey\":\"keep-v\""
                + "  },"
                + "  \"devices\":["
                + "    {\"deviceID\":\"" + LOCAL_ID + "\",\"introducedBy\":\"\",\"encryptionPassword\":\"\"},"
                + "    {\"deviceID\":\"" + PEER_1 + "\",\"introducedBy\":\"" + INTRODUCER_ID + "\",\"encryptionPassword\":\"secret-pass\",\"unknownShareMeta\":\"keep-share\"}"
                + "  ]"
                + "}],"
                + "\"devices\":["
                + "  {\"deviceID\":\"" + LOCAL_ID + "\",\"name\":\"Local\",\"addresses\":[\"dynamic\"],\"compression\":\"metadata\",\"introducer\":false,\"paused\":false,\"ignoredFolders\":[]},"
                + "  {\"deviceID\":\"" + PEER_1 + "\",\"name\":\"Peer1\",\"addresses\":[\"dynamic\"],\"compression\":\"metadata\",\"introducer\":false,\"paused\":false,\"autoAcceptFolders\":true,\"maxRecvKbps\":2048,\"unknownDevField\":\"preserve\",\"ignoredFolders\":[{\"id\":\"old-ign\",\"label\":\"Old\",\"time\":\"2026-01-01T00:00:00Z\",\"customKey\":\"x\"}]},"
                + "  {\"deviceID\":\"" + PEER_2 + "\",\"name\":\"Peer2\",\"addresses\":[\"dynamic\"],\"compression\":\"metadata\",\"introducer\":false,\"paused\":false,\"untrusted\":true,\"maxRecvKbps\":512,\"ignoredFolders\":[]}"
                + "],"
                + "\"gui\":{"
                + "  \"enabled\":true,"
                + "  \"address\":\"127.0.0.1:8384\","
                + "  \"user\":\"syncthing\","
                + "  \"password\":\"$2a$04$alreadyhashed\","
                + "  \"useTLS\":true,"
                + "  \"apiKey\":\"secret-key\","
                + "  \"insecureAdminAccess\":false,"
                + "  \"theme\":\"dark\","
                + "  \"insecureSkipHostcheck\":true"
                + "},"
                + "\"options\":{"
                + "  \"listenAddresses\":[\"default\"],"
                + "  \"globalAnnounceServers\":[\"default\"],"
                + "  \"globalAnnounceEnabled\":true,"
                + "  \"localAnnounceEnabled\":true,"
                + "  \"relaysEnabled\":true,"
                + "  \"natEnabled\":true,"
                + "  \"maxRecvKbps\":0,"
                + "  \"maxSendKbps\":0,"
                + "  \"urAccepted\":-1,"
                + "  \"databaseTuning\":\"small\","
                + "  \"crashReportingEnabled\":false"
                + "},"
                + "\"remoteIgnoredDevices\":["
                + "  {\"deviceID\":\"" + IGNORED_DEV_1 + "\",\"name\":\"Stray\",\"address\":\"192.0.2.5\",\"time\":\"2026-01-01T00:00:00Z\"}"
                + "],"
                + "\"ldap\":{\"address\":\"ldap.example:389\"},"
                + "\"unknownTopLevel\":\"stay-intact\""
                + "}";
        JsonObject parsed = StrictJson.parseObject(json);
        assertNotNull(parsed);
        return parsed;
    }

    private static void assertAllSeededV2FieldsPreserved(JsonObject cfg, boolean expectPeer1ShareMeta) {
        assertEquals("/srv/custom-default-path",
                cfg.getAsJsonObject("defaults").getAsJsonObject("folder").get("path").getAsString());
        assertEquals("default-grp",
                cfg.getAsJsonObject("defaults").getAsJsonObject("folder").get("group").getAsString());
        assertEquals("ldap.example:389", cfg.getAsJsonObject("ldap").get("address").getAsString());
        assertEquals("stay-intact", cfg.get("unknownTopLevel").getAsString());

        JsonObject docs = FakeSyncthingConfigServer.findById(cfg.getAsJsonArray("folders"), "id", "docs");
        assertNotNull(docs);
        assertEquals("work", docs.get("group").getAsString());
        assertFalse(docs.get("blockIndexing").getAsBoolean());
        assertEquals(42, docs.get("customV2Flag").getAsInt());

        JsonObject versioning = docs.getAsJsonObject("versioning");
        assertEquals(1800, versioning.get("cleanupIntervalS").getAsInt());
        assertEquals("/srv/versions", versioning.get("fsPath").getAsString());
        assertEquals("keep-v", versioning.get("unknownVersioningKey").getAsString());

        if (expectPeer1ShareMeta) {
            JsonObject p1Share = FakeSyncthingConfigServer.findById(docs.getAsJsonArray("devices"), "deviceID", PEER_1);
            assertNotNull(p1Share);
            assertEquals("secret-pass", p1Share.get("encryptionPassword").getAsString());
            assertEquals(INTRODUCER_ID, p1Share.get("introducedBy").getAsString());
            assertEquals("keep-share", p1Share.get("unknownShareMeta").getAsString());
        }

        JsonObject p1 = FakeSyncthingConfigServer.findById(cfg.getAsJsonArray("devices"), "deviceID", PEER_1);
        assertNotNull(p1);
        assertTrue(p1.get("autoAcceptFolders").getAsBoolean());
        assertEquals(2048, p1.get("maxRecvKbps").getAsInt());
        assertEquals("preserve", p1.get("unknownDevField").getAsString());

        JsonObject p2 = FakeSyncthingConfigServer.findById(cfg.getAsJsonArray("devices"), "deviceID", PEER_2);
        assertNotNull(p2);
        assertTrue(p2.get("untrusted").getAsBoolean());
        assertEquals(512, p2.get("maxRecvKbps").getAsInt());

        JsonObject opts = cfg.getAsJsonObject("options");
        assertEquals("small", opts.get("databaseTuning").getAsString());
        assertFalse(opts.get("crashReportingEnabled").getAsBoolean());

        JsonObject gui = cfg.getAsJsonObject("gui");
        assertEquals("dark", gui.get("theme").getAsString());
        assertTrue(gui.get("insecureSkipHostcheck").getAsBoolean());
    }

    private static Folder folderFromServer(FakeSyncthingConfigServer server, String id) {
        return GSON.fromJson(FakeSyncthingConfigServer.findById(
                server.config.getAsJsonArray("folders"), "id", id), Folder.class);
    }

    private static Device deviceFromServer(FakeSyncthingConfigServer server, String id) {
        return GSON.fromJson(FakeSyncthingConfigServer.findById(
                server.config.getAsJsonArray("devices"), "deviceID", id), Device.class);
    }

    private static Options optionsFromServer(FakeSyncthingConfigServer server) {
        return GSON.fromJson(server.config.getAsJsonObject("options"), Options.class);
    }

    private static Config.Gui guiFromServer(FakeSyncthingConfigServer server) {
        return GSON.fromJson(server.config.getAsJsonObject("gui"), Config.Gui.class);
    }

    @Test
    public void nativeEditsPreserveAllSeededV2AndUnknownFields() {
        FakeSyncthingConfigServer server = new FakeSyncthingConfigServer(buildSeededV2Config());
        RecordingHooks hooks = new RecordingHooks();
        ConfigMutationCoordinator coordinator = new ConfigMutationCoordinator(server, hooks);

        // 1. Edit folder label -> PATCH /rest/config/folders/docs with ONLY {"label": ...}
        Folder baseFolder = folderFromServer(server, "docs");
        Folder editedFolder = folderFromServer(server, "docs");
        editedFolder.label = "Docs Renamed";
        RecordingCallback cb = new RecordingCallback();
        coordinator.updateFolder(baseFolder, editedFolder, cb);
        assertEquals(1, cb.successCount);
        assertEquals("Docs Renamed", FakeSyncthingConfigServer.findById(
                server.config.getAsJsonArray("folders"), "id", "docs").get("label").getAsString());
        RecordedRequest lastReq = server.history.get(server.history.size() - 1);
        assertEquals("PATCH", lastReq.method);
        assertEquals(ConfigRequest.URI_FOLDERS, lastReq.basePath);
        assertEquals(1, StrictJson.parseObject(lastReq.body).size());
        assertAllSeededV2FieldsPreserved(server.config, true);

        // 2. Edit folder versioning keep param -> preserves cleanupIntervalS=1800, fsPath, unknownVersioningKey
        baseFolder = folderFromServer(server, "docs");
        editedFolder = folderFromServer(server, "docs");
        editedFolder.versioning.params.put("keep", "9");
        cb = new RecordingCallback();
        coordinator.updateFolder(baseFolder, editedFolder, cb);
        assertEquals(1, cb.successCount);
        assertEquals("9", FakeSyncthingConfigServer.findById(
                server.config.getAsJsonArray("folders"), "id", "docs")
                .getAsJsonObject("versioning").getAsJsonObject("params").get("keep").getAsString());
        assertAllSeededV2FieldsPreserved(server.config, true);

        // 3. Toggle folder share (add PEER_2) -> preserves PEER_1 encryptionPassword, introducedBy, unknownShareMeta
        baseFolder = folderFromServer(server, "docs");
        editedFolder = folderFromServer(server, "docs");
        editedFolder.addDevice(PEER_2);
        cb = new RecordingCallback();
        coordinator.updateFolder(baseFolder, editedFolder, cb);
        assertEquals(1, cb.successCount);
        assertNotNull(FakeSyncthingConfigServer.findById(
                FakeSyncthingConfigServer.findById(server.config.getAsJsonArray("folders"), "id", "docs")
                        .getAsJsonArray("devices"), "deviceID", PEER_2));
        assertAllSeededV2FieldsPreserved(server.config, true);

        // 4. Pause device PEER_1 -> PATCH /rest/config/devices/PEER_1 with ONLY {"paused": true}
        Device baseDev = deviceFromServer(server, PEER_1);
        Device editedDev = deviceFromServer(server, PEER_1);
        editedDev.paused = true;
        cb = new RecordingCallback();
        coordinator.editDevice(baseDev, editedDev, cb);
        assertEquals(1, cb.successCount);
        assertTrue(FakeSyncthingConfigServer.findById(
                server.config.getAsJsonArray("devices"), "deviceID", PEER_1).get("paused").getAsBoolean());
        lastReq = server.history.get(server.history.size() - 1);
        assertEquals("PATCH", lastReq.method);
        assertEquals(ConfigRequest.URI_DEVICES, lastReq.basePath);
        assertEquals(1, StrictJson.parseObject(lastReq.body).size());
        assertAllSeededV2FieldsPreserved(server.config, true);

        // 5. Usage reporting option -> PATCH /rest/config/options with ONLY {"urAccepted": 3} + restart
        cb = new RecordingCallback();
        coordinator.setUsageReporting(optionsFromServer(server), 3, true, cb);
        assertEquals(1, cb.successCount);
        assertEquals(1, hooks.restartCount);
        assertEquals(3, server.config.getAsJsonObject("options").get("urAccepted").getAsInt());
        lastReq = server.history.get(server.history.size() - 1);
        assertEquals("PATCH", lastReq.method);
        assertEquals(ConfigRequest.URI_OPTIONS, lastReq.basePath);
        assertEquals(1, StrictJson.parseObject(lastReq.body).size());
        assertAllSeededV2FieldsPreserved(server.config, true);

        // 6. Ignore device -> atomic PUT /rest/config keeping IGNORED_DEV_1 + all v2 fields
        cb = new RecordingCallback();
        coordinator.ignoreDevice(IGNORED_DEV_2, "NewStray", "192.0.2.9", "2026-06-01T12:00:00Z", cb);
        assertEquals(1, cb.successCount);
        assertEquals(2, server.config.getAsJsonArray("remoteIgnoredDevices").size());
        assertAllSeededV2FieldsPreserved(server.config, true);

        // 7. Ignore folder on PEER_1 -> PATCH /rest/config/devices/PEER_1 with ONLY {"ignoredFolders": [...]}
        cb = new RecordingCallback();
        coordinator.ignoreFolder(PEER_1, "share-req", "Requested", "2026-06-01T12:05:00Z", cb);
        assertEquals(1, cb.successCount);
        JsonArray p1Ignored = FakeSyncthingConfigServer.findById(
                server.config.getAsJsonArray("devices"), "deviceID", PEER_1).getAsJsonArray("ignoredFolders");
        assertEquals(2, p1Ignored.size());
        assertEquals("x", p1Ignored.get(0).getAsJsonObject().get("customKey").getAsString());
        assertEquals("share-req", p1Ignored.get(1).getAsJsonObject().get("id").getAsString());
        assertAllSeededV2FieldsPreserved(server.config, true);

        // 8. Undo ignored devices and folders -> atomic PUT /rest/config clearing only ignored lists
        cb = new RecordingCallback();
        coordinator.undoIgnoredDevicesAndFolders(cb);
        assertEquals(1, cb.successCount);
        assertEquals(0, server.config.getAsJsonArray("remoteIgnoredDevices").size());
        for (JsonElement el : server.config.getAsJsonArray("devices")) {
            assertEquals(0, el.getAsJsonObject().getAsJsonArray("ignoredFolders").size());
        }
        assertAllSeededV2FieldsPreserved(server.config, true);
    }

    @Test
    public void unrelatedFolderDeviceAndShareAddedElsewhereSurviveNativeSave() {
        FakeSyncthingConfigServer server = new FakeSyncthingConfigServer(buildSeededV2Config());
        RecordingHooks hooks = new RecordingHooks();
        ConfigMutationCoordinator coordinator = new ConfigMutationCoordinator(server, hooks);

        // Native editor loads baseline BEFORE Web GUI adds unrelated folder, device, and share.
        Folder baseline = folderFromServer(server, "docs");
        Folder edited = folderFromServer(server, "docs");

        // Web GUI adds brand new folder, brand new device PEER_3, and shares "docs" with PEER_3 (with password).
        server.config.getAsJsonArray("folders").add(StrictJson.parseObject(
                "{\"id\":\"web-added\",\"label\":\"WebFolder\",\"path\":\"/data/web\",\"type\":\"sendreceive\","
                        + "\"versioning\":{\"type\":\"\",\"params\":{}},\"devices\":[]}"));
        server.config.getAsJsonArray("devices").add(StrictJson.parseObject(
                "{\"deviceID\":\"" + PEER_3 + "\",\"name\":\"WebPeer\",\"addresses\":[\"dynamic\"],\"ignoredFolders\":[]}"));
        FakeSyncthingConfigServer.findById(server.config.getAsJsonArray("folders"), "id", "docs")
                .getAsJsonArray("devices")
                .add(StrictJson.parseObject("{\"deviceID\":\"" + PEER_3 + "\",\"encryptionPassword\":\"web-pw\"}"));

        // Native editor changes label and toggles PEER_2 on, then saves.
        edited.label = "Native Label";
        edited.addDevice(PEER_2);
        RecordingCallback cb = new RecordingCallback();
        coordinator.updateFolder(baseline, edited, cb);

        assertEquals(1, cb.successCount);
        assertNotNull(FakeSyncthingConfigServer.findById(server.config.getAsJsonArray("folders"), "id", "web-added"));
        assertNotNull(FakeSyncthingConfigServer.findById(server.config.getAsJsonArray("devices"), "deviceID", PEER_3));
        JsonArray docsDevices = FakeSyncthingConfigServer.findById(
                server.config.getAsJsonArray("folders"), "id", "docs").getAsJsonArray("devices");
        JsonObject peer3Share = FakeSyncthingConfigServer.findById(docsDevices, "deviceID", PEER_3);
        assertNotNull(peer3Share);
        assertEquals("web-pw", peer3Share.get("encryptionPassword").getAsString());
        assertNotNull(FakeSyncthingConfigServer.findById(docsDevices, "deviceID", PEER_2));
        assertAllSeededV2FieldsPreserved(server.config, true);
    }

    @Test
    public void concurrentEditToDifferentFieldSurvivesAndSameFieldTriggersConflict() {
        FakeSyncthingConfigServer server = new FakeSyncthingConfigServer(buildSeededV2Config());
        RecordingHooks hooks = new RecordingHooks();
        ConfigMutationCoordinator coordinator = new ConfigMutationCoordinator(server, hooks);

        // Part A: Web GUI edits label & group while native screen is open; native screen edits paused.
        Folder baseline = folderFromServer(server, "docs");
        Folder edited = folderFromServer(server, "docs");
        JsonObject serverDocs = FakeSyncthingConfigServer.findById(server.config.getAsJsonArray("folders"), "id", "docs");
        serverDocs.addProperty("label", "Web Concurrent Label");
        serverDocs.addProperty("group", "web-group");

        edited.paused = true;
        RecordingCallback cb = new RecordingCallback();
        coordinator.updateFolder(baseline, edited, cb);

        assertEquals(1, cb.successCount);
        assertTrue(serverDocs.get("paused").getAsBoolean());
        assertEquals("Web Concurrent Label", serverDocs.get("label").getAsString());
        assertEquals("web-group", serverDocs.get("group").getAsString());

        // Part B: Web GUI edits the SAME field (label) while native screen is open -> CONFLICT!
        Folder baseline2 = folderFromServer(server, "docs");
        Folder edited2 = folderFromServer(server, "docs");
        serverDocs.addProperty("label", "Web V2 Label");
        edited2.label = "Native Conflicting Label";

        int writesBefore = countWriteRequests(server.history);
        RecordingCallback conflictCb = new RecordingCallback();
        coordinator.updateFolder(baseline2, edited2, conflictCb);

        assertEquals(0, conflictCb.successCount);
        assertEquals(1, conflictCb.errorCount);
        assertEquals(ConfigMutationCoordinator.ErrorType.CONFLICT, conflictCb.lastErrorType);
        assertEquals(writesBefore, countWriteRequests(server.history));
        assertEquals("Web V2 Label", serverDocs.get("label").getAsString());
        assertEquals(1, hooks.reloadCount);
        assertEquals(0, hooks.restartCount);
    }

    @Test
    public void injectedErrorNoAckNoRestartAndCompoundSaveAtomicity() {
        FakeSyncthingConfigServer server = new FakeSyncthingConfigServer(buildSeededV2Config());
        RecordingHooks hooks = new RecordingHooks();
        ConfigMutationCoordinator coordinator = new ConfigMutationCoordinator(server, hooks);

        // 1. Injected error on restart-requiring options save -> no ack, no restart, prior value intact.
        server.failNextWriteError = "HTTP 500: disk full";
        RecordingCallback failCb = new RecordingCallback();
        coordinator.setUsageReporting(optionsFromServer(server), 3, true, failCb);
        assertEquals(0, failCb.successCount);
        assertEquals(1, failCb.errorCount);
        assertEquals(ConfigMutationCoordinator.ErrorType.NETWORK_OR_HTTP, failCb.lastErrorType);
        assertEquals(0, hooks.successCount);
        assertEquals(0, hooks.restartCount);
        assertEquals(1, hooks.reloadCount);
        assertEquals(-1, server.config.getAsJsonObject("options").get("urAccepted").getAsInt());

        // Succeeding write triggers restart ONLY after 2xx.
        RecordingCallback okCb = new RecordingCallback();
        coordinator.setUsageReporting(optionsFromServer(server), 3, true, okCb);
        assertEquals(1, okCb.successCount);
        assertEquals(1, hooks.successCount);
        assertEquals(1, hooks.restartCount);
        assertEquals(3, server.config.getAsJsonObject("options").get("urAccepted").getAsInt());

        // 2. Compound save (BOTH gui.address AND options.maxRecvKbps) with injected error -> ALL parts unchanged!
        Config.Gui baseGui = guiFromServer(server);
        Config.Gui editGui = guiFromServer(server);
        editGui.address = "127.0.0.1:9999";

        Options baseOpt = optionsFromServer(server);
        Options editOpt = optionsFromServer(server);
        editOpt.maxRecvKbps = 4096;

        server.failNextWriteError = "HTTP 500: injected atomic write failure";
        int historyStart = server.history.size();
        RecordingCallback compoundFail = new RecordingCallback();
        coordinator.saveSettings(baseGui, editGui, baseOpt, editOpt, true, compoundFail);

        assertEquals(0, compoundFail.successCount);
        assertEquals(1, compoundFail.errorCount);
        assertEquals(1, hooks.restartCount); // unchanged!
        assertEquals("127.0.0.1:8384", server.config.getAsJsonObject("gui").get("address").getAsString());
        assertEquals(0, server.config.getAsJsonObject("options").get("maxRecvKbps").getAsInt());
        // Verify compound save used exactly ONE PUT /rest/config (not two PATCHes).
        List<RecordedRequest> compoundReqs = server.history.subList(historyStart, server.history.size());
        assertEquals(2, compoundReqs.size());
        assertEquals("GET", compoundReqs.get(0).method);
        assertEquals(ConfigRequest.URI_CONFIG, compoundReqs.get(0).basePath);
        assertEquals("PUT", compoundReqs.get(1).method);
        assertEquals(ConfigRequest.URI_CONFIG, compoundReqs.get(1).basePath);

        // Retry compound save cleanly -> BOTH update atomically and restart fires!
        RecordingCallback compoundOk = new RecordingCallback();
        coordinator.saveSettings(baseGui, editGui, baseOpt, editOpt, true, compoundOk);
        assertEquals(1, compoundOk.successCount);
        assertEquals(2, hooks.restartCount);
        assertEquals("127.0.0.1:9999", server.config.getAsJsonObject("gui").get("address").getAsString());
        assertEquals(4096, server.config.getAsJsonObject("options").get("maxRecvKbps").getAsInt());
        assertAllSeededV2FieldsPreserved(server.config, true);

        // 3. GUI-only edit routes to PATCH /rest/config/gui (NOT PUT /rest/config).
        Config.Gui baseGui2 = guiFromServer(server);
        Config.Gui editGui2 = guiFromServer(server);
        editGui2.address = "127.0.0.1:8385";
        int guiStart = server.history.size();
        RecordingCallback guiCb = new RecordingCallback();
        coordinator.saveSettings(baseGui2, editGui2, optionsFromServer(server), optionsFromServer(server), true, guiCb);
        assertEquals(1, guiCb.successCount);
        assertEquals("PATCH", server.history.get(guiStart + 1).method);
        assertEquals(ConfigRequest.URI_GUI, server.history.get(guiStart + 1).basePath);
        assertEquals("127.0.0.1:8385", server.config.getAsJsonObject("gui").get("address").getAsString());
    }

    @Test
    public void serializationFifoAndShutdownCancellation() {
        FakeSyncthingConfigServer server = new FakeSyncthingConfigServer(buildSeededV2Config());
        server.deferResponses = true;
        RecordingHooks hooks = new RecordingHooks();
        ConfigMutationCoordinator coordinator = new ConfigMutationCoordinator(server, hooks);

        Folder base1 = folderFromServer(server, "docs");
        Folder edit1 = folderFromServer(server, "docs");
        edit1.label = "Step 1";

        Device base2 = deviceFromServer(server, PEER_1);
        Device edit2 = deviceFromServer(server, PEER_1);
        edit2.paused = true;

        RecordingCallback cb1 = new RecordingCallback();
        RecordingCallback cb2 = new RecordingCallback();

        coordinator.updateFolder(base1, edit1, cb1);
        coordinator.editDevice(base2, edit2, cb2);

        // Strictly FIFO: only op1's GET is in flight; op2 must NOT start yet.
        assertEquals(1, server.history.size());
        assertEquals("GET", server.history.get(0).method);
        assertEquals(ConfigRequest.URI_FOLDERS, server.history.get(0).basePath);

        // Finish op1's GET -> op1's PATCH starts, op2 STILL queued.
        assertTrue(server.runNextDeferred());
        assertEquals(2, server.history.size());
        assertEquals("PATCH", server.history.get(1).method);

        // Finish op1's PATCH -> op1 completes AND op2's GET starts immediately.
        assertTrue(server.runNextDeferred());
        assertEquals(1, cb1.successCount);
        assertEquals(3, server.history.size());
        assertEquals("GET", server.history.get(2).method);
        assertEquals(ConfigRequest.URI_DEVICES, server.history.get(2).basePath);

        // Enqueue a 3rd op and call shutdown() while op2 is in flight.
        RecordingCallback cb3 = new RecordingCallback();
        coordinator.removeDevice(PEER_2, cb3);
        coordinator.shutdown();

        assertEquals(1, cb2.errorCount);
        assertEquals(ConfigMutationCoordinator.ErrorType.CANCELLED, cb2.lastErrorType);
        assertEquals(1, cb3.errorCount);
        assertEquals(ConfigMutationCoordinator.ErrorType.CANCELLED, cb3.lastErrorType);
        assertTrue(server.cancelCount >= 1);

        // Draining any remaining deferred callback after shutdown must have zero effect.
        while (server.runNextDeferred()) {
            // drain
        }
        assertEquals(1, hooks.successCount);
        assertEquals(0, hooks.restartCount);
    }

    @Test
    public void createAndRemoveFolderAndDeviceInheritDefaultsAndCleanlyDelete() {
        FakeSyncthingConfigServer server = new FakeSyncthingConfigServer(buildSeededV2Config());
        RecordingHooks hooks = new RecordingHooks();
        ConfigMutationCoordinator coordinator = new ConfigMutationCoordinator(server, hooks);

        Folder newFolder = new Folder();
        newFolder.id = "notes";
        newFolder.label = "Notes";
        newFolder.path = "/data/notes";
        newFolder.type = Constants.FOLDER_TYPE_SEND_RECEIVE;
        newFolder.rescanIntervalS = 3600;
        newFolder.versioning = new Folder.Versioning();

        RecordingCallback cb = new RecordingCallback();
        coordinator.createFolder(newFolder, cb);
        assertEquals(1, cb.successCount);

        // Created folder inherited defaults.folder.group & blockIndexing=false from core defaults!
        JsonObject created = FakeSyncthingConfigServer.findById(server.config.getAsJsonArray("folders"), "id", "notes");
        assertNotNull(created);
        assertEquals("default-grp", created.get("group").getAsString());
        assertFalse(created.get("blockIndexing").getAsBoolean());

        // Delete folder
        cb = new RecordingCallback();
        coordinator.removeFolder("notes", cb);
        assertEquals(1, cb.successCount);
        assertEquals(1, server.config.getAsJsonArray("folders").size());

        // Add device inheriting defaults.device
        Device newDev = new Device();
        newDev.deviceID = PEER_3.toLowerCase();
        newDev.name = "Peer3";
        newDev.addresses = Arrays.asList("dynamic");
        newDev.compression = "metadata";
        cb = new RecordingCallback();
        coordinator.addDevice(newDev, PEER_3, cb);
        assertEquals(1, cb.successCount);
        JsonObject addedDev = FakeSyncthingConfigServer.findById(server.config.getAsJsonArray("devices"), "deviceID", PEER_3);
        assertNotNull(addedDev);
        assertTrue(addedDev.get("autoAcceptFolders").getAsBoolean());
        assertEquals(1234, addedDev.get("maxRecvKbps").getAsInt());

        // Remove device
        cb = new RecordingCallback();
        coordinator.removeDevice(PEER_3, cb);
        assertEquals(1, cb.successCount);
        assertEquals(3, server.config.getAsJsonArray("devices").size());
    }

    @Test
    public void replacingEncryptedPeerWithNewPeerInSingleSaveDoesNotLeakPassword() {
        FakeSyncthingConfigServer server = new FakeSyncthingConfigServer(buildSeededV2Config());
        RecordingHooks hooks = new RecordingHooks();
        ConfigMutationCoordinator coordinator = new ConfigMutationCoordinator(server, hooks);

        Folder baseline = GSON.fromJson(server.config.getAsJsonArray("folders").get(0), Folder.class);
        Folder edited = GSON.fromJson(server.config.getAsJsonArray("folders").get(0), Folder.class);
        // Remove PEER_1 (which carries encryptionPassword="secret-enc" & introducedBy=PEER_2)
        // and add PEER_3 in the SAME save so Go slice slot reuse would occur if fields were omitted.
        edited.removeDevice(PEER_1);
        edited.addDevice(PEER_3);

        RecordingCallback cb = new RecordingCallback();
        coordinator.updateFolder(baseline, edited, cb);
        assertEquals(1, cb.successCount);

        JsonArray devices = server.config.getAsJsonArray("folders").get(0).getAsJsonObject().getAsJsonArray("devices");
        assertNull(FakeSyncthingConfigServer.findById(devices, "deviceID", PEER_1));
        JsonObject peer3Share = FakeSyncthingConfigServer.findById(devices, "deviceID", PEER_3);
        assertNotNull(peer3Share);
        assertEquals("", peer3Share.get("encryptionPassword").getAsString());
        assertEquals("", peer3Share.get("introducedBy").getAsString());
    }

    @Test
    public void duplicateCreateFolderAndDeviceFailWithConflictWithoutOverwriting() {
        FakeSyncthingConfigServer server = new FakeSyncthingConfigServer(buildSeededV2Config());
        RecordingHooks hooks = new RecordingHooks();
        ConfigMutationCoordinator coordinator = new ConfigMutationCoordinator(server, hooks);

        // Attempt to create duplicate folder "docs" with different path and empty devices.
        Folder dupFolder = new Folder();
        dupFolder.id = "docs";
        dupFolder.label = "Overwrite Attempt";
        dupFolder.path = "/evil/overwrite";
        RecordingCallback folderCb = new RecordingCallback();
        coordinator.createFolder(dupFolder, folderCb);
        assertEquals(0, folderCb.successCount);
        assertEquals(1, folderCb.errorCount);
        assertEquals(ConfigMutationCoordinator.ErrorType.CONFLICT, folderCb.lastErrorType);
        assertEquals(0, countWriteRequests(server.history));
        JsonObject existingDocs = FakeSyncthingConfigServer.findById(
                server.config.getAsJsonArray("folders"), "id", "docs");
        assertEquals("/data/docs", existingDocs.get("path").getAsString());
        assertEquals(2, existingDocs.getAsJsonArray("devices").size());

        // Attempt to add duplicate device using lowercase non-normalized ID.
        Device dupDevice = new Device();
        dupDevice.deviceID = PEER_1.toLowerCase(java.util.Locale.US);
        dupDevice.name = "Overwrite Peer";
        RecordingCallback devCb = new RecordingCallback();
        coordinator.addDeviceNormalized(dupDevice, new ConfigMutationCoordinator.DeviceAddCallback() {
            @Override
            public void onDeviceIdNormalized(String normalizedId) {
            }

            @Override
            public void onValidationError(String validationError) {
            }

            @Override
            public void onSuccess() {
                devCb.onSuccess();
            }

            @Override
            public void onError(ConfigMutationCoordinator.ErrorType errorType, String message) {
                devCb.onError(errorType, message);
            }
        });
        assertEquals(0, devCb.successCount);
        assertEquals(1, devCb.errorCount);
        assertEquals(ConfigMutationCoordinator.ErrorType.CONFLICT, devCb.lastErrorType);
        assertEquals(0, countWriteRequests(server.history));
        JsonObject existingPeer1 = FakeSyncthingConfigServer.findById(
                server.config.getAsJsonArray("devices"), "deviceID", PEER_1);
        assertEquals("Peer1", existingPeer1.get("name").getAsString());
    }

    @Test
    public void createFolderHonorsEmptySelectionAndPreservesDefaultVersioningNestedFields() {
        JsonObject seeded = buildSeededV2Config();
        JsonObject defFolder = seeded.getAsJsonObject("defaults").getAsJsonObject("folder");
        JsonArray defDevs = new JsonArray();
        JsonObject templatePeer = new JsonObject();
        templatePeer.addProperty("deviceID", PEER_2);
        templatePeer.addProperty("introducedBy", "");
        templatePeer.addProperty("encryptionPassword", "template-pw");
        defDevs.add(templatePeer);
        defFolder.add("devices", defDevs);
        JsonObject defV = defFolder.getAsJsonObject("versioning");
        defV.addProperty("type", "simple");
        JsonObject defVParams = new JsonObject();
        defVParams.addProperty("keep", "7");
        defV.add("params", defVParams);
        defV.addProperty("cleanupIntervalS", 9876);
        defV.addProperty("fsPath", "/srv/default-versions");

        // Verify form template initialization helper picks up defaults.folder.devices & versioning.
        Folder templateModel = GSON.fromJson(defFolder, Folder.class);
        Folder formFolder = new Folder();
        formFolder.id = "from-template";
        formFolder.path = "/data/from-template";
        FolderActivity.applyDefaultFolderTemplate(formFolder, templateModel);
        assertNotNull(formFolder.getDevice(PEER_2));
        assertEquals("simple", formFolder.versioning.type);
        assertEquals("7", formFolder.versioning.params.get("keep"));

        // User explicitly unchecks PEER_2 and edits versioning to trashcan(14).
        formFolder.removeDevice(PEER_2);
        formFolder.versioning = new Folder.Versioning();
        formFolder.versioning.type = "trashcan";
        formFolder.versioning.params.put("cleanoutDays", "14");

        FakeSyncthingConfigServer server = new FakeSyncthingConfigServer(seeded);
        RecordingHooks hooks = new RecordingHooks();
        ConfigMutationCoordinator coordinator = new ConfigMutationCoordinator(server, hooks);

        RecordingCallback cb = new RecordingCallback();
        coordinator.createFolder(formFolder, cb);
        assertEquals(1, cb.successCount);

        JsonObject created = FakeSyncthingConfigServer.findById(
                server.config.getAsJsonArray("folders"), "id", "from-template");
        assertNotNull(created);
        assertEquals(0, created.getAsJsonArray("devices").size());
        JsonObject createdV = created.getAsJsonObject("versioning");
        assertEquals("trashcan", createdV.get("type").getAsString());
        assertEquals("14", createdV.getAsJsonObject("params").get("cleanoutDays").getAsString());
        assertEquals(9876, createdV.get("cleanupIntervalS").getAsInt());
        assertEquals("/srv/default-versions", createdV.get("fsPath").getAsString());

        // User explicitly disables versioning ("") -> must NOT inherit "simple", still preserves cleanupIntervalS=9876!
        Folder noneFolder = new Folder();
        noneFolder.id = "none-versioning";
        noneFolder.path = "/data/none-versioning";
        noneFolder.versioning = new Folder.Versioning();
        noneFolder.versioning.type = "";
        RecordingCallback cbNone = new RecordingCallback();
        coordinator.createFolder(noneFolder, cbNone);
        assertEquals(1, cbNone.successCount);
        JsonObject createdNone = FakeSyncthingConfigServer.findById(
                server.config.getAsJsonArray("folders"), "id", "none-versioning");
        assertEquals(0, createdNone.getAsJsonArray("devices").size());
        assertEquals("", createdNone.getAsJsonObject("versioning").get("type").getAsString());
        assertEquals(9876, createdNone.getAsJsonObject("versioning").get("cleanupIntervalS").getAsInt());
    }

    @Test
    public void folderCreatePreservesReceiveOnlyTemplateAndZeroRescanThroughWritablePathSelection() {
        JsonObject seeded = buildSeededV2Config();
        JsonObject defFolder = seeded.getAsJsonObject("defaults").getAsJsonObject("folder");
        defFolder.addProperty("type", Constants.FOLDER_TYPE_RECEIVE_ONLY);
        defFolder.addProperty("rescanIntervalS", 0);

        // Simulate FolderActivity.initFolder() defaults, then template application, then path picker.
        Folder formFolder = new Folder();
        formFolder.id = "ro-zero-rescan";
        formFolder.label = "Receive Only";
        formFolder.type = Constants.FOLDER_TYPE_SEND_RECEIVE;
        formFolder.rescanIntervalS = 3600;
        formFolder.versioning = new Folder.Versioning();

        Folder templateModel = GSON.fromJson(defFolder, Folder.class);
        FolderActivity.applyDefaultFolderTemplate(formFolder, templateModel);
        assertEquals(Constants.FOLDER_TYPE_RECEIVE_ONLY, formFolder.type);
        assertEquals(0, formFolder.rescanIntervalS);

        // Selecting a writable path must NOT overwrite receiveonly with sendreceive.
        String savedBeforeRo = FolderActivity.resolveTypeForPathWritability(formFolder, true, null);
        assertNull(savedBeforeRo);
        assertEquals(Constants.FOLDER_TYPE_RECEIVE_ONLY, formFolder.type);

        // Selecting a read-only path forces sendonly, then switching back to writable restores receiveonly.
        savedBeforeRo = FolderActivity.resolveTypeForPathWritability(formFolder, false, savedBeforeRo);
        assertEquals(Constants.FOLDER_TYPE_SEND_ONLY, formFolder.type);
        savedBeforeRo = FolderActivity.resolveTypeForPathWritability(formFolder, true, savedBeforeRo);
        assertNull(savedBeforeRo);
        assertEquals(Constants.FOLDER_TYPE_RECEIVE_ONLY, formFolder.type);

        // Apply share-notification EXTRA_DEVICE_ID once, uncheck it, and verify a repeat refresh does not re-add it.
        assertTrue(FolderActivity.applyExtraDeviceIdOnce(formFolder, PEER_2, false));
        assertNotNull(formFolder.getDevice(PEER_2));
        formFolder.removeDevice(PEER_2);
        assertFalse(FolderActivity.applyExtraDeviceIdOnce(formFolder, PEER_2, true));
        assertNull(formFolder.getDevice(PEER_2));

        // Even if the server's defaults.folder.rescanIntervalS changes to 7200 while the form is open,
        // the POST payload must explicitly emit rescanIntervalS=0 and create the folder with 0!
        formFolder.path = "/data/ro-zero-rescan";
        FakeSyncthingConfigServer server = new FakeSyncthingConfigServer(seeded);
        server.config.getAsJsonObject("defaults").getAsJsonObject("folder").addProperty("rescanIntervalS", 7200);
        ConfigMutationCoordinator coordinator = new ConfigMutationCoordinator(server, new RecordingHooks());
        RecordingCallback cb = new RecordingCallback();
        coordinator.createFolder(formFolder, cb);
        assertEquals(1, cb.successCount);

        RecordedRequest postReq = null;
        for (RecordedRequest r : server.history) {
            if ("POST".equals(r.method) && ConfigRequest.URI_FOLDERS.equals(r.basePath)) {
                postReq = r;
            }
        }
        assertNotNull(postReq);
        JsonObject postJson = StrictJson.parseObject(postReq.body);
        assertNotNull(postJson);
        assertTrue("POST body must explicitly emit rescanIntervalS=0", postJson.has("rescanIntervalS"));
        assertEquals(0, postJson.get("rescanIntervalS").getAsInt());

        JsonObject created = FakeSyncthingConfigServer.findById(
                server.config.getAsJsonArray("folders"), "id", "ro-zero-rescan");
        assertNotNull(created);
        assertEquals(Constants.FOLDER_TYPE_RECEIVE_ONLY, created.get("type").getAsString());
        assertEquals(0, created.get("rescanIntervalS").getAsInt());
        assertEquals(0, created.getAsJsonArray("devices").size());
    }

    @Test
    public void deviceNameConflictReloadNotifiesSettingsBufferAndRetrySucceeds() {
        FakeSyncthingConfigServer server = new FakeSyncthingConfigServer(buildSeededV2Config());
        SettingsActivity.SettingsBuffer settingsBuffer = new SettingsActivity.SettingsBuffer();
        final Config[] cachedConfig = new Config[]{
                RestApiInitCoordinator.parseConfig(server.config.toString(), LOCAL_ID)
        };
        assertNotNull(cachedConfig[0]);

        Runnable notifySettings = () -> {
            Device local = null;
            for (Device d : cachedConfig[0].devices) {
                if (LOCAL_ID.equals(d.deviceID)) {
                    local = d;
                    break;
                }
            }
            settingsBuffer.applyRefresh(cachedConfig[0].options, cachedConfig[0].gui, local, null);
        };
        notifySettings.run();
        assertEquals("Local", settingsBuffer.captureDeviceRenameBaseline(null).name);

        // Concurrent external rename on server while Settings is open.
        FakeSyncthingConfigServer.findById(server.config.getAsJsonArray("devices"), "deviceID", LOCAL_ID)
                .addProperty("name", "WebRenamed");

        // Capture deferred reload GET /rest/config triggered by coordinator's onReloadRequested().
        final Runnable[] deferredReload = new Runnable[1];
        ConfigMutationCoordinator coordinator = new ConfigMutationCoordinator(
                server,
                new ConfigMutationCoordinator.Hooks() {
                    @Override
                    public void onMutationSucceeded(boolean restartRequired) {
                    }

                    @Override
                    public void onReloadRequested() {
                        // Simulate asynchronous GET /rest/config completing via RestApi.applyReloadedConfig.
                        deferredReload[0] = () -> RestApi.applyReloadedConfig(
                                server.config.toString(),
                                LOCAL_ID,
                                cfg -> cachedConfig[0] = cfg,
                                notifySettings);
                    }

                    @Override
                    public void onMutationFailed(ConfigMutationCoordinator.ErrorType errorType, String message) {
                    }
                });

        // First rename attempt conflicts; error callback runs BEFORE async reload completes.
        Device firstBaseline = settingsBuffer.captureDeviceRenameBaseline(null);
        Device firstEdit = SettingsActivity.SettingsBuffer.copyDevice(firstBaseline);
        firstEdit.name = "MyPhone";
        RecordingCallback firstCb = new RecordingCallback();
        coordinator.editDevice(firstBaseline, firstEdit, new ConfigMutationCoordinator.MutationCallback() {
            @Override
            public void onSuccess() {
                firstCb.onSuccess();
            }

            @Override
            public void onError(ConfigMutationCoordinator.ErrorType errorType, String message) {
                firstCb.onError(errorType, message);
                Device currentCached = null;
                for (Device d : cachedConfig[0].devices) {
                    if (LOCAL_ID.equals(d.deviceID)) {
                        currentCached = d;
                        break;
                    }
                }
                assertFalse(settingsBuffer.onLocalDeviceRenameFailed(firstBaseline, currentCached));
            }
        });
        assertEquals(1, firstCb.errorCount);
        assertEquals(ConfigMutationCoordinator.ErrorType.CONFLICT, firstCb.lastErrorType);
        assertNotNull("Conflict must schedule config reload", deferredReload[0]);

        // Async reload finishes -> RestApi.applyReloadedConfig notifies Settings -> baseline updates to "WebRenamed"!
        deferredReload[0].run();
        assertEquals("WebRenamed", settingsBuffer.captureDeviceRenameBaseline(null).name);

        // Second rename attempt now uses fresh baseline "WebRenamed" and SUCCEEDS!
        Device retryBaseline = settingsBuffer.captureDeviceRenameBaseline(null);
        Device retryEdit = SettingsActivity.SettingsBuffer.copyDevice(retryBaseline);
        retryEdit.name = "MyPhone";
        RecordingCallback retryCb = new RecordingCallback();
        coordinator.editDevice(retryBaseline, retryEdit, retryCb);
        assertEquals(1, retryCb.successCount);
        assertEquals(0, retryCb.errorCount);
        assertEquals("MyPhone", FakeSyncthingConfigServer.findById(
                server.config.getAsJsonArray("devices"), "deviceID", LOCAL_ID).get("name").getAsString());
    }

    @Test
    public void versioningParamEditDetectsConcurrentTypeChangeAsConflict() {
        FakeSyncthingConfigServer server = new FakeSyncthingConfigServer(buildSeededV2Config());
        RecordingHooks hooks = new RecordingHooks();
        ConfigMutationCoordinator coordinator = new ConfigMutationCoordinator(server, hooks);

        Folder baseline = GSON.fromJson(server.config.getAsJsonArray("folders").get(0), Folder.class);
        Folder edited = GSON.fromJson(server.config.getAsJsonArray("folders").get(0), Folder.class);
        edited.versioning.params.put("keep", "9");

        // Concurrent Web GUI changes versioning.type from "simple" to "trashcan" while keeping keep="5".
        server.config.getAsJsonArray("folders").get(0).getAsJsonObject()
                .getAsJsonObject("versioning").addProperty("type", "trashcan");

        RecordingCallback cb = new RecordingCallback();
        coordinator.updateFolder(baseline, edited, cb);
        assertEquals(0, cb.successCount);
        assertEquals(1, cb.errorCount);
        assertEquals(ConfigMutationCoordinator.ErrorType.CONFLICT, cb.lastErrorType);
        assertEquals(0, countWriteRequests(server.history));
        assertEquals("trashcan", server.config.getAsJsonArray("folders").get(0).getAsJsonObject()
                .getAsJsonObject("versioning").get("type").getAsString());
    }

    @Test
    public void addDeviceNormalizedEntersFifoBeforeSubsequentRemoveDevice() {
        FakeSyncthingConfigServer server = new FakeSyncthingConfigServer(buildSeededV2Config());
        server.deferResponses = true;
        RecordingHooks hooks = new RecordingHooks();
        ConfigMutationCoordinator coordinator = new ConfigMutationCoordinator(server, hooks);

        Device newDev = new Device();
        newDev.deviceID = PEER_3.toLowerCase(java.util.Locale.US);
        newDev.name = "Peer Three";
        newDev.addresses = Arrays.asList("dynamic");
        newDev.compression = "metadata";

        RecordingCallback addCb = new RecordingCallback();
        RecordingCallback remCb = new RecordingCallback();
        coordinator.addDeviceNormalized(newDev, new ConfigMutationCoordinator.DeviceAddCallback() {
            @Override
            public void onDeviceIdNormalized(String normalizedId) {
            }

            @Override
            public void onValidationError(String validationError) {
            }

            @Override
            public void onSuccess() {
                addCb.onSuccess();
            }

            @Override
            public void onError(ConfigMutationCoordinator.ErrorType errorType, String message) {
                addCb.onError(errorType, message);
            }
        });
        coordinator.removeDevice(PEER_3, remCb);

        // Step 1: ONLY /rest/svc/deviceid is in flight; DELETE must wait behind addDeviceNormalized!
        assertEquals(1, server.history.size());
        assertEquals("/rest/svc/deviceid", server.history.get(0).basePath);

        // Step 2: Normalization completes -> GET /rest/config/devices starts; DELETE STILL queued.
        assertTrue(server.runNextDeferred());
        assertEquals(2, server.history.size());
        assertEquals("GET", server.history.get(1).method);
        assertEquals(ConfigRequest.URI_DEVICES, server.history.get(1).basePath);

        // Step 3: Duplicate check completes -> POST /rest/config/devices starts; DELETE STILL queued.
        assertTrue(server.runNextDeferred());
        assertEquals(3, server.history.size());
        assertEquals("POST", server.history.get(2).method);

        // Step 4: POST completes -> add succeeds AND ONLY NOW does DELETE start!
        assertTrue(server.runNextDeferred());
        assertEquals(1, addCb.successCount);
        assertEquals(4, server.history.size());
        assertEquals("DELETE", server.history.get(3).method);

        // Step 5: DELETE completes -> peer3 cleanly removed!
        assertTrue(server.runNextDeferred());
        assertEquals(1, remCb.successCount);
        assertNull(FakeSyncthingConfigServer.findById(
                server.config.getAsJsonArray("devices"), "deviceID", PEER_3));
    }

    private static int countWriteRequests(List<RecordedRequest> history) {
        int count = 0;
        for (RecordedRequest r : history) {
            if (!"GET".equals(r.method)) {
                count++;
            }
        }
        return count;
    }
}
