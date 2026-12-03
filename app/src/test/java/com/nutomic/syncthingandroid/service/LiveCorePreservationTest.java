package com.nutomic.syncthingandroid.service;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.nutomic.syncthingandroid.activities.FolderActivity;
import com.nutomic.syncthingandroid.http.ApiRequest;
import com.nutomic.syncthingandroid.http.StrictJson;
import com.nutomic.syncthingandroid.model.Config;
import com.nutomic.syncthingandroid.model.Device;
import com.nutomic.syncthingandroid.model.Folder;
import com.nutomic.syncthingandroid.model.Options;

import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Live integration tests against a real compiled Syncthing v2.1.7 host binary when
 * {@code SYNCTHING_LIVE_CORE_BIN} is provided (system property or environment variable).
 * Skips cleanly on plain {@code ./gradlew testDebugUnitTest} runs without a host binary.
 */
public class LiveCorePreservationTest {

    private static final String API_KEY = "live-test-api-key-0123456789";
    private static final Gson GSON = new Gson();

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static String requireLiveBinary() {
        String bin = System.getProperty("SYNCTHING_LIVE_CORE_BIN");
        if (bin == null || bin.isEmpty()) {
            bin = System.getenv("SYNCTHING_LIVE_CORE_BIN");
        }
        Assume.assumeTrue(
                "SYNCTHING_LIVE_CORE_BIN not set; skipping live Syncthing v2.1.7 integration tests",
                bin != null && !bin.isEmpty() && new File(bin).isFile());
        return bin;
    }

    @Test
    public void liveLosslessWritesConcurrentEditsAndAtomicity() throws Exception {
        String bin = requireLiveBinary();

        // Generate real cryptographically valid Syncthing Device IDs (Luhn-checked by core).
        String peer1Id = generateValidDeviceId(bin, tmp.newFolder("id-peer1"));
        String peer2Id = generateValidDeviceId(bin, tmp.newFolder("id-peer2"));
        String peer3Id = generateValidDeviceId(bin, tmp.newFolder("id-peer3"));
        String introducerId = generateValidDeviceId(bin, tmp.newFolder("id-intro"));
        String ignored1Id = generateValidDeviceId(bin, tmp.newFolder("id-ign1"));
        String ignored2Id = generateValidDeviceId(bin, tmp.newFolder("id-ign2"));

        File homeDir = tmp.newFolder("live-config-home");
        File docsDir = tmp.newFolder("live-docs");
        assertTrue(new File(docsDir, ".stfolder").mkdirs());
        File defaultPathDir = tmp.newFolder("custom-default-path");
        File versionsDir = tmp.newFolder("custom-versions-path");

        try (LiveSyncthingInstance instance = LiveSyncthingInstance.createAndStart(bin, homeDir, tmp.getRoot())) {
            String localId = instance.getMyId();

            // Seed rich v2 config fields via PUT /rest/config (simulating Web GUI configuration).
            JsonObject initialCfg = instance.getConfigJson();
            JsonObject defaultFolderCfg = initialCfg.getAsJsonObject("defaults").getAsJsonObject("folder");
            defaultFolderCfg.addProperty("path", defaultPathDir.getAbsolutePath());
            JsonObject defaultVersioningCfg = new JsonObject();
            defaultVersioningCfg.addProperty("type", "simple");
            JsonObject defVParams = new JsonObject();
            defVParams.addProperty("keep", "7");
            defaultVersioningCfg.add("params", defVParams);
            defaultVersioningCfg.addProperty("cleanupIntervalS", 9876);
            defaultVersioningCfg.addProperty("fsPath", versionsDir.getAbsolutePath());
            defaultVersioningCfg.addProperty("fsType", "basic");
            defaultFolderCfg.add("versioning", defaultVersioningCfg);
            JsonArray defFolderDevices = new JsonArray();
            JsonObject defPeer3Share = new JsonObject();
            defPeer3Share.addProperty("deviceID", peer3Id);
            defPeer3Share.addProperty("introducedBy", "");
            defPeer3Share.addProperty("encryptionPassword", "");
            defFolderDevices.add(defPeer3Share);
            defaultFolderCfg.add("devices", defFolderDevices);

            JsonObject peer1 = new JsonObject();
            peer1.addProperty("deviceID", peer1Id);
            peer1.addProperty("name", "Peer One");
            JsonArray dynAddr = new JsonArray();
            dynAddr.add("dynamic");
            peer1.add("addresses", dynAddr.deepCopy());
            peer1.addProperty("compression", "metadata");
            peer1.addProperty("autoAcceptFolders", true);
            peer1.addProperty("maxRecvKbps", 2048);
            JsonArray p1Ignored = new JsonArray();
            JsonObject oldIgn = new JsonObject();
            oldIgn.addProperty("id", "old-ign");
            oldIgn.addProperty("label", "Old Ignored");
            oldIgn.addProperty("time", "2026-01-01T00:00:00Z");
            p1Ignored.add(oldIgn);
            peer1.add("ignoredFolders", p1Ignored);

            JsonObject peer2 = new JsonObject();
            peer2.addProperty("deviceID", peer2Id);
            peer2.addProperty("name", "Peer Two");
            peer2.add("addresses", dynAddr.deepCopy());
            peer2.addProperty("compression", "metadata");
            peer2.addProperty("untrusted", true);
            peer2.addProperty("maxRecvKbps", 512);

            JsonObject peer3 = new JsonObject();
            peer3.addProperty("deviceID", peer3Id);
            peer3.addProperty("name", "Peer Three");
            peer3.add("addresses", dynAddr.deepCopy());
            peer3.addProperty("compression", "metadata");
            peer3.addProperty("untrusted", false);

            initialCfg.getAsJsonArray("devices").add(peer1);
            initialCfg.getAsJsonArray("devices").add(peer2);
            initialCfg.getAsJsonArray("devices").add(peer3);

            JsonObject docsFolder = new JsonObject();
            docsFolder.addProperty("id", "docs");
            docsFolder.addProperty("label", "Docs Café 日本語");
            docsFolder.addProperty("path", docsDir.getAbsolutePath());
            docsFolder.addProperty("type", "sendreceive");
            docsFolder.addProperty("group", "work-group");
            docsFolder.addProperty("blockIndexing", false);
            docsFolder.addProperty("fsWatcherEnabled", true);
            docsFolder.addProperty("fsWatcherDelayS", 10);
            docsFolder.addProperty("rescanIntervalS", 3600);
            docsFolder.addProperty("ignorePerms", true);

            JsonObject versioning = new JsonObject();
            versioning.addProperty("type", "simple");
            JsonObject vParams = new JsonObject();
            vParams.addProperty("keep", "5");
            versioning.add("params", vParams);
            versioning.addProperty("cleanupIntervalS", 1800);
            versioning.addProperty("fsPath", versionsDir.getAbsolutePath());
            versioning.addProperty("fsType", "basic");
            docsFolder.add("versioning", versioning);

            JsonArray folderDevices = new JsonArray();
            JsonObject localShare = new JsonObject();
            localShare.addProperty("deviceID", localId);
            folderDevices.add(localShare);
            JsonObject peer1Share = new JsonObject();
            peer1Share.addProperty("deviceID", peer1Id);
            peer1Share.addProperty("encryptionPassword", "enc-secret-123");
            peer1Share.addProperty("introducedBy", introducerId);
            folderDevices.add(peer1Share);
            docsFolder.add("devices", folderDevices);

            initialCfg.getAsJsonArray("folders").add(docsFolder);

            JsonArray remoteIgnored = new JsonArray();
            JsonObject ign1 = new JsonObject();
            ign1.addProperty("deviceID", ignored1Id);
            ign1.addProperty("name", "Stray1");
            ign1.addProperty("address", "127.0.0.1:22000");
            ign1.addProperty("time", "2026-01-01T00:00:00Z");
            remoteIgnored.add(ign1);
            initialCfg.add("remoteIgnoredDevices", remoteIgnored);

            instance.putConfigJson(initialCfg);

            LiveHttpTransport transport = new LiveHttpTransport(instance);
            AtomicInteger restartCount = new AtomicInteger();
            AtomicInteger reloadCount = new AtomicInteger();
            ConfigMutationCoordinator coordinator = new ConfigMutationCoordinator(
                    transport,
                    new ConfigMutationCoordinator.Hooks() {
                        @Override
                        public void onMutationSucceeded(boolean restartRequired) {
                            if (restartRequired) {
                                restartCount.incrementAndGet();
                            }
                        }

                        @Override
                        public void onReloadRequested() {
                            reloadCount.incrementAndGet();
                        }

                        @Override
                        public void onMutationFailed(ConfigMutationCoordinator.ErrorType errorType, String message) {
                        }
                    });

            // Edit folder label (preserving non-ASCII Unicode through whole-config & PATCH paths)
            Folder baseDocs = readFolderModel(instance, "docs");
            Folder editDocs = readFolderModel(instance, "docs");
            editDocs.label = "Docs Café Native Edit";
            runSync(cb -> coordinator.updateFolder(baseDocs, editDocs, cb), true);
            assertLiveSeededFieldsPreserved(instance.getConfigJson(), defaultPathDir, versionsDir, peer1Id, peer2Id, introducerId);
            assertEquals("Docs Café Native Edit", findById(instance.getConfigJson().getAsJsonArray("folders"), "id", "docs").get("label").getAsString());

            // Edit versioning keep param -> cleanupIntervalS=1800 & fsPath survive live UnmarshalJSON!
            Folder baseDocsV = readFolderModel(instance, "docs");
            Folder editDocsV = readFolderModel(instance, "docs");
            editDocsV.versioning.params.put("keep", "8");
            runSync(cb -> coordinator.updateFolder(baseDocsV, editDocsV, cb), true);
            assertLiveSeededFieldsPreserved(instance.getConfigJson(), defaultPathDir, versionsDir, peer1Id, peer2Id, introducerId);
            assertEquals("8", findById(instance.getConfigJson().getAsJsonArray("folders"), "id", "docs")
                    .getAsJsonObject("versioning").getAsJsonObject("params").get("keep").getAsString());

            // Toggle folder share (add peer2, then remove peer2) -> peer1 encryptionPassword & introducedBy survive!
            Folder baseShareAdd = readFolderModel(instance, "docs");
            Folder editShareAdd = readFolderModel(instance, "docs");
            editShareAdd.addDevice(peer2Id);
            runSync(cb -> coordinator.updateFolder(baseShareAdd, editShareAdd, cb), true);
            assertLiveSeededFieldsPreserved(instance.getConfigJson(), defaultPathDir, versionsDir, peer1Id, peer2Id, introducerId);

            Folder baseShareRem = readFolderModel(instance, "docs");
            Folder editShareRem = readFolderModel(instance, "docs");
            editShareRem.removeDevice(peer2Id);
            runSync(cb -> coordinator.updateFolder(baseShareRem, editShareRem, cb), true);
            assertLiveSeededFieldsPreserved(instance.getConfigJson(), defaultPathDir, versionsDir, peer1Id, peer2Id, introducerId);

            // Pause device peer1 -> autoAcceptFolders, maxRecvKbps, ignoredFolders survive!
            Device basePeer1 = readDeviceModel(instance, peer1Id);
            Device editPeer1 = readDeviceModel(instance, peer1Id);
            editPeer1.paused = true;
            runSync(cb -> coordinator.editDevice(basePeer1, editPeer1, cb), true);
            assertTrue(findById(instance.getConfigJson().getAsJsonArray("devices"), "deviceID", peer1Id).get("paused").getAsBoolean());
            assertLiveSeededFieldsPreserved(instance.getConfigJson(), defaultPathDir, versionsDir, peer1Id, peer2Id, introducerId);

            // Usage reporting option -> PATCH /rest/config/options
            Options baseOpts = GSON.fromJson(instance.getConfigJson().getAsJsonObject("options"), Options.class);
            runSync(cb -> coordinator.setUsageReporting(baseOpts, 3, true, cb), true);
            assertEquals(1, restartCount.get());
            assertEquals(3, instance.getConfigJson().getAsJsonObject("options").get("urAccepted").getAsInt());
            assertLiveSeededFieldsPreserved(instance.getConfigJson(), defaultPathDir, versionsDir, peer1Id, peer2Id, introducerId);

            // Ignore device + ignore folder + undoIgnoredDevicesAndFolders
            runSync(cb -> coordinator.ignoreDevice(ignored2Id, "Stray2", "127.0.0.1:22001", "2026-06-01T12:00:00Z", cb), true);
            assertEquals(2, instance.getConfigJson().getAsJsonArray("remoteIgnoredDevices").size());
            assertLiveSeededFieldsPreserved(instance.getConfigJson(), defaultPathDir, versionsDir, peer1Id, peer2Id, introducerId);

            runSync(cb -> coordinator.ignoreFolder(peer1Id, "req-folder", "Requested", "2026-06-01T12:05:00Z", cb), true);
            assertEquals(2, findById(instance.getConfigJson().getAsJsonArray("devices"), "deviceID", peer1Id)
                    .getAsJsonArray("ignoredFolders").size());
            assertLiveSeededFieldsPreserved(instance.getConfigJson(), defaultPathDir, versionsDir, peer1Id, peer2Id, introducerId);

            runSync(coordinator::undoIgnoredDevicesAndFolders, true);
            JsonObject afterUndo = instance.getConfigJson();
            assertEquals(0, afterUndo.getAsJsonArray("remoteIgnoredDevices").size());
            assertEquals(0, findById(afterUndo.getAsJsonArray("devices"), "deviceID", peer1Id)
                    .getAsJsonArray("ignoredFolders").size());
            assertLiveSeededFieldsPreserved(afterUndo, defaultPathDir, versionsDir, peer1Id, peer2Id, introducerId);

            // Create from template (with receiveonly + rescanIntervalS=0 + template peer3 + cleanupIntervalS=9876),
            // verify path selection preserves receiveonly & rescanIntervalS=0, empty devices drops peer3,
            // and replacing encrypted peer1 with trusted peer3 in ONE save does NOT leak encryptionPassword!
            JsonObject cfgWithRoDefaults = instance.getConfigJson();
            JsonObject roDef = cfgWithRoDefaults.getAsJsonObject("defaults").getAsJsonObject("folder");
            roDef.addProperty("type", Constants.FOLDER_TYPE_RECEIVE_ONLY);
            roDef.addProperty("rescanIntervalS", 0);
            instance.putConfigJson(cfgWithRoDefaults);

            File swapDir = tmp.newFolder("live-swap-share");
            assertTrue(new File(swapDir, ".stfolder").mkdirs());
            Folder swapFolder = new Folder();
            swapFolder.id = "swap-share";
            swapFolder.label = "Swap Share";
            swapFolder.type = Constants.FOLDER_TYPE_SEND_RECEIVE;
            swapFolder.rescanIntervalS = 3600;
            swapFolder.versioning = new Folder.Versioning();
            Folder liveDefModel = GSON.fromJson(
                    instance.getConfigJson().getAsJsonObject("defaults").getAsJsonObject("folder"),
                    Folder.class);
            FolderActivity.applyDefaultFolderTemplate(swapFolder, liveDefModel);
            assertNotNull(swapFolder.getDevice(peer3Id));
            // User unchecks template peer3, selects writable path, and edits versioning to trashcan(14).
            swapFolder.removeDevice(peer3Id);
            swapFolder.path = swapDir.getAbsolutePath();
            FolderActivity.resolveTypeForPathWritability(swapFolder, true, null);
            swapFolder.versioning = new Folder.Versioning();
            swapFolder.versioning.type = "trashcan";
            swapFolder.versioning.params.put("cleanoutDays", "14");
            // Change server's template rescanIntervalS to 7200 while the form is open to prove
            // the captured 0 is explicitly emitted in POST rather than relying on inheritance.
            JsonObject cfgMutatedDefault = instance.getConfigJson();
            cfgMutatedDefault.getAsJsonObject("defaults").getAsJsonObject("folder")
                    .addProperty("rescanIntervalS", 7200);
            instance.putConfigJson(cfgMutatedDefault);
            runSync(cb -> coordinator.createFolder(swapFolder, cb), true);
            JsonObject createdSwap = findById(instance.getConfigJson().getAsJsonArray("folders"), "id", "swap-share");
            assertNotNull(createdSwap);
            assertEquals(Constants.FOLDER_TYPE_RECEIVE_ONLY, createdSwap.get("type").getAsString());
            assertEquals(0, createdSwap.get("rescanIntervalS").getAsInt());
            assertNull("Unchecked template peer3 must NOT be silently shared on create",
                    findById(createdSwap.getAsJsonArray("devices"), "deviceID", peer3Id));
            assertEquals("trashcan", createdSwap.getAsJsonObject("versioning").get("type").getAsString());
            assertEquals(9876, createdSwap.getAsJsonObject("versioning").get("cleanupIntervalS").getAsInt());
            assertEquals(versionsDir.getAbsolutePath(), createdSwap.getAsJsonObject("versioning").get("fsPath").getAsString());

            // Seed peer1 with an encryptionPassword on swap-share, then remove peer1 & add trusted peer3 in ONE save.
            JsonObject cfgForSwap = instance.getConfigJson();
            JsonObject swapRaw = findById(cfgForSwap.getAsJsonArray("folders"), "id", "swap-share");
            JsonObject encShare = new JsonObject();
            encShare.addProperty("deviceID", peer1Id);
            encShare.addProperty("introducedBy", introducerId);
            encShare.addProperty("encryptionPassword", "do-not-leak-password");
            swapRaw.getAsJsonArray("devices").add(encShare);
            instance.putConfigJson(cfgForSwap);

            Folder baseSwap = readFolderModel(instance, "swap-share");
            Folder editSwap = readFolderModel(instance, "swap-share");
            editSwap.removeDevice(peer1Id);
            editSwap.addDevice(peer3Id);
            runSync(cb -> coordinator.updateFolder(baseSwap, editSwap, cb), true);
            JsonObject afterSwap = findById(instance.getConfigJson().getAsJsonArray("folders"), "id", "swap-share");
            JsonObject peer3SwapShare = findById(afterSwap.getAsJsonArray("devices"), "deviceID", peer3Id);
            assertNotNull(peer3SwapShare);
            assertEquals("", peer3SwapShare.get("encryptionPassword").getAsString());
            assertEquals("", peer3SwapShare.get("introducedBy").getAsString());
            runSync(cb -> coordinator.removeFolder("swap-share", cb), true);

            // Duplicate createFolder and duplicate addDeviceNormalized fail with CONFLICT
            // without overwriting the existing folder or device in live Syncthing v2.1.7!
            Folder dupDocs = new Folder();
            dupDocs.id = "docs";
            dupDocs.label = "Overwrite Docs";
            dupDocs.path = swapDir.getAbsolutePath();
            assertEquals(ConfigMutationCoordinator.ErrorType.CONFLICT,
                    runSyncExpectError(cb -> coordinator.createFolder(dupDocs, cb)));
            JsonObject docsStillIntact = findById(instance.getConfigJson().getAsJsonArray("folders"), "id", "docs");
            assertEquals(docsDir.getAbsolutePath(), docsStillIntact.get("path").getAsString());
            assertNotNull(findById(docsStillIntact.getAsJsonArray("devices"), "deviceID", peer1Id));

            Device dupPeer1 = new Device();
            dupPeer1.deviceID = peer1Id.toLowerCase(Locale.US);
            dupPeer1.name = "Overwrite Peer One";
            AtomicReference<ConfigMutationCoordinator.ErrorType> dupDevErr = new AtomicReference<>();
            coordinator.addDeviceNormalized(dupPeer1, new ConfigMutationCoordinator.DeviceAddCallback() {
                @Override
                public void onDeviceIdNormalized(String normalizedId) {
                }

                @Override
                public void onValidationError(String validationError) {
                }

                @Override
                public void onSuccess() {
                    throw new AssertionError("Duplicate addDeviceNormalized must not succeed");
                }

                @Override
                public void onError(ConfigMutationCoordinator.ErrorType errorType, String message) {
                    dupDevErr.set(errorType);
                }
            });
            assertEquals(ConfigMutationCoordinator.ErrorType.CONFLICT, dupDevErr.get());
            assertEquals("Peer One", findById(instance.getConfigJson().getAsJsonArray("devices"), "deviceID", peer1Id)
                    .get("name").getAsString());

            // Concurrent Web GUI edit to different field survives; same field triggers CONFLICT!
            Folder baseConcurrent = readFolderModel(instance, "docs");
            Folder editConcurrent = readFolderModel(instance, "docs");
            instance.rawPatch("/rest/config/folders/docs", "{\"label\":\"Web Café Concurrent Label\"}");
            editConcurrent.paused = true;
            runSync(cb -> coordinator.updateFolder(baseConcurrent, editConcurrent, cb), true);
            JsonObject afterConcurrent = findById(instance.getConfigJson().getAsJsonArray("folders"), "id", "docs");
            assertEquals("Web Café Concurrent Label", afterConcurrent.get("label").getAsString());
            assertTrue(afterConcurrent.get("paused").getAsBoolean());

            Folder baseConflict = readFolderModel(instance, "docs");
            Folder editConflict = readFolderModel(instance, "docs");
            instance.rawPatch("/rest/config/folders/docs", "{\"label\":\"Web Café Winning Label\"}");
            editConflict.label = "Native Losing Label";
            ConfigMutationCoordinator.ErrorType conflictErr = runSyncExpectError(
                    cb -> coordinator.updateFolder(baseConflict, editConflict, cb));
            assertEquals(ConfigMutationCoordinator.ErrorType.CONFLICT, conflictErr);
            assertEquals("Web Café Winning Label", findById(instance.getConfigJson().getAsJsonArray("folders"), "id", "docs")
                    .get("label").getAsString());
            assertTrue(reloadCount.get() >= 1);

            // Compound GUI + Options save atomicity against live core (and UTF-8 preservation)!
            Config.Gui baseGui = GSON.fromJson(instance.getConfigJson().getAsJsonObject("gui"), Config.Gui.class);
            Config.Gui editGui = GSON.fromJson(instance.getConfigJson().getAsJsonObject("gui"), Config.Gui.class);
            editGui.theme = "dark";
            Options baseOpt2 = GSON.fromJson(instance.getConfigJson().getAsJsonObject("options"), Options.class);
            Options editOpt2 = GSON.fromJson(instance.getConfigJson().getAsJsonObject("options"), Options.class);
            editOpt2.maxRecvKbps = 4096;

            transport.failNextWrite = "HTTP 500: simulated write failure";
            int restartsBeforeFail = restartCount.get();
            ConfigMutationCoordinator.ErrorType err = runSyncExpectError(
                    cb -> coordinator.saveSettings(baseGui, editGui, baseOpt2, editOpt2, true, cb));
            assertEquals(ConfigMutationCoordinator.ErrorType.NETWORK_OR_HTTP, err);
            assertEquals(restartsBeforeFail, restartCount.get());
            JsonObject afterCompoundFail = instance.getConfigJson();
            assertNotEquals("dark", afterCompoundFail.getAsJsonObject("gui").get("theme").getAsString());
            assertEquals(0, afterCompoundFail.getAsJsonObject("options").get("maxRecvKbps").getAsInt());

            // Now succeed compound save atomically!
            runSync(cb -> coordinator.saveSettings(baseGui, editGui, baseOpt2, editOpt2, true, cb), true);
            assertEquals(restartsBeforeFail + 1, restartCount.get());
            // Changing GUI settings restarts Syncthing's HTTPS GUI listener briefly; wait for it to rebind.
            instance.waitUntilReady();
            JsonObject afterCompoundOk = instance.getConfigJson();
            assertEquals("dark", afterCompoundOk.getAsJsonObject("gui").get("theme").getAsString());
            assertEquals(4096, afterCompoundOk.getAsJsonObject("options").get("maxRecvKbps").getAsInt());
            assertEquals("Web Café Winning Label", findById(afterCompoundOk.getAsJsonArray("folders"), "id", "docs")
                    .get("label").getAsString());
            assertLiveSeededFieldsPreserved(afterCompoundOk, defaultPathDir, versionsDir, peer1Id, peer2Id, introducerId);
        }
    }

    @Test
    public void liveImportDifferentIdentityReplacesDisposableIdentityWithFreshIndex() throws Exception {
        String bin = requireLiveBinary();

        File homeA = tmp.newFolder("live-home-a");
        File homeB = tmp.newFolder("live-home-b");
        File exportDir = tmp.newFolder("live-export-b");

        String idA;
        String idB;

        // Boot Home B so Syncthing v2.1.7 generates real Ed25519 cert/key + ECDSA https-cert/https-key + index-v2.
        try (LiveSyncthingInstance instB = LiveSyncthingInstance.createAndStart(bin, homeB, tmp.getRoot())) {
            idB = instB.getMyId();
            ConfigBackupManager.ValidationResult homeBCheck = ConfigBackupManager.validateBackupSet(homeB);
            assertTrue("homeB validation failed: " + homeBCheck.error, homeBCheck.valid);
            assertTrue(ConfigBackupManager.exportConfig(homeB, exportDir));
            assertTrue(ConfigBackupManager.isValidBackupSet(exportDir));
        }

        // Boot Home A (disposable identity), confirm different device ID and existing index-v2, then stop.
        try (LiveSyncthingInstance instA = LiveSyncthingInstance.createAndStart(bin, homeA, tmp.getRoot())) {
            idA = instA.getMyId();
            assertNotEquals(idA, idB);
            assertTrue(new File(homeA, ConfigBackupManager.DATABASE_V2_DIR).isDirectory());
        }

        // Import Home B's backup over stopped Home A: must validate real ECDSA keys and remove Home A's index-v2.
        assertTrue(ConfigBackupManager.importConfig(homeA, exportDir));
        assertFalse(new File(homeA, ConfigBackupManager.DATABASE_V2_DIR).exists());

        // Start Syncthing on Home A with the imported identity and confirm exact Device ID B + fresh index-v2.
        try (LiveSyncthingInstance restarted = LiveSyncthingInstance.startExisting(bin, homeA, tmp.getRoot())) {
            assertEquals(idB, restarted.getMyId());
            assertTrue(new File(homeA, ConfigBackupManager.DATABASE_V2_DIR).isDirectory());
        }
    }

    @Test
    public void liveSameIdentityImportWithFolderBPathChangePreservesFolderADeletionHistory() throws Exception {
        String bin = requireLiveBinary();

        File homeDir = tmp.newFolder("live-same-id-home");
        File exportDir = tmp.newFolder("live-same-id-export");
        File folderADir = tmp.newFolder("live-same-id-folderA");
        File folderBDir1 = tmp.newFolder("live-same-id-folderB-v1");
        File folderBDir2 = tmp.newFolder("live-same-id-folderB-v2");
        assertTrue(new File(folderADir, ".stfolder").mkdirs());
        assertTrue(new File(folderBDir1, ".stfolder").mkdirs());
        assertTrue(new File(folderBDir2, ".stfolder").mkdirs());

        String originalDeviceId;

        try (LiveSyncthingInstance inst = LiveSyncthingInstance.createAndStart(bin, homeDir, tmp.getRoot())) {
            originalDeviceId = inst.getMyId();

            // Add Folder A and Folder B (v1) to running v2.1.7 core.
            JsonObject cfg = inst.getConfigJson();
            cfg.getAsJsonArray("folders").add(makeBasicFolder("folderA", "Folder A", folderADir, originalDeviceId));
            cfg.getAsJsonArray("folders").add(makeBasicFolder("folderB", "Folder B", folderBDir1, originalDeviceId));
            inst.putConfigJson(cfg);

            // Create file in Folder A and wait until Syncthing scans it into SQLite index-v2.
            File trackedFile = new File(folderADir, "deleted-in-a.txt");
            try (FileOutputStream fos = new FileOutputStream(trackedFile)) {
                fos.write("deletion tracking fixture\n".getBytes(StandardCharsets.UTF_8));
            }
            inst.postEmpty("/rest/db/scan?folder=folderA");
            waitForDbFileState(inst, "folderA", "deleted-in-a.txt", false);

            // Delete file in Folder A and wait until Syncthing records deleted=true in SQLite index-v2!
            assertTrue(trackedFile.delete());
            inst.postEmpty("/rest/db/scan?folder=folderA");
            waitForDbFileState(inst, "folderA", "deleted-in-a.txt", true);

            // Export all 5 files while core has recorded the deletion.
            ConfigBackupManager.ValidationResult homeCheck = ConfigBackupManager.validateBackupSet(homeDir);
            assertTrue("homeDir validation failed: " + homeCheck.error, homeCheck.valid);
            assertTrue(ConfigBackupManager.exportConfig(homeDir, exportDir));
            assertTrue(ConfigBackupManager.isValidBackupSet(exportDir));
        }

        // Modify ONLY Folder B's path in the exported config.xml (keeping SAME cert.pem and Folder A unchanged!).
        File exportedConfigXml = new File(exportDir, Constants.CONFIG_FILE);
        String xml = new String(java.nio.file.Files.readAllBytes(exportedConfigXml.toPath()), StandardCharsets.UTF_8);
        assertTrue(xml.contains(folderBDir1.getAbsolutePath()));
        String updatedXml = xml.replace(folderBDir1.getAbsolutePath(), folderBDir2.getAbsolutePath());
        try (FileOutputStream fos = new FileOutputStream(exportedConfigXml)) {
            fos.write(updatedXml.getBytes(StandardCharsets.UTF_8));
        }

        // Import while core is stopped: same-identity restore MUST preserve index-v2!
        assertTrue(ConfigBackupManager.importConfig(homeDir, exportDir));
        assertTrue("index-v2 must survive same-identity import with changed Folder B path",
                new File(homeDir, ConfigBackupManager.DATABASE_V2_DIR).isDirectory());

        // Restart Syncthing v2.1.7 and prove Folder B moved AND Folder A's deletion history SURVIVED in index-v2!
        try (LiveSyncthingInstance restarted = LiveSyncthingInstance.startExisting(bin, homeDir, tmp.getRoot())) {
            assertEquals(originalDeviceId, restarted.getMyId());
            JsonObject folderB = StrictJson.parseObject(restarted.rawGet("/rest/config/folders/folderB"));
            assertNotNull(folderB);
            assertEquals(folderBDir2.getAbsolutePath(), folderB.get("path").getAsString());

            // Query /rest/db/file for deleted-in-a.txt: must return HTTP 200 with local.deleted == true!
            SimpleHttpResponse resp = restarted.rawGetResponse("/rest/db/file?folder=folderA&file=deleted-in-a.txt");
            assertEquals("Folder A deletion record was lost from index-v2 (HTTP " + resp.statusCode() + ": " + resp.body() + ")",
                    200, resp.statusCode());
            JsonObject dbFile = StrictJson.parseObject(resp.body());
            assertNotNull(dbFile);
            assertTrue("Expected local.deleted == true in preserved index-v2",
                    dbFile.getAsJsonObject("local").get("deleted").getAsBoolean());
            assertTrue("Expected global.deleted == true in preserved index-v2",
                    dbFile.getAsJsonObject("global").get("deleted").getAsBoolean());
        }
    }

    // ---- Helpers ----

    private static JsonObject makeBasicFolder(String id, String label, File dir, String localId) {
        JsonObject f = new JsonObject();
        f.addProperty("id", id);
        f.addProperty("label", label);
        f.addProperty("path", dir.getAbsolutePath());
        f.addProperty("type", "sendreceive");
        f.addProperty("fsWatcherEnabled", false);
        f.addProperty("rescanIntervalS", 3600);
        JsonArray devs = new JsonArray();
        JsonObject self = new JsonObject();
        self.addProperty("deviceID", localId);
        devs.add(self);
        f.add("devices", devs);
        return f;
    }

    private static void waitForDbFileState(
            LiveSyncthingInstance inst, String folderId, String fileName, boolean expectedDeleted) throws Exception {
        long deadline = System.currentTimeMillis() + 20_000L;
        String lastDebug = "";
        while (System.currentTimeMillis() < deadline) {
            SimpleHttpResponse resp = inst.rawGetResponse(
                    "/rest/db/file?folder=" + URLEncoder.encode(folderId, "UTF-8")
                            + "&file=" + URLEncoder.encode(fileName, "UTF-8"));
            lastDebug = "HTTP " + resp.statusCode() + " " + resp.body();
            if (resp.statusCode() == 200) {
                JsonObject obj = StrictJson.parseObject(resp.body());
                if (obj != null && obj.has("local") && obj.get("local").isJsonObject()) {
                    JsonObject local = obj.getAsJsonObject("local");
                    boolean deleted = local.has("deleted") && local.get("deleted").getAsBoolean();
                    if (deleted == expectedDeleted) {
                        return;
                    }
                }
            }
            inst.postEmpty("/rest/db/scan?folder=" + URLEncoder.encode(folderId, "UTF-8"));
            Thread.sleep(250L);
        }
        throw new AssertionError("Timed out waiting for " + fileName + " deleted=" + expectedDeleted + "; last=" + lastDebug);
    }

    private static void assertLiveSeededFieldsPreserved(
            JsonObject cfg,
            File defaultPathDir,
            File versionsDir,
            String peer1Id,
            String peer2Id,
            String introducerId) {
        assertEquals(defaultPathDir.getAbsolutePath(),
                cfg.getAsJsonObject("defaults").getAsJsonObject("folder").get("path").getAsString());

        JsonObject docs = findById(cfg.getAsJsonArray("folders"), "id", "docs");
        assertNotNull(docs);
        assertEquals("work-group", docs.get("group").getAsString());
        assertFalse(docs.get("blockIndexing").getAsBoolean());

        JsonObject versioning = docs.getAsJsonObject("versioning");
        assertEquals(1800, versioning.get("cleanupIntervalS").getAsInt());
        assertEquals(versionsDir.getAbsolutePath(), versioning.get("fsPath").getAsString());

        JsonObject peer1Share = findById(docs.getAsJsonArray("devices"), "deviceID", peer1Id);
        assertNotNull(peer1Share);
        assertEquals("enc-secret-123", peer1Share.get("encryptionPassword").getAsString());
        assertEquals(introducerId, peer1Share.get("introducedBy").getAsString());

        JsonObject p1 = findById(cfg.getAsJsonArray("devices"), "deviceID", peer1Id);
        assertNotNull(p1);
        assertTrue(p1.get("autoAcceptFolders").getAsBoolean());
        assertEquals(2048, p1.get("maxRecvKbps").getAsInt());

        JsonObject p2 = findById(cfg.getAsJsonArray("devices"), "deviceID", peer2Id);
        assertNotNull(p2);
        assertTrue(p2.get("untrusted").getAsBoolean());
        assertEquals(512, p2.get("maxRecvKbps").getAsInt());
    }

    private static Folder readFolderModel(LiveSyncthingInstance inst, String id) throws Exception {
        JsonObject f = findById(inst.getConfigJson().getAsJsonArray("folders"), "id", id);
        assertNotNull(f);
        return GSON.fromJson(f, Folder.class);
    }

    private static Device readDeviceModel(LiveSyncthingInstance inst, String id) throws Exception {
        JsonObject d = findById(inst.getConfigJson().getAsJsonArray("devices"), "deviceID", id);
        assertNotNull(d);
        return GSON.fromJson(d, Device.class);
    }

    private static JsonObject findById(JsonArray arr, String key, String id) {
        for (JsonElement el : arr) {
            if (el.isJsonObject() && id.equals(el.getAsJsonObject().get(key).getAsString())) {
                return el.getAsJsonObject();
            }
        }
        return null;
    }

    private interface CallbackInvoker {
        void invoke(ConfigMutationCoordinator.MutationCallback callback);
    }

    private static void runSync(CallbackInvoker invoker, boolean expectSuccess) {
        AtomicBoolean ok = new AtomicBoolean(false);
        AtomicReference<String> err = new AtomicReference<>();
        invoker.invoke(new ConfigMutationCoordinator.MutationCallback() {
            @Override
            public void onSuccess() {
                ok.set(true);
            }

            @Override
            public void onError(ConfigMutationCoordinator.ErrorType errorType, String message) {
                err.set(errorType + ": " + message);
            }
        });
        if (expectSuccess && !ok.get()) {
            throw new AssertionError("Expected mutation success but failed: " + err.get());
        }
    }

    private static ConfigMutationCoordinator.ErrorType runSyncExpectError(CallbackInvoker invoker) {
        AtomicReference<ConfigMutationCoordinator.ErrorType> errorTypeRef = new AtomicReference<>();
        invoker.invoke(new ConfigMutationCoordinator.MutationCallback() {
            @Override
            public void onSuccess() {
                throw new AssertionError("Expected mutation error but succeeded");
            }

            @Override
            public void onError(ConfigMutationCoordinator.ErrorType errorType, String message) {
                errorTypeRef.set(errorType);
            }
        });
        assertNotNull(errorTypeRef.get());
        return errorTypeRef.get();
    }

    private static String generateValidDeviceId(String bin, File dir) throws Exception {
        ProcessBuilder gen = new ProcessBuilder(bin, "generate", "--home", dir.getAbsolutePath(), "--no-port-probing");
        gen.environment().put("STNODEFAULTFOLDER", "1");
        gen.environment().put("HOME", dir.getParent());
        gen.redirectErrorStream(true);
        Process p1 = gen.start();
        String out1 = readAll(p1);
        assertEquals("syncthing generate failed: " + out1, 0, p1.waitFor());

        ProcessBuilder did = new ProcessBuilder(bin, "device-id", "--home", dir.getAbsolutePath());
        did.environment().put("HOME", dir.getParent());
        did.redirectErrorStream(true);
        Process p2 = did.start();
        String out2 = readAll(p2).trim();
        assertEquals("syncthing device-id failed: " + out2, 0, p2.waitFor());
        for (String line : out2.split("\\r?\\n")) {
            String t = line.trim();
            if (t.matches("^([A-Z0-9]{7}-){7}[A-Z0-9]{7}$")) {
                return t;
            }
        }
        throw new AssertionError("Could not parse device ID from output: " + out2);
    }

    private static String readAll(Process p) throws IOException {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                sb.append(line).append('\n');
            }
        }
        return sb.toString();
    }

    /**
     * Synchronous {@link ConfigMutationCoordinator.ConfigTransport} backed by a loopback
     * {@link SSLSocket} HTTP/1.1 client speaking directly to a real running Syncthing v2.1.7 process.
     */
    private static final class LiveHttpTransport implements ConfigMutationCoordinator.ConfigTransport {
        private final LiveSyncthingInstance instance;
        String failNextWrite;

        LiveHttpTransport(LiveSyncthingInstance instance) {
            this.instance = instance;
        }

        private String buildPath(String basePath, List<String> segments) throws Exception {
            if (segments == null || segments.isEmpty()) {
                return basePath;
            }
            StringBuilder sb = new StringBuilder(basePath);
            for (String seg : segments) {
                sb.append('/').append(URLEncoder.encode(seg, "UTF-8").replace("+", "%20"));
            }
            return sb.toString();
        }

        private ConfigMutationCoordinator.Cancellable send(
                String method, String basePath, List<String> segments, String body,
                ConfigMutationCoordinator.ResponseCallback callback) {
            if (!"GET".equals(method) && failNextWrite != null) {
                String err = failNextWrite;
                failNextWrite = null;
                callback.onError(err);
                return ConfigMutationCoordinator.Cancellable.NO_OP;
            }
            try {
                String path = buildPath(basePath, segments);
                SimpleHttpResponse resp = instance.sendRequest(method, path, body);
                if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                    callback.onSuccess(resp.body() != null ? resp.body() : "");
                } else {
                    callback.onError("HTTP " + resp.statusCode() + ": " + resp.body());
                }
            } catch (Exception e) {
                callback.onError(e.toString());
            }
            return ConfigMutationCoordinator.Cancellable.NO_OP;
        }

        @Override
        public ConfigMutationCoordinator.Cancellable get(String basePath, List<String> segments,
                                                         ConfigMutationCoordinator.ResponseCallback cb) {
            return send("GET", basePath, segments, null, cb);
        }

        @Override
        public ConfigMutationCoordinator.Cancellable post(String basePath, List<String> segments, String jsonBody,
                                                          ConfigMutationCoordinator.ResponseCallback cb) {
            return send("POST", basePath, segments, jsonBody, cb);
        }

        @Override
        public ConfigMutationCoordinator.Cancellable put(String basePath, List<String> segments, String jsonBody,
                                                         ConfigMutationCoordinator.ResponseCallback cb) {
            return send("PUT", basePath, segments, jsonBody, cb);
        }

        @Override
        public ConfigMutationCoordinator.Cancellable patch(String basePath, List<String> segments, String jsonBody,
                                                           ConfigMutationCoordinator.ResponseCallback cb) {
            return send("PATCH", basePath, segments, jsonBody, cb);
        }

        @Override
        public ConfigMutationCoordinator.Cancellable delete(String basePath, List<String> segments,
                                                            ConfigMutationCoordinator.ResponseCallback cb) {
            return send("DELETE", basePath, segments, null, cb);
        }

        @Override
        public ConfigMutationCoordinator.Cancellable normalizeDeviceId(
                String rawDeviceId,
                ConfigMutationCoordinator.ResponseCallback cb) {
            try {
                String path = "/rest/svc/deviceid?id=" + URLEncoder.encode(
                        rawDeviceId != null ? rawDeviceId : "", "UTF-8");
                SimpleHttpResponse resp = instance.sendRequest("GET", path, null);
                if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                    cb.onSuccess(resp.body() != null ? resp.body() : "");
                } else {
                    cb.onError("HTTP " + resp.statusCode() + ": " + resp.body());
                }
            } catch (Exception e) {
                cb.onError(e.toString());
            }
            return ConfigMutationCoordinator.Cancellable.NO_OP;
        }
    }

    private static final class SimpleHttpResponse {
        private final int statusCode;
        private final String body;

        SimpleHttpResponse(int statusCode, String body) {
            this.statusCode = statusCode;
            this.body = body;
        }

        int statusCode() {
            return statusCode;
        }

        String body() {
            return body;
        }
    }

    private static final class LiveSyncthingInstance implements AutoCloseable {
        private final File homeDir;
        private final int port;
        private final String baseUrl;
        private final Process process;
        private final SSLSocketFactory sslSocketFactory;
        private final StringBuffer logs = new StringBuffer();

        private LiveSyncthingInstance(
                File homeDir, int port, String baseUrl, Process process, SSLSocketFactory sslSocketFactory) {
            this.homeDir = homeDir;
            this.port = port;
            this.baseUrl = baseUrl;
            this.process = process;
            this.sslSocketFactory = sslSocketFactory;
        }

        static LiveSyncthingInstance createAndStart(String bin, File homeDir, File envHome) throws Exception {
            ProcessBuilder gen = new ProcessBuilder(bin, "generate", "--home", homeDir.getAbsolutePath(), "--no-port-probing");
            gen.environment().put("STNODEFAULTFOLDER", "1");
            gen.environment().put("HOME", envHome.getAbsolutePath());
            gen.redirectErrorStream(true);
            Process gp = gen.start();
            String genOut = readAll(gp);
            assertEquals("syncthing generate failed: " + genOut, 0, gp.waitFor());
            return startExisting(bin, homeDir, envHome);
        }

        static LiveSyncthingInstance startExisting(String bin, File homeDir, File envHome) throws Exception {
            int port = allocateFreeLoopbackPort();
            patchLoopbackConfigXml(new File(homeDir, Constants.CONFIG_FILE), port, API_KEY);

            ProcessBuilder pb = new ProcessBuilder(
                    bin, "serve",
                    "--home", homeDir.getAbsolutePath(),
                    "--no-browser",
                    "--no-restart",
                    "--no-upgrade",
                    "--no-port-probing");
            pb.environment().put("STNODEFAULTFOLDER", "1");
            pb.environment().put("HOME", envHome.getAbsolutePath());
            pb.redirectErrorStream(true);
            Process proc = pb.start();

            SSLSocketFactory socketFactory = createLoopbackTlsSocketFactory();
            String baseUrl = "https://127.0.0.1:" + port;
            LiveSyncthingInstance inst = new LiveSyncthingInstance(homeDir, port, baseUrl, proc, socketFactory);

            Thread logDrainer = new Thread(() -> {
                try (BufferedReader br = new BufferedReader(
                        new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        inst.logs.append(line).append('\n');
                    }
                } catch (IOException ignored) {
                }
            }, "syncthing-live-log");
            logDrainer.setDaemon(true);
            logDrainer.start();

            inst.waitUntilReady();
            return inst;
        }

        private void waitUntilReady() throws Exception {
            long deadline = System.currentTimeMillis() + 30_000L;
            Exception lastErr = null;
            while (System.currentTimeMillis() < deadline) {
                if (!process.isAlive()) {
                    throw new AssertionError("Syncthing exited early (code=" + process.exitValue()
                            + "). Logs:\n" + logs);
                }
                try {
                    SimpleHttpResponse resp = rawGetResponse("/rest/system/status");
                    if (resp.statusCode() == 200
                            && new File(homeDir, Constants.HTTPS_CERT_FILE).length() > 0
                            && new File(homeDir, Constants.HTTPS_KEY_FILE).length() > 0) {
                        return;
                    }
                } catch (Exception e) {
                    lastErr = e;
                }
                Thread.sleep(200L);
            }
            throw new AssertionError("Syncthing did not become ready at " + baseUrl
                    + "; lastErr=" + lastErr + "\nLogs:\n" + logs);
        }

        String getMyId() throws Exception {
            JsonObject status = StrictJson.parseObject(rawGet("/rest/system/status"));
            assertNotNull(status);
            return status.get("myID").getAsString();
        }

        JsonObject getConfigJson() throws Exception {
            JsonObject cfg = StrictJson.parseObject(rawGet("/rest/config"));
            assertNotNull(cfg);
            return cfg;
        }

        void putConfigJson(JsonObject cfg) throws Exception {
            SimpleHttpResponse resp = sendRequest("PUT", "/rest/config", cfg.toString());
            assertEquals("PUT /rest/config failed: " + resp.body(), 200, resp.statusCode());
        }

        void rawPatch(String path, String jsonBody) throws Exception {
            SimpleHttpResponse resp = sendRequest("PATCH", path, jsonBody);
            assertEquals("PATCH " + path + " failed: " + resp.body(), 200, resp.statusCode());
        }

        void postEmpty(String path) throws Exception {
            SimpleHttpResponse resp = sendRequest("POST", path, "");
            assertEquals("POST " + path + " failed: " + resp.body(), 200, resp.statusCode());
        }

        String rawGet(String path) throws Exception {
            SimpleHttpResponse resp = rawGetResponse(path);
            assertEquals("GET " + path + " failed: " + resp.body(), 200, resp.statusCode());
            return resp.body();
        }

        SimpleHttpResponse rawGetResponse(String path) throws Exception {
            return sendRequest("GET", path, null);
        }

        SimpleHttpResponse sendRequest(String method, String path, String body) throws Exception {
            byte[] bodyBytes = body != null ? body.getBytes(StandardCharsets.UTF_8) : null;
            try (SSLSocket socket = (SSLSocket) sslSocketFactory.createSocket()) {
                socket.connect(new InetSocketAddress("127.0.0.1", port), 5000);
                socket.setSoTimeout(15000);
                socket.startHandshake();

                StringBuilder req = new StringBuilder();
                req.append(method).append(' ').append(path).append(" HTTP/1.1\r\n");
                req.append("Host: 127.0.0.1:").append(port).append("\r\n");
                req.append("X-API-Key: ").append(API_KEY).append("\r\n");
                req.append("Connection: close\r\n");
                if (bodyBytes != null) {
                    req.append("Content-Type: application/json; charset=utf-8\r\n");
                    req.append("Content-Length: ").append(bodyBytes.length).append("\r\n");
                }
                req.append("\r\n");

                OutputStream out = socket.getOutputStream();
                out.write(req.toString().getBytes(StandardCharsets.US_ASCII));
                if (bodyBytes != null && bodyBytes.length > 0) {
                    out.write(bodyBytes);
                }
                out.flush();

                BufferedInputStream in = new BufferedInputStream(socket.getInputStream());
                String statusLine = readAsciiLine(in);
                if (statusLine == null) {
                    throw new IOException("Empty HTTP response for " + method + " " + path);
                }
                String[] parts = statusLine.split(" ");
                int statusCode = Integer.parseInt(parts[1]);

                boolean chunked = false;
                int contentLength = -1;
                Map<String, String> responseHeaders = new HashMap<>();
                String line;
                while ((line = readAsciiLine(in)) != null && !line.isEmpty()) {
                    int colon = line.indexOf(':');
                    if (colon > 0) {
                        String rawName = line.substring(0, colon).trim();
                        String name = rawName.toLowerCase(Locale.US);
                        String value = line.substring(colon + 1).trim();
                        responseHeaders.put(rawName, value);
                        if ("transfer-encoding".equals(name)
                                && value.toLowerCase(Locale.US).contains("chunked")) {
                            chunked = true;
                        } else if ("content-length".equals(name)) {
                            contentLength = Integer.parseInt(value);
                        }
                    }
                }

                byte[] responseBytes;
                if (chunked) {
                    responseBytes = readChunkedBody(in);
                } else if (contentLength >= 0) {
                    responseBytes = readExactBytes(in, contentLength);
                } else {
                    responseBytes = readAllBytes(in);
                }
                return new SimpleHttpResponse(
                        statusCode, ApiRequest.decodeResponseBody(responseBytes, responseHeaders));
            }
        }

        private static String readAsciiLine(InputStream in) throws IOException {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            int prev = -1;
            int b;
            while ((b = in.read()) != -1) {
                if (b == '\n') {
                    byte[] arr = baos.toByteArray();
                    int len = (prev == '\r' && arr.length > 0) ? arr.length - 1 : arr.length;
                    return new String(arr, 0, len, StandardCharsets.ISO_8859_1);
                }
                baos.write(b);
                prev = b;
            }
            if (baos.size() == 0) {
                return null;
            }
            return new String(baos.toByteArray(), StandardCharsets.ISO_8859_1);
        }

        private static byte[] readExactBytes(InputStream in, int length) throws IOException {
            byte[] buf = new byte[length];
            int offset = 0;
            while (offset < length) {
                int r = in.read(buf, offset, length - offset);
                if (r == -1) {
                    break;
                }
                offset += r;
            }
            if (offset == length) {
                return buf;
            }
            byte[] truncated = new byte[offset];
            System.arraycopy(buf, 0, truncated, 0, offset);
            return truncated;
        }

        private static byte[] readAllBytes(InputStream in) throws IOException {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int r;
            while ((r = in.read(buf)) != -1) {
                baos.write(buf, 0, r);
            }
            return baos.toByteArray();
        }

        private static byte[] readChunkedBody(InputStream in) throws IOException {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            while (true) {
                String sizeLine = readAsciiLine(in);
                if (sizeLine == null) {
                    break;
                }
                int semi = sizeLine.indexOf(';');
                String hex = (semi >= 0 ? sizeLine.substring(0, semi) : sizeLine).trim();
                if (hex.isEmpty()) {
                    continue;
                }
                int chunkSize = Integer.parseInt(hex, 16);
                if (chunkSize == 0) {
                    // Drain optional trailer lines
                    while (true) {
                        String trailer = readAsciiLine(in);
                        if (trailer == null || trailer.isEmpty()) {
                            break;
                        }
                    }
                    break;
                }
                byte[] chunk = readExactBytes(in, chunkSize);
                baos.write(chunk);
                // Consume trailing CRLF
                readAsciiLine(in);
            }
            return baos.toByteArray();
        }

        @Override
        public void close() {
            if (process.isAlive()) {
                try {
                    sendRequest("POST", "/rest/system/shutdown", "");
                } catch (Exception ignored) {
                }
                try {
                    if (!process.waitFor(15, TimeUnit.SECONDS)) {
                        process.destroyForcibly();
                        process.waitFor(5, TimeUnit.SECONDS);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    process.destroyForcibly();
                }
            }
        }
    }

    private static int allocateFreeLoopbackPort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            return socket.getLocalPort();
        }
    }

    private static void patchLoopbackConfigXml(File configXml, int port, String apiKey) throws Exception {
        Document doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(configXml);
        Element root = doc.getDocumentElement();

        Element gui = directChild(root, "gui");
        assertNotNull(gui);
        gui.setAttribute("enabled", "true");
        gui.setAttribute("tls", "true");
        setDirectText(doc, gui, "address", "127.0.0.1:" + port);
        setDirectText(doc, gui, "apikey", apiKey);

        Element options = directChild(root, "options");
        assertNotNull(options);
        setDirectText(doc, options, "globalAnnounceEnabled", "false");
        setDirectText(doc, options, "localAnnounceEnabled", "false");
        setDirectText(doc, options, "relaysEnabled", "false");
        setDirectText(doc, options, "natEnabled", "false");
        setDirectText(doc, options, "urAccepted", "-1");
        setDirectText(doc, options, "listenAddress", "tcp://127.0.0.1:0");

        TransformerFactory.newInstance().newTransformer()
                .transform(new DOMSource(doc), new StreamResult(configXml));
    }

    private static Element directChild(Element parent, String tag) {
        NodeList list = parent.getChildNodes();
        for (int i = 0; i < list.getLength(); i++) {
            Node n = list.item(i);
            if (n.getNodeType() == Node.ELEMENT_NODE && tag.equals(n.getNodeName())) {
                return (Element) n;
            }
        }
        return null;
    }

    private static void setDirectText(Document doc, Element parent, String tag, String text) {
        Element el = directChild(parent, tag);
        if (el == null) {
            el = doc.createElement(tag);
            parent.appendChild(el);
        }
        el.setTextContent(text);
    }

    private static SSLSocketFactory createLoopbackTlsSocketFactory() throws Exception {
        TrustManager loopbackTrustManager = new X509TrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType) {
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType) {
            }

            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
        };
        SSLContext sslContext = SSLContext.getInstance("TLS");
        sslContext.init(null, new TrustManager[]{loopbackTrustManager}, new SecureRandom());
        return sslContext.getSocketFactory();
    }
}
