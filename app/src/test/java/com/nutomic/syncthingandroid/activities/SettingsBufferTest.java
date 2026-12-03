package com.nutomic.syncthingandroid.activities;

import com.nutomic.syncthingandroid.model.Config;
import com.nutomic.syncthingandroid.model.Device;
import com.nutomic.syncthingandroid.model.Options;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Pure-JVM tests verifying {@link SettingsActivity.SettingsBuffer} preserves dirty edits and
 * original baselines across {@code ACTIVE} refreshes, and retains the displayed local-device
 * baseline so concurrent external renames surface as conflicts.
 */
public class SettingsBufferTest {

    private static Options makeOptions(int maxRecvKbps, int maxSendKbps, boolean natEnabled) {
        Options o = new Options();
        o.listenAddresses = new String[]{"default"};
        o.globalAnnounceServers = new String[]{"default"};
        o.maxRecvKbps = maxRecvKbps;
        o.maxSendKbps = maxSendKbps;
        o.natEnabled = natEnabled;
        o.localAnnounceEnabled = true;
        o.globalAnnounceEnabled = true;
        o.relaysEnabled = true;
        o.urAccepted = -1;
        return o;
    }

    private static Config.Gui makeGui(String address) {
        Config.Gui g = new Config().new Gui();
        g.address = address;
        return g;
    }

    private static Device makeDevice(String id, String name) {
        Device d = new Device();
        d.deviceID = id;
        d.name = name;
        return d;
    }

    @Test
    public void refreshAfterLocalDeviceRenamePreservesUnsavedBandwidthEditAndBaseline() {
        SettingsActivity.SettingsBuffer buffer = new SettingsActivity.SettingsBuffer();
        buffer.applyRefresh(
                makeOptions(0, 0, true),
                makeGui("127.0.0.1:8384"),
                makeDevice("LOCAL-ID", "Original Phone"),
                null);

        // User edits bandwidth limit (unsaved until onStop).
        buffer.editedOptions.maxRecvKbps = 500;
        buffer.markDirty("maxRecvKbps");

        // User renames local device; its acknowledgement triggers a fresh ACTIVE cache notification
        // where maxRecvKbps is still 0 and another field (maxSendKbps) changed externally to 250.
        Device renameBaseline = buffer.captureDeviceRenameBaseline(null);
        assertNotNull(renameBaseline);
        assertEquals("Original Phone", renameBaseline.name);
        buffer.onLocalDeviceRenameSucceeded(makeDevice("LOCAL-ID", "Renamed Phone"));

        buffer.applyRefresh(
                makeOptions(0, 250, false),
                makeGui("127.0.0.1:8384"),
                makeDevice("LOCAL-ID", "Renamed Phone"),
                null);

        // Dirty maxRecvKbps keeps BOTH its unsaved edit (500) and original baseline (0)!
        assertTrue(buffer.hasDirtyConfig());
        assertEquals(500, buffer.editedOptions.maxRecvKbps);
        assertEquals(0, buffer.baselineOptions.maxRecvKbps);

        // Clean fields refreshed together so they produce zero false diff.
        assertEquals(250, buffer.editedOptions.maxSendKbps);
        assertEquals(250, buffer.baselineOptions.maxSendKbps);
        assertFalse(buffer.editedOptions.natEnabled);
        assertFalse(buffer.baselineOptions.natEnabled);

        // Second rename in same session advances baseline to "Renamed Phone".
        assertEquals("Renamed Phone", buffer.captureDeviceRenameBaseline(null).name);
    }

    @Test
    public void backgroundCacheRefreshDoesNotMaskConcurrentExternalDeviceRename() {
        SettingsActivity.SettingsBuffer buffer = new SettingsActivity.SettingsBuffer();
        buffer.applyRefresh(
                makeOptions(0, 0, true),
                makeGui("127.0.0.1:8384"),
                makeDevice("LOCAL-ID", "Displayed Name"),
                null);

        // Web GUI renames the local device externally and a cache refresh arrives while Settings is open.
        buffer.applyRefresh(
                makeOptions(0, 0, true),
                makeGui("127.0.0.1:8384"),
                makeDevice("LOCAL-ID", "Web GUI Name"),
                null);

        // Baseline must still reflect "Displayed Name" so editDevice detects CONFLICT against "Web GUI Name"!
        Device baseline = buffer.captureDeviceRenameBaseline(makeDevice("LOCAL-ID", "Web GUI Name"));
        assertEquals("Displayed Name", baseline.name);
    }

    @Test
    public void openEditDialogKeyProtectsBaselineFromConcurrentRefresh() {
        SettingsActivity.SettingsBuffer buffer = new SettingsActivity.SettingsBuffer();
        buffer.applyRefresh(
                makeOptions(100, 200, true),
                makeGui("127.0.0.1:8384"),
                makeDevice("LOCAL-ID", "Phone"),
                null);

        // User has the maxSendKbps dialog open while an external refresh changes maxSendKbps to 999.
        buffer.applyRefresh(
                makeOptions(100, 999, true),
                makeGui("127.0.0.1:8384"),
                makeDevice("LOCAL-ID", "Phone"),
                "maxSendKbps");

        assertEquals(200, buffer.baselineOptions.maxSendKbps);
        assertEquals(200, buffer.editedOptions.maxSendKbps);
    }

    @Test
    public void deviceNameConflictRefreshesBaselineWhenAsyncReloadCompletesSoRetrySucceeds() {
        SettingsActivity.SettingsBuffer buffer = new SettingsActivity.SettingsBuffer();
        assertTrue(buffer.applyRefresh(
                makeOptions(0, 0, true),
                makeGui("127.0.0.1:8384"),
                makeDevice("LOCAL-ID", "Original Name"),
                null));

        // Attempt 1 fails with CONFLICT while async GET /rest/config is still pending (cache still has "Original Name").
        Device attemptedBaseline = buffer.captureDeviceRenameBaseline(null);
        assertEquals("Original Name", attemptedBaseline.name);
        boolean updatedImmediately = buffer.onLocalDeviceRenameFailed(
                attemptedBaseline, makeDevice("LOCAL-ID", "Original Name"));
        assertFalse(updatedImmediately);

        // Async reload finishes and delivers ACTIVE refresh with the server's concurrent rename ("Web Name").
        boolean updatedOnReload = buffer.applyRefresh(
                makeOptions(0, 0, true),
                makeGui("127.0.0.1:8384"),
                makeDevice("LOCAL-ID", "Web Name"),
                null);
        assertTrue(updatedOnReload);

        // Second rename attempt now captures "Web Name" as its baseline (no longer stuck on stale "Original Name")!
        assertEquals("Web Name", buffer.captureDeviceRenameBaseline(null).name);

        // Subsequent unrelated background refresh once again preserves the displayed baseline.
        assertFalse(buffer.applyRefresh(
                makeOptions(0, 0, true),
                makeGui("127.0.0.1:8384"),
                makeDevice("LOCAL-ID", "Another External Name"),
                null));
        assertEquals("Web Name", buffer.captureDeviceRenameBaseline(null).name);
    }

    @Test
    public void deviceNameConflictAppliesImmediatelyIfReloadAlreadyCompletedBeforeErrorCallback() {
        SettingsActivity.SettingsBuffer buffer = new SettingsActivity.SettingsBuffer();
        buffer.applyRefresh(
                makeOptions(0, 0, true),
                makeGui("127.0.0.1:8384"),
                makeDevice("LOCAL-ID", "Original Name"),
                null);

        Device attemptedBaseline = buffer.captureDeviceRenameBaseline(null);
        boolean updatedImmediately = buffer.onLocalDeviceRenameFailed(
                attemptedBaseline, makeDevice("LOCAL-ID", "Web Name"));
        assertTrue(updatedImmediately);
        assertEquals("Web Name", buffer.captureDeviceRenameBaseline(null).name);
    }
}
