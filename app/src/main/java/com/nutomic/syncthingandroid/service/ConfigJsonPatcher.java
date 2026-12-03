package com.nutomic.syncthingandroid.service;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.nutomic.syncthingandroid.model.Config;
import com.nutomic.syncthingandroid.model.Device;
import com.nutomic.syncthingandroid.model.Folder;
import com.nutomic.syncthingandroid.model.Options;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Pure-JVM lossless JSON diffing, observable conflict detection, and raw-tree patching for
 * Syncthing v2 {@code /rest/config} endpoints.
 *
 * <p>Every mutation compares the user's edited Android model against the baseline model loaded when
 * the edit began, verifies that no edited field was concurrently modified on the server (aborting
 * with {@link ConflictException} if so), and builds either a minimal per-resource PATCH payload or
 * an ID-keyed raw {@link JsonObject} merge so unknown v2 fields, defaults, nested share metadata,
 * and concurrent edits to unrelated fields are never clobbered.
 */
final class ConfigJsonPatcher {

    static final class ConflictException extends Exception {
        final String fieldName;

        ConflictException(String fieldName, String message) {
            super(message);
            this.fieldName = fieldName;
        }
    }

    private ConfigJsonPatcher() {
    }

    /**
     * Computes a minimal PATCH object for {@code PATCH /rest/config/folders/<id>}, preserving
     * untouched fields, unknown v2 fields, nested versioning metadata ({@code cleanupIntervalS},
     * {@code fsPath}, {@code fsType}, etc.), peer share metadata ({@code encryptionPassword},
     * {@code introducedBy}, unknown keys), and concurrent server edits to unrelated fields/peers.
     */
    static JsonObject buildFolderPatch(
            Folder baseline,
            Folder edited,
            JsonObject freshServerFolder) throws ConflictException {
        if (baseline == null || edited == null || freshServerFolder == null) {
            throw new IllegalArgumentException("baseline, edited, and freshServerFolder must be non-null");
        }
        JsonObject patch = new JsonObject();

        diffStringField(patch, freshServerFolder, "label", baseline.label, edited.label);
        diffStringField(patch, freshServerFolder, "filesystemType", baseline.filesystemType, edited.filesystemType);
        diffStringField(patch, freshServerFolder, "path", baseline.path, edited.path);
        diffStringField(patch, freshServerFolder, "type", baseline.type, edited.type);
        diffBooleanField(patch, freshServerFolder, "fsWatcherEnabled", baseline.fsWatcherEnabled, edited.fsWatcherEnabled);
        diffDoubleField(patch, freshServerFolder, "fsWatcherDelayS", baseline.fsWatcherDelayS, edited.fsWatcherDelayS);
        diffIntField(patch, freshServerFolder, "rescanIntervalS", baseline.rescanIntervalS, edited.rescanIntervalS);
        diffBooleanField(patch, freshServerFolder, "autoNormalize", baseline.autoNormalize, edited.autoNormalize);
        diffIntField(patch, freshServerFolder, "copiers", baseline.copiers, edited.copiers);
        diffIntField(patch, freshServerFolder, "pullerMaxPendingKiB", baseline.pullerMaxPendingKiB, edited.pullerMaxPendingKiB);
        diffIntField(patch, freshServerFolder, "hashers", baseline.hashers, edited.hashers);
        diffStringField(patch, freshServerFolder, "order", baseline.order, edited.order);
        diffBooleanField(patch, freshServerFolder, "ignoreDelete", baseline.ignoreDelete, edited.ignoreDelete);
        diffIntField(patch, freshServerFolder, "scanProgressIntervalS", baseline.scanProgressIntervalS, edited.scanProgressIntervalS);
        diffIntField(patch, freshServerFolder, "pullerPauseS", baseline.pullerPauseS, edited.pullerPauseS);
        diffIntField(patch, freshServerFolder, "maxConflicts", baseline.maxConflicts, edited.maxConflicts);
        diffBooleanField(patch, freshServerFolder, "disableSparseFiles", baseline.disableSparseFiles, edited.disableSparseFiles);
        diffBooleanField(patch, freshServerFolder, "disableTempIndexes", baseline.disableTempIndexes, edited.disableTempIndexes);
        diffBooleanField(patch, freshServerFolder, "paused", baseline.paused, edited.paused);
        diffBooleanField(patch, freshServerFolder, "useLargeBlocks", baseline.useLargeBlocks, edited.useLargeBlocks);
        diffIntField(patch, freshServerFolder, "weakHashThresholdPct", baseline.weakHashThresholdPct, edited.weakHashThresholdPct);
        diffStringField(patch, freshServerFolder, "markerName", baseline.markerName, edited.markerName);
        diffStringField(patch, freshServerFolder, "invalid", baseline.invalid, edited.invalid);

        diffMinDiskFree(patch, freshServerFolder, baseline.minDiskFree, edited.minDiskFree);
        diffFolderVersioning(patch, freshServerFolder, baseline.versioning, edited.versioning);
        diffFolderDevices(patch, freshServerFolder, baseline.getDevices(), edited.getDevices());

        return patch;
    }

    /**
     * Builds the explicit JSON body for {@code POST /rest/config/folders} so unspecified fields
     * inherit Syncthing core's {@code defaults.folder}, while:
     * <ul>
     *   <li>always emitting an explicit {@code devices} array (even when empty) so unchecked
     *       peers from {@code defaults.folder.devices} are never silently shared;</li>
     *   <li>preserving nested {@code defaults.folder.versioning} fields (such as
     *       {@code cleanupIntervalS}, {@code fsPath}, and {@code fsType}) when versioning is set
     *       or left at the template default;</li>
     *   <li>explicitly initializing {@code introducedBy} and {@code encryptionPassword} on every
     *       new share entry so Go slice decoding cannot inherit stale values.</li>
     * </ul>
     */
    static JsonObject buildCreateFolderPayload(Folder folder) {
        return buildCreateFolderPayload(folder, null);
    }

    static JsonObject buildCreateFolderPayload(Folder folder, JsonObject defaultsFolder) {
        if (folder == null) {
            throw new IllegalArgumentException("folder must be non-null");
        }
        JsonObject payload = new JsonObject();
        if (folder.id != null) {
            payload.addProperty("id", folder.id);
        }
        if (folder.label != null) {
            payload.addProperty("label", folder.label);
        }
        if (folder.path != null) {
            payload.addProperty("path", folder.path);
        }
        if (folder.type != null && !folder.type.isEmpty()) {
            payload.addProperty("type", folder.type);
        }
        payload.addProperty("fsWatcherEnabled", folder.fsWatcherEnabled);
        payload.addProperty("fsWatcherDelayS", folder.fsWatcherDelayS);
        if (folder.rescanIntervalS >= 0) {
            payload.addProperty("rescanIntervalS", folder.rescanIntervalS);
        }
        payload.addProperty("ignorePerms", folder.ignorePerms);
        payload.addProperty("paused", folder.paused);
        if (folder.order != null && !folder.order.isEmpty()) {
            payload.addProperty("order", folder.order);
        }
        if (folder.versioning != null && folder.versioning.type != null) {
            JsonObject defaultVersioning = defaultsFolder != null
                    ? getObjectOrEmpty(defaultsFolder, "versioning")
                    : new JsonObject();
            JsonObject versioningObj = defaultVersioning.deepCopy();
            versioningObj.addProperty("type", folder.versioning.type);
            versioningObj.add("params", mapToJsonObject(folder.versioning.params));
            payload.add("versioning", versioningObj);
        }
        // Always emit explicit devices array (even empty []) so unchecked peers in
        // defaults.folder.devices are never silently inherited on creation.
        Map<String, JsonObject> defaultDevicesById = new HashMap<>();
        if (defaultsFolder != null) {
            for (JsonElement el : getArrayOrEmpty(defaultsFolder, "devices")) {
                if (el != null && el.isJsonObject()) {
                    JsonObject obj = el.getAsJsonObject();
                    String id = getStringOrEmpty(obj, "deviceID");
                    if (!id.isEmpty()) {
                        defaultDevicesById.put(id, obj);
                    }
                }
            }
        }
        JsonArray arr = new JsonArray();
        List<Folder.Device> devices = folder.getDevices();
        if (devices != null) {
            Set<String> seen = new HashSet<>();
            for (Folder.Device d : devices) {
                if (d == null || d.deviceID == null || d.deviceID.isEmpty() || !seen.add(d.deviceID)) {
                    continue;
                }
                JsonObject devObj;
                if (d.introducedBy == null && d.encryptionPassword == null
                        && defaultDevicesById.containsKey(d.deviceID)) {
                    devObj = defaultDevicesById.get(d.deviceID).deepCopy();
                    devObj.addProperty("deviceID", d.deviceID);
                    if (!devObj.has("introducedBy")) {
                        devObj.addProperty("introducedBy", "");
                    }
                    if (!devObj.has("encryptionPassword")) {
                        devObj.addProperty("encryptionPassword", "");
                    }
                } else {
                    devObj = new JsonObject();
                    devObj.addProperty("deviceID", d.deviceID);
                    devObj.addProperty("introducedBy", d.introducedBy != null ? d.introducedBy : "");
                    devObj.addProperty("encryptionPassword", d.encryptionPassword != null ? d.encryptionPassword : "");
                }
                arr.add(devObj);
            }
        }
        payload.add("devices", arr);
        return payload;
    }

    /**
     * Computes a minimal PATCH object for {@code PATCH /rest/config/devices/<id>}, preserving
     * {@code autoAcceptFolders}, {@code untrusted}, bandwidth limits, {@code ignoredFolders},
     * unknown v2 fields, and concurrent edits to unrelated device fields.
     */
    static JsonObject buildDevicePatch(
            Device baseline,
            Device edited,
            JsonObject freshServerDevice) throws ConflictException {
        if (baseline == null || edited == null || freshServerDevice == null) {
            throw new IllegalArgumentException("baseline, edited, and freshServerDevice must be non-null");
        }
        JsonObject patch = new JsonObject();

        diffStringField(patch, freshServerDevice, "name", baseline.name, edited.name);
        diffStringListField(patch, freshServerDevice, "addresses", baseline.addresses, edited.addresses);
        diffStringField(patch, freshServerDevice, "compression", baseline.compression, edited.compression);
        diffStringField(patch, freshServerDevice, "certName", baseline.certName, edited.certName);
        diffBooleanField(patch, freshServerDevice, "introducer", baseline.introducer, edited.introducer);
        diffBooleanField(patch, freshServerDevice, "paused", baseline.paused, edited.paused);

        return patch;
    }

    /**
     * Builds the explicit JSON body for {@code POST /rest/config/devices} using the normalized
     * device ID so unspecified fields inherit Syncthing core's {@code defaults.device}.
     */
    static JsonObject buildCreateDevicePayload(Device device, String normalizedDeviceId) {
        if (device == null || normalizedDeviceId == null || normalizedDeviceId.isEmpty()) {
            throw new IllegalArgumentException("device and normalizedDeviceId must be non-null");
        }
        JsonObject payload = new JsonObject();
        payload.addProperty("deviceID", normalizedDeviceId);
        if (device.name != null) {
            payload.addProperty("name", device.name);
        }
        if (device.addresses != null && !device.addresses.isEmpty()) {
            payload.add("addresses", stringListToJsonArray(device.addresses));
        }
        if (device.compression != null && !device.compression.isEmpty()) {
            payload.addProperty("compression", device.compression);
        }
        if (device.certName != null && !device.certName.isEmpty()) {
            payload.addProperty("certName", device.certName);
        }
        payload.addProperty("introducer", device.introducer);
        payload.addProperty("paused", device.paused);
        return payload;
    }

    /**
     * Builds a PATCH object containing ONLY {@code {"ignoredFolders": [...]}} for
     * {@code PATCH /rest/config/devices/<id>}, preserving all existing entries (and any unknown
     * properties on them) and deduplicating by {@code id}. Returns {@code null} if {@code folderId}
     * is already ignored on the fresh server device.
     */
    static JsonObject buildIgnoreFolderPatch(
            JsonObject freshServerDevice,
            String folderId,
            String folderLabel,
            String timestamp) {
        if (freshServerDevice == null || folderId == null || folderId.isEmpty()) {
            throw new IllegalArgumentException("freshServerDevice and folderId must be non-null");
        }
        JsonArray updated = new JsonArray();
        JsonElement existingEl = freshServerDevice.get("ignoredFolders");
        if (existingEl != null && existingEl.isJsonArray()) {
            for (JsonElement item : existingEl.getAsJsonArray()) {
                if (item != null && item.isJsonObject()) {
                    String existingId = getStringOrEmpty(item.getAsJsonObject(), "id");
                    if (folderId.equals(existingId)) {
                        return null;
                    }
                    updated.add(item.deepCopy());
                }
            }
        }
        JsonObject added = new JsonObject();
        added.addProperty("time", timestamp != null ? timestamp : "");
        added.addProperty("id", folderId);
        added.addProperty("label", folderLabel != null ? folderLabel : "");
        updated.add(added);

        JsonObject patch = new JsonObject();
        patch.add("ignoredFolders", updated);
        return patch;
    }

    /**
     * Returns {@code true} if any field on {@link Options} changed between {@code baseline} and
     * {@code edited}.
     */
    static boolean hasOptionsChanges(Options baseline, Options edited) {
        if (baseline == null || edited == null) {
            return false;
        }
        return !stringArraysEqual(baseline.listenAddresses, edited.listenAddresses)
                || !stringArraysEqual(baseline.globalAnnounceServers, edited.globalAnnounceServers)
                || baseline.globalAnnounceEnabled != edited.globalAnnounceEnabled
                || baseline.localAnnounceEnabled != edited.localAnnounceEnabled
                || baseline.localAnnouncePort != edited.localAnnouncePort
                || !normStr(baseline.localAnnounceMCAddr).equals(normStr(edited.localAnnounceMCAddr))
                || baseline.maxSendKbps != edited.maxSendKbps
                || baseline.maxRecvKbps != edited.maxRecvKbps
                || baseline.reconnectionIntervalS != edited.reconnectionIntervalS
                || baseline.relaysEnabled != edited.relaysEnabled
                || baseline.relayReconnectIntervalM != edited.relayReconnectIntervalM
                || baseline.startBrowser != edited.startBrowser
                || baseline.natEnabled != edited.natEnabled
                || baseline.natLeaseMinutes != edited.natLeaseMinutes
                || baseline.natRenewalMinutes != edited.natRenewalMinutes
                || baseline.natTimeoutSeconds != edited.natTimeoutSeconds
                || baseline.urAccepted != edited.urAccepted
                || !normStr(baseline.urUniqueId).equals(normStr(edited.urUniqueId))
                || !normStr(baseline.urURL).equals(normStr(edited.urURL))
                || baseline.urPostInsecurely != edited.urPostInsecurely
                || baseline.urInitialDelayS != edited.urInitialDelayS
                || baseline.autoUpgradeIntervalH != edited.autoUpgradeIntervalH
                || baseline.keepTemporariesH != edited.keepTemporariesH
                || baseline.cacheIgnoredFiles != edited.cacheIgnoredFiles
                || baseline.progressUpdateIntervalS != edited.progressUpdateIntervalS
                || baseline.symlinksEnabled != edited.symlinksEnabled
                || baseline.limitBandwidthInLan != edited.limitBandwidthInLan
                || baseline.minHomeDiskFreePct != edited.minHomeDiskFreePct
                || !normStr(baseline.releasesURL).equals(normStr(edited.releasesURL))
                || !stringArraysEqual(baseline.alwaysLocalNets, edited.alwaysLocalNets)
                || baseline.overwriteRemoteDeviceNamesOnConnect != edited.overwriteRemoteDeviceNamesOnConnect
                || baseline.tempIndexMinBlocks != edited.tempIndexMinBlocks;
    }

    /**
     * Computes a minimal PATCH object for {@code PATCH /rest/config/options} (or to merge onto the
     * {@code options} object inside an atomic {@code PUT /rest/config}).
     */
    static JsonObject buildOptionsPatch(
            Options baseline,
            Options edited,
            JsonObject freshServerOptions) throws ConflictException {
        if (baseline == null || edited == null || freshServerOptions == null) {
            throw new IllegalArgumentException("baseline, edited, and freshServerOptions must be non-null");
        }
        JsonObject patch = new JsonObject();

        diffStringArrayField(patch, freshServerOptions, "listenAddresses", baseline.listenAddresses, edited.listenAddresses);
        diffStringArrayField(patch, freshServerOptions, "globalAnnounceServers", baseline.globalAnnounceServers, edited.globalAnnounceServers);
        diffBooleanField(patch, freshServerOptions, "globalAnnounceEnabled", baseline.globalAnnounceEnabled, edited.globalAnnounceEnabled);
        diffBooleanField(patch, freshServerOptions, "localAnnounceEnabled", baseline.localAnnounceEnabled, edited.localAnnounceEnabled);
        diffIntField(patch, freshServerOptions, "localAnnouncePort", baseline.localAnnouncePort, edited.localAnnouncePort);
        diffStringField(patch, freshServerOptions, "localAnnounceMCAddr", baseline.localAnnounceMCAddr, edited.localAnnounceMCAddr);
        diffIntField(patch, freshServerOptions, "maxSendKbps", baseline.maxSendKbps, edited.maxSendKbps);
        diffIntField(patch, freshServerOptions, "maxRecvKbps", baseline.maxRecvKbps, edited.maxRecvKbps);
        diffIntField(patch, freshServerOptions, "reconnectionIntervalS", baseline.reconnectionIntervalS, edited.reconnectionIntervalS);
        diffBooleanField(patch, freshServerOptions, "relaysEnabled", baseline.relaysEnabled, edited.relaysEnabled);
        diffIntField(patch, freshServerOptions, "relayReconnectIntervalM", baseline.relayReconnectIntervalM, edited.relayReconnectIntervalM);
        diffBooleanField(patch, freshServerOptions, "startBrowser", baseline.startBrowser, edited.startBrowser);
        diffBooleanField(patch, freshServerOptions, "natEnabled", baseline.natEnabled, edited.natEnabled);
        diffIntField(patch, freshServerOptions, "natLeaseMinutes", baseline.natLeaseMinutes, edited.natLeaseMinutes);
        diffIntField(patch, freshServerOptions, "natRenewalMinutes", baseline.natRenewalMinutes, edited.natRenewalMinutes);
        diffIntField(patch, freshServerOptions, "natTimeoutSeconds", baseline.natTimeoutSeconds, edited.natTimeoutSeconds);
        diffIntField(patch, freshServerOptions, "urAccepted", baseline.urAccepted, edited.urAccepted);
        diffStringField(patch, freshServerOptions, "urUniqueId", baseline.urUniqueId, edited.urUniqueId);
        diffStringField(patch, freshServerOptions, "urURL", baseline.urURL, edited.urURL);
        diffBooleanField(patch, freshServerOptions, "urPostInsecurely", baseline.urPostInsecurely, edited.urPostInsecurely);
        diffIntField(patch, freshServerOptions, "urInitialDelayS", baseline.urInitialDelayS, edited.urInitialDelayS);
        diffIntField(patch, freshServerOptions, "autoUpgradeIntervalH", baseline.autoUpgradeIntervalH, edited.autoUpgradeIntervalH);
        diffIntField(patch, freshServerOptions, "keepTemporariesH", baseline.keepTemporariesH, edited.keepTemporariesH);
        diffBooleanField(patch, freshServerOptions, "cacheIgnoredFiles", baseline.cacheIgnoredFiles, edited.cacheIgnoredFiles);
        diffIntField(patch, freshServerOptions, "progressUpdateIntervalS", baseline.progressUpdateIntervalS, edited.progressUpdateIntervalS);
        diffBooleanField(patch, freshServerOptions, "symlinksEnabled", baseline.symlinksEnabled, edited.symlinksEnabled);
        diffBooleanField(patch, freshServerOptions, "limitBandwidthInLan", baseline.limitBandwidthInLan, edited.limitBandwidthInLan);
        diffIntField(patch, freshServerOptions, "minHomeDiskFreePct", baseline.minHomeDiskFreePct, edited.minHomeDiskFreePct);
        diffStringField(patch, freshServerOptions, "releasesURL", baseline.releasesURL, edited.releasesURL);
        diffStringArrayField(patch, freshServerOptions, "alwaysLocalNets", baseline.alwaysLocalNets, edited.alwaysLocalNets);
        diffBooleanField(patch, freshServerOptions, "overwriteRemoteDeviceNamesOnConnect",
                baseline.overwriteRemoteDeviceNamesOnConnect, edited.overwriteRemoteDeviceNamesOnConnect);
        diffIntField(patch, freshServerOptions, "tempIndexMinBlocks", baseline.tempIndexMinBlocks, edited.tempIndexMinBlocks);

        return patch;
    }

    /**
     * Returns {@code true} if any field on {@link Config.Gui} changed between {@code baseline} and
     * {@code edited}.
     */
    static boolean hasGuiChanges(Config.Gui baseline, Config.Gui edited) {
        if (baseline == null || edited == null) {
            return false;
        }
        return baseline.enabled != edited.enabled
                || !normStr(baseline.address).equals(normStr(edited.address))
                || !normStr(baseline.user).equals(normStr(edited.user))
                || !normStr(baseline.password).equals(normStr(edited.password))
                || baseline.useTLS != edited.useTLS
                || !normStr(baseline.apiKey).equals(normStr(edited.apiKey))
                || baseline.insecureAdminAccess != edited.insecureAdminAccess
                || !normStr(baseline.theme).equals(normStr(edited.theme));
    }

    /**
     * Computes a minimal PATCH object for {@code PATCH /rest/config/gui} (or to merge onto the
     * {@code gui} object inside an atomic {@code PUT /rest/config}).
     */
    static JsonObject buildGuiPatch(
            Config.Gui baseline,
            Config.Gui edited,
            JsonObject freshServerGui) throws ConflictException {
        if (baseline == null || edited == null || freshServerGui == null) {
            throw new IllegalArgumentException("baseline, edited, and freshServerGui must be non-null");
        }
        JsonObject patch = new JsonObject();

        diffBooleanField(patch, freshServerGui, "enabled", baseline.enabled, edited.enabled);
        diffStringField(patch, freshServerGui, "address", baseline.address, edited.address);
        diffStringField(patch, freshServerGui, "user", baseline.user, edited.user);
        diffStringField(patch, freshServerGui, "password", baseline.password, edited.password);
        diffBooleanField(patch, freshServerGui, "useTLS", baseline.useTLS, edited.useTLS);
        diffStringField(patch, freshServerGui, "apiKey", baseline.apiKey, edited.apiKey);
        diffBooleanField(patch, freshServerGui, "insecureAdminAccess", baseline.insecureAdminAccess, edited.insecureAdminAccess);
        diffStringField(patch, freshServerGui, "theme", baseline.theme, edited.theme);

        return patch;
    }

    /**
     * Applies an {@code ignoreDevice} addition onto a deep copy of the fresh raw {@code /rest/config}
     * JSON tree, deduplicating by {@code deviceID} and preserving every other key/entry.
     * Returns {@code null} if {@code deviceId} is already present.
     */
    static JsonObject applyIgnoreDevice(
            JsonObject freshConfig,
            String deviceId,
            String deviceName,
            String deviceAddress,
            String timestamp) {
        if (freshConfig == null || deviceId == null || deviceId.isEmpty()) {
            throw new IllegalArgumentException("freshConfig and deviceId must be non-null");
        }
        JsonElement existingEl = freshConfig.get("remoteIgnoredDevices");
        if (existingEl != null && existingEl.isJsonArray()) {
            for (JsonElement item : existingEl.getAsJsonArray()) {
                if (item != null && item.isJsonObject()
                        && deviceId.equals(getStringOrEmpty(item.getAsJsonObject(), "deviceID"))) {
                    return null;
                }
            }
        }
        JsonObject copy = freshConfig.deepCopy();
        JsonArray ignored;
        JsonElement copyEl = copy.get("remoteIgnoredDevices");
        if (copyEl != null && copyEl.isJsonArray()) {
            ignored = copyEl.getAsJsonArray();
        } else {
            ignored = new JsonArray();
            copy.add("remoteIgnoredDevices", ignored);
        }
        JsonObject added = new JsonObject();
        added.addProperty("time", timestamp != null ? timestamp : "");
        added.addProperty("deviceID", deviceId);
        added.addProperty("name", deviceName != null ? deviceName : "");
        added.addProperty("address", deviceAddress != null ? deviceAddress : "");
        ignored.add(added);
        return copy;
    }

    /**
     * Clears {@code remoteIgnoredDevices} and every device's {@code ignoredFolders} on a deep copy
     * of the fresh raw {@code /rest/config} JSON tree, preserving every other field and unknown key.
     */
    static JsonObject applyUndoIgnoredDevicesAndFolders(JsonObject freshConfig) {
        if (freshConfig == null) {
            throw new IllegalArgumentException("freshConfig must be non-null");
        }
        JsonObject copy = freshConfig.deepCopy();
        copy.add("remoteIgnoredDevices", new JsonArray());
        JsonElement devicesEl = copy.get("devices");
        if (devicesEl != null && devicesEl.isJsonArray()) {
            for (JsonElement item : devicesEl.getAsJsonArray()) {
                if (item != null && item.isJsonObject()) {
                    item.getAsJsonObject().add("ignoredFolders", new JsonArray());
                }
            }
        }
        return copy;
    }

    /**
     * Atomically applies both GUI and Options minimal deltas onto a deep copy of the fresh raw
     * {@code /rest/config} JSON tree after verifying zero observable conflicts across all edited
     * fields. Returns {@code null} if neither section has any changes.
     */
    static JsonObject applyCompoundSettingsPatch(
            JsonObject freshConfig,
            Config.Gui baselineGui,
            Config.Gui editedGui,
            Options baselineOptions,
            Options editedOptions) throws ConflictException {
        if (freshConfig == null) {
            throw new IllegalArgumentException("freshConfig must be non-null");
        }
        JsonElement guiEl = freshConfig.get("gui");
        JsonElement optionsEl = freshConfig.get("options");
        if (guiEl == null || !guiEl.isJsonObject() || optionsEl == null || !optionsEl.isJsonObject()) {
            throw new IllegalArgumentException("freshConfig missing gui or options object");
        }
        JsonObject guiPatch = (baselineGui != null && editedGui != null)
                ? buildGuiPatch(baselineGui, editedGui, guiEl.getAsJsonObject())
                : new JsonObject();
        JsonObject optionsPatch = (baselineOptions != null && editedOptions != null)
                ? buildOptionsPatch(baselineOptions, editedOptions, optionsEl.getAsJsonObject())
                : new JsonObject();

        if (guiPatch.size() == 0 && optionsPatch.size() == 0) {
            return null;
        }

        JsonObject copy = freshConfig.deepCopy();
        JsonObject targetGui = copy.getAsJsonObject("gui");
        for (Map.Entry<String, JsonElement> entry : guiPatch.entrySet()) {
            targetGui.add(entry.getKey(), entry.getValue().deepCopy());
        }
        JsonObject targetOptions = copy.getAsJsonObject("options");
        for (Map.Entry<String, JsonElement> entry : optionsPatch.entrySet()) {
            targetOptions.add(entry.getKey(), entry.getValue().deepCopy());
        }
        return copy;
    }

    private static void diffMinDiskFree(
            JsonObject patch,
            JsonObject freshFolder,
            Folder.MinDiskFree baseMdf,
            Folder.MinDiskFree editMdf) throws ConflictException {
        if (baseMdf == null && editMdf == null) {
            return;
        }
        if (baseMdf == null || editMdf == null) {
            // Only emit if edited is non-null and differs from null baseline.
            if (editMdf != null) {
                JsonElement freshEl = freshFolder.get("minDiskFree");
                if (freshEl != null && !freshEl.isJsonNull()) {
                    throw new ConflictException("minDiskFree", "Field 'minDiskFree' was concurrently modified");
                }
                JsonObject obj = new JsonObject();
                obj.addProperty("value", editMdf.value);
                obj.addProperty("unit", normStr(editMdf.unit));
                patch.add("minDiskFree", obj);
            }
            return;
        }
        boolean valueChanged = Float.compare(baseMdf.value, editMdf.value) != 0;
        boolean unitChanged = !normStr(baseMdf.unit).equals(normStr(editMdf.unit));
        if (!valueChanged && !unitChanged) {
            return;
        }
        JsonObject freshMdf = getObjectOrEmpty(freshFolder, "minDiskFree");
        if (valueChanged) {
            double freshVal = getDoubleOrZero(freshMdf, "value");
            if (Double.compare(freshVal, (double) baseMdf.value) != 0) {
                throw new ConflictException("minDiskFree.value", "Field 'minDiskFree.value' was concurrently modified");
            }
        }
        if (unitChanged) {
            String freshUnit = getStringOrEmpty(freshMdf, "unit");
            if (!freshUnit.equals(normStr(baseMdf.unit))) {
                throw new ConflictException("minDiskFree.unit", "Field 'minDiskFree.unit' was concurrently modified");
            }
        }
        JsonObject merged = freshMdf.deepCopy();
        if (valueChanged) {
            merged.addProperty("value", editMdf.value);
        }
        if (unitChanged) {
            merged.addProperty("unit", normStr(editMdf.unit));
        }
        patch.add("minDiskFree", merged);
    }

    private static void diffFolderVersioning(
            JsonObject patch,
            JsonObject freshFolder,
            Folder.Versioning baseV,
            Folder.Versioning editV) throws ConflictException {
        String baseType = baseV != null ? normStr(baseV.type) : "";
        String editType = editV != null ? normStr(editV.type) : "";
        Map<String, String> baseParams = normalizeStringMap(baseV != null ? baseV.params : null);
        Map<String, String> editParams = normalizeStringMap(editV != null ? editV.params : null);

        boolean typeChanged = !baseType.equals(editType);
        boolean paramsChanged = !baseParams.equals(editParams);
        if (!typeChanged && !paramsChanged) {
            return;
        }

        JsonObject freshV = getObjectOrEmpty(freshFolder, "versioning");
        String freshType = getStringOrEmpty(freshV, "type");
        Map<String, String> freshParams = extractStringMap(freshV.get("params"));

        if (typeChanged) {
            if (!freshType.equals(baseType)) {
                throw new ConflictException("versioning.type",
                        "Concurrent change detected on 'versioning.type'");
            }
            if (!freshParams.equals(baseParams)) {
                throw new ConflictException("versioning.params",
                        "Concurrent change detected on 'versioning.params'");
            }
        } else {
            if (!freshType.equals(baseType)) {
                throw new ConflictException("versioning.type",
                        "Concurrent change detected on 'versioning.type'");
            }
            Set<String> allKeys = new HashSet<>(baseParams.keySet());
            allKeys.addAll(editParams.keySet());
            for (String key : allKeys) {
                if (!Objects.equals(baseParams.get(key), editParams.get(key))) {
                    if (!Objects.equals(freshParams.get(key), baseParams.get(key))) {
                        throw new ConflictException("versioning.params." + key,
                                "Concurrent change detected on 'versioning.params." + key + "'");
                    }
                }
            }
        }

        // Deep-copy fresh server versioning object so cleanupIntervalS, fsPath, fsType, and
        // unknown keys are preserved even though Syncthing's VersioningConfiguration.UnmarshalJSON
        // calls structutil.SetDefaults before decoding.
        JsonObject mergedVersioning = freshV.deepCopy();
        mergedVersioning.addProperty("type", editType);

        Map<String, String> mergedParams;
        if (typeChanged) {
            mergedParams = new LinkedHashMap<>(editParams);
        } else {
            mergedParams = new LinkedHashMap<>(freshParams);
            Set<String> allKeys = new HashSet<>(baseParams.keySet());
            allKeys.addAll(editParams.keySet());
            for (String key : allKeys) {
                String baseVal = baseParams.get(key);
                String editVal = editParams.get(key);
                if (!Objects.equals(baseVal, editVal)) {
                    if (editVal == null) {
                        mergedParams.remove(key);
                    } else {
                        mergedParams.put(key, editVal);
                    }
                }
            }
        }
        mergedVersioning.add("params", mapToJsonObject(mergedParams));
        patch.add("versioning", mergedVersioning);
    }

    private static void diffFolderDevices(
            JsonObject patch,
            JsonObject freshFolder,
            List<Folder.Device> baseDevices,
            List<Folder.Device> editDevices) throws ConflictException {
        Set<String> baseIds = extractDeviceIdSet(baseDevices);
        Set<String> editIds = extractDeviceIdSet(editDevices);

        Set<String> addedIds = new LinkedHashSet<>();
        for (String id : editIds) {
            if (!baseIds.contains(id)) {
                addedIds.add(id);
            }
        }
        Set<String> removedIds = new LinkedHashSet<>();
        for (String id : baseIds) {
            if (!editIds.contains(id)) {
                removedIds.add(id);
            }
        }
        if (addedIds.isEmpty() && removedIds.isEmpty()) {
            return;
        }

        JsonArray freshArr = getArrayOrEmpty(freshFolder, "devices");
        Set<String> freshIds = new HashSet<>();
        for (JsonElement el : freshArr) {
            if (el != null && el.isJsonObject()) {
                String id = getStringOrEmpty(el.getAsJsonObject(), "deviceID");
                if (!id.isEmpty()) {
                    freshIds.add(id);
                }
            }
        }

        for (String addedId : addedIds) {
            if (freshIds.contains(addedId)) {
                throw new ConflictException("devices",
                        "Concurrent change detected: device " + addedId + " was already shared");
            }
        }
        for (String removedId : removedIds) {
            if (!freshIds.contains(removedId)) {
                throw new ConflictException("devices",
                        "Concurrent change detected: device " + removedId + " was already unshared");
            }
        }

        JsonArray merged = new JsonArray();
        for (JsonElement el : freshArr) {
            if (el != null && el.isJsonObject()) {
                String id = getStringOrEmpty(el.getAsJsonObject(), "deviceID");
                if (removedIds.contains(id)) {
                    continue;
                }
                JsonObject keptShare = el.getAsJsonObject().deepCopy();
                if (!keptShare.has("introducedBy")) {
                    keptShare.addProperty("introducedBy", "");
                }
                if (!keptShare.has("encryptionPassword")) {
                    keptShare.addProperty("encryptionPassword", "");
                }
                merged.add(keptShare);
            }
        }
        for (String addedId : addedIds) {
            JsonObject newShare = new JsonObject();
            newShare.addProperty("deviceID", addedId);
            // Explicitly clear per-share metadata so Go's json.Unmarshal cannot reuse a
            // removed peer's slice slot and leak its encryptionPassword or introducedBy.
            newShare.addProperty("introducedBy", "");
            newShare.addProperty("encryptionPassword", "");
            merged.add(newShare);
        }
        patch.add("devices", merged);
    }

    private static void diffStringField(
            JsonObject patch,
            JsonObject freshObj,
            String key,
            String baseVal,
            String editVal) throws ConflictException {
        String normBase = normStr(baseVal);
        String normEdit = normStr(editVal);
        if (normBase.equals(normEdit)) {
            return;
        }
        String freshVal = getStringOrEmpty(freshObj, key);
        if (!freshVal.equals(normBase)) {
            throw new ConflictException(key, "Concurrent change detected on '" + key + "'");
        }
        patch.addProperty(key, normEdit);
    }

    private static void diffBooleanField(
            JsonObject patch,
            JsonObject freshObj,
            String key,
            boolean baseVal,
            boolean editVal) throws ConflictException {
        if (baseVal == editVal) {
            return;
        }
        boolean freshVal = getBooleanOrFalse(freshObj, key);
        if (freshVal != baseVal) {
            throw new ConflictException(key, "Concurrent change detected on '" + key + "'");
        }
        patch.addProperty(key, editVal);
    }

    private static void diffIntField(
            JsonObject patch,
            JsonObject freshObj,
            String key,
            int baseVal,
            int editVal) throws ConflictException {
        if (baseVal == editVal) {
            return;
        }
        int freshVal = getIntOrZero(freshObj, key);
        if (freshVal != baseVal) {
            throw new ConflictException(key, "Concurrent change detected on '" + key + "'");
        }
        patch.addProperty(key, editVal);
    }

    private static void diffDoubleField(
            JsonObject patch,
            JsonObject freshObj,
            String key,
            double baseVal,
            double editVal) throws ConflictException {
        if (Double.compare(baseVal, editVal) == 0) {
            return;
        }
        double freshVal = getDoubleOrZero(freshObj, key);
        if (Double.compare(freshVal, baseVal) != 0) {
            throw new ConflictException(key, "Concurrent change detected on '" + key + "'");
        }
        patch.addProperty(key, editVal);
    }

    private static void diffStringListField(
            JsonObject patch,
            JsonObject freshObj,
            String key,
            List<String> baseVal,
            List<String> editVal) throws ConflictException {
        List<String> normBase = normalizeStringList(baseVal);
        List<String> normEdit = normalizeStringList(editVal);
        if (normBase.equals(normEdit)) {
            return;
        }
        List<String> freshVal = getStringListOrEmpty(freshObj, key);
        if (!freshVal.equals(normBase)) {
            throw new ConflictException(key, "Concurrent change detected on '" + key + "'");
        }
        patch.add(key, stringListToJsonArray(normEdit));
    }

    private static void diffStringArrayField(
            JsonObject patch,
            JsonObject freshObj,
            String key,
            String[] baseVal,
            String[] editVal) throws ConflictException {
        List<String> normBase = baseVal != null ? normalizeStringList(Arrays.asList(baseVal)) : Collections.emptyList();
        List<String> normEdit = editVal != null ? normalizeStringList(Arrays.asList(editVal)) : Collections.emptyList();
        if (normBase.equals(normEdit)) {
            return;
        }
        List<String> freshVal = getStringListOrEmpty(freshObj, key);
        if (!freshVal.equals(normBase)) {
            throw new ConflictException(key, "Concurrent change detected on '" + key + "'");
        }
        patch.add(key, stringListToJsonArray(normEdit));
    }

    private static Set<String> extractDeviceIdSet(List<Folder.Device> devices) {
        Set<String> ids = new LinkedHashSet<>();
        if (devices == null) {
            return ids;
        }
        for (Folder.Device d : devices) {
            if (d != null && d.deviceID != null && !d.deviceID.isEmpty()) {
                ids.add(d.deviceID);
            }
        }
        return ids;
    }

    private static String normStr(String s) {
        return s == null ? "" : s;
    }

    private static boolean stringArraysEqual(String[] a, String[] b) {
        List<String> la = a != null ? normalizeStringList(Arrays.asList(a)) : Collections.emptyList();
        List<String> lb = b != null ? normalizeStringList(Arrays.asList(b)) : Collections.emptyList();
        return la.equals(lb);
    }

    private static List<String> normalizeStringList(List<String> list) {
        if (list == null || list.isEmpty()) {
            return Collections.emptyList();
        }
        List<String> result = new ArrayList<>(list.size());
        for (String item : list) {
            result.add(item != null ? item : "");
        }
        return result;
    }

    private static Map<String, String> normalizeStringMap(Map<String, String> map) {
        if (map == null || map.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<String, String> out = new HashMap<>();
        for (Map.Entry<String, String> entry : map.entrySet()) {
            if (entry.getKey() != null && entry.getValue() != null) {
                out.put(entry.getKey(), entry.getValue());
            }
        }
        return out;
    }

    private static Map<String, String> extractStringMap(JsonElement el) {
        if (el == null || !el.isJsonObject()) {
            return Collections.emptyMap();
        }
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, JsonElement> entry : el.getAsJsonObject().entrySet()) {
            JsonElement val = entry.getValue();
            if (val != null && val.isJsonPrimitive() && val.getAsJsonPrimitive().isString()) {
                out.put(entry.getKey(), val.getAsString());
            }
        }
        return out;
    }

    private static JsonObject mapToJsonObject(Map<String, String> map) {
        JsonObject obj = new JsonObject();
        if (map != null) {
            for (Map.Entry<String, String> entry : map.entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    obj.addProperty(entry.getKey(), entry.getValue());
                }
            }
        }
        return obj;
    }

    private static JsonArray stringListToJsonArray(List<String> list) {
        JsonArray arr = new JsonArray();
        if (list != null) {
            for (String s : list) {
                arr.add(s != null ? s : "");
            }
        }
        return arr;
    }

    private static String getStringOrEmpty(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        if (el != null && el.isJsonPrimitive() && el.getAsJsonPrimitive().isString()) {
            return el.getAsString();
        }
        return "";
    }

    private static boolean getBooleanOrFalse(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        if (el != null && el.isJsonPrimitive() && el.getAsJsonPrimitive().isBoolean()) {
            return el.getAsBoolean();
        }
        return false;
    }

    private static int getIntOrZero(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        if (el != null && el.isJsonPrimitive() && el.getAsJsonPrimitive().isNumber()) {
            return el.getAsJsonPrimitive().getAsNumber().intValue();
        }
        return 0;
    }

    private static double getDoubleOrZero(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        if (el != null && el.isJsonPrimitive() && el.getAsJsonPrimitive().isNumber()) {
            return el.getAsJsonPrimitive().getAsNumber().doubleValue();
        }
        return 0.0d;
    }

    private static List<String> getStringListOrEmpty(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        if (el == null || !el.isJsonArray()) {
            return Collections.emptyList();
        }
        JsonArray arr = el.getAsJsonArray();
        List<String> out = new ArrayList<>(arr.size());
        for (JsonElement item : arr) {
            if (item != null && item.isJsonPrimitive() && item.getAsJsonPrimitive().isString()) {
                out.add(item.getAsString());
            }
        }
        return out;
    }

    private static JsonObject getObjectOrEmpty(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        if (el != null && el.isJsonObject()) {
            return el.getAsJsonObject();
        }
        return new JsonObject();
    }

    private static JsonArray getArrayOrEmpty(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        if (el != null && el.isJsonArray()) {
            return el.getAsJsonArray();
        }
        return new JsonArray();
    }
}
