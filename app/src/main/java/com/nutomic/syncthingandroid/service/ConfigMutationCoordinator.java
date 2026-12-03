package com.nutomic.syncthingandroid.service;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.nutomic.syncthingandroid.http.ConfigRequest;
import com.nutomic.syncthingandroid.http.StrictJson;
import com.nutomic.syncthingandroid.model.Config;
import com.nutomic.syncthingandroid.model.Device;
import com.nutomic.syncthingandroid.model.Folder;
import com.nutomic.syncthingandroid.model.Options;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Pure-JVM serialized coordinator for lossless Syncthing v2 config writes (hybrid per-resource
 * and atomic whole-config writer).
 *
 * <p>Single-resource mutations route to per-resource {@code /rest/config/<resource>} endpoints
 * ({@code GET} -> observable conflict check against loaded baseline -> minimal {@code PATCH},
 * {@code POST}, or {@code DELETE}). Multi-resource or whole-config mutations
 * ({@code ignoreDevice}, {@code undoIgnoredDevicesAndFolders}, and compound {@code gui + options}
 * saves) execute a single atomic raw-JSON {@code GET /rest/config} -> delta merge ->
 * {@code PUT /rest/config}.
 *
 * <p>All operations are strictly serialized FIFO (one in flight at a time). Success hooks and
 * restarts fire strictly after HTTP 2xx; failures leave cached state untouched, request a config
 * reload, and never trigger a restart.
 */
final class ConfigMutationCoordinator {

    enum ErrorType {
        CONFLICT,
        NETWORK_OR_HTTP,
        INVALID_RESPONSE,
        CANCELLED
    }

    interface Cancellable {
        Cancellable NO_OP = () -> {};
        void cancel();
    }

    interface ResponseCallback {
        void onSuccess(String responseBody);
        void onError(String errorMessage);
    }

    interface ConfigTransport {
        Cancellable get(String basePath, List<String> pathSegments, ResponseCallback callback);
        Cancellable post(String basePath, List<String> pathSegments, String jsonBody, ResponseCallback callback);
        Cancellable put(String basePath, List<String> pathSegments, String jsonBody, ResponseCallback callback);
        Cancellable patch(String basePath, List<String> pathSegments, String jsonBody, ResponseCallback callback);
        Cancellable delete(String basePath, List<String> pathSegments, ResponseCallback callback);

        /**
         * Queries {@code /rest/svc/deviceid?id=<rawDeviceId>} inside the serialized FIFO queue.
         */
        default Cancellable normalizeDeviceId(String rawDeviceId, ResponseCallback callback) {
            JsonObject response = new JsonObject();
            response.addProperty("id", rawDeviceId != null ? rawDeviceId : "");
            callback.onSuccess(response.toString());
            return Cancellable.NO_OP;
        }
    }

    interface DeviceAddCallback extends MutationCallback {
        default void onDeviceIdNormalized(String normalizedId) {
        }

        default void onValidationError(String validationError) {
        }
    }

    interface MutationCallback {
        void onSuccess();
        void onError(ErrorType errorType, String message);
    }

    interface Hooks {
        void onMutationSucceeded(boolean restartRequired);
        void onReloadRequested();
        void onMutationFailed(ErrorType errorType, String message);
    }

    private final ConfigTransport mTransport;
    private final Hooks mHooks;
    private final Object mLock = new Object();
    private final Deque<QueuedOperation> mQueue = new ArrayDeque<>();

    private boolean mInFlight;
    private boolean mDraining;
    private boolean mShutdown;
    private OperationHandle mCurrentOperation;
    private Cancellable mCurrentRequest;

    ConfigMutationCoordinator(ConfigTransport transport, Hooks hooks) {
        if (transport == null) {
            throw new IllegalArgumentException("transport must be non-null");
        }
        mTransport = transport;
        mHooks = hooks;
    }

    void updateFolder(Folder baseline, Folder edited, MutationCallback callback) {
        if (baseline == null || edited == null || edited.id == null || edited.id.isEmpty()) {
            deliverDirectError(callback, ErrorType.INVALID_RESPONSE, "Missing folder baseline or ID");
            return;
        }
        final List<String> segments = Collections.singletonList(edited.id);
        enqueue(callback, handle -> {
            Cancellable getReq = mTransport.get(ConfigRequest.URI_FOLDERS, segments, new ResponseCallback() {
                @Override
                public void onSuccess(String responseBody) {
                    JsonObject fresh = StrictJson.parseObject(responseBody);
                    if (fresh == null) {
                        failOperation(handle, ErrorType.INVALID_RESPONSE,
                                "Invalid JSON response from GET /rest/config/folders/" + edited.id, callback);
                        return;
                    }
                    JsonObject patch;
                    try {
                        patch = ConfigJsonPatcher.buildFolderPatch(baseline, edited, fresh);
                    } catch (ConfigJsonPatcher.ConflictException e) {
                        failOperation(handle, ErrorType.CONFLICT, e.getMessage(), callback);
                        return;
                    }
                    if (patch.size() == 0) {
                        succeedOperation(handle, false, false, callback);
                        return;
                    }
                    Cancellable patchReq = mTransport.patch(
                            ConfigRequest.URI_FOLDERS, segments, patch.toString(),
                            writeCallback(handle, false, callback));
                    attachRequest(handle, patchReq);
                }

                @Override
                public void onError(String errorMessage) {
                    failOperation(handle, ErrorType.NETWORK_OR_HTTP, errorMessage, callback);
                }
            });
            attachRequest(handle, getReq);
        });
    }

    void createFolder(Folder folder, MutationCallback callback) {
        if (folder == null || folder.id == null || folder.id.isEmpty()) {
            deliverDirectError(callback, ErrorType.INVALID_RESPONSE, "Missing folder ID");
            return;
        }
        enqueue(callback, handle -> {
            // Check existing folders inside the serialized queue so POST cannot silently overwrite
            // an existing folder with the same ID.
            Cancellable listReq = mTransport.get(ConfigRequest.URI_FOLDERS, Collections.emptyList(), new ResponseCallback() {
                @Override
                public void onSuccess(String responseBody) {
                    JsonElement parsed = StrictJson.parseDocument(responseBody);
                    if (parsed == null || !parsed.isJsonArray()) {
                        failOperation(handle, ErrorType.INVALID_RESPONSE,
                                "Invalid JSON response from GET /rest/config/folders", callback);
                        return;
                    }
                    if (containsEntryWithId(parsed.getAsJsonArray(), "id", folder.id)) {
                        failOperation(handle, ErrorType.CONFLICT,
                                "Folder already exists: " + folder.id, callback);
                        return;
                    }
                    // Fetch defaults.folder so nested template fields (such as versioning.cleanupIntervalS
                    // and template share metadata for retained peers) are preserved.
                    Cancellable defaultsReq = mTransport.get(
                            ConfigRequest.URI_DEFAULT_FOLDER, Collections.emptyList(), new ResponseCallback() {
                                @Override
                                public void onSuccess(String defaultsBody) {
                                    JsonObject defaultsFolder = StrictJson.parseObject(defaultsBody);
                                    if (defaultsFolder == null) {
                                        failOperation(handle, ErrorType.INVALID_RESPONSE,
                                                "Invalid JSON response from GET /rest/config/defaults/folder", callback);
                                        return;
                                    }
                                    String body = ConfigJsonPatcher.buildCreateFolderPayload(folder, defaultsFolder).toString();
                                    Cancellable postReq = mTransport.post(
                                            ConfigRequest.URI_FOLDERS, Collections.emptyList(), body,
                                            writeCallback(handle, false, callback));
                                    attachRequest(handle, postReq);
                                }

                                @Override
                                public void onError(String errorMessage) {
                                    failOperation(handle, ErrorType.NETWORK_OR_HTTP, errorMessage, callback);
                                }
                            });
                    attachRequest(handle, defaultsReq);
                }

                @Override
                public void onError(String errorMessage) {
                    failOperation(handle, ErrorType.NETWORK_OR_HTTP, errorMessage, callback);
                }
            });
            attachRequest(handle, listReq);
        });
    }

    void removeFolder(String folderId, MutationCallback callback) {
        if (folderId == null || folderId.isEmpty()) {
            deliverDirectError(callback, ErrorType.INVALID_RESPONSE, "Missing folder ID");
            return;
        }
        final List<String> segments = Collections.singletonList(folderId);
        enqueue(callback, handle -> {
            Cancellable req = mTransport.delete(
                    ConfigRequest.URI_FOLDERS, segments,
                    writeCallback(handle, false, callback));
            attachRequest(handle, req);
        });
    }

    void editDevice(Device baseline, Device edited, MutationCallback callback) {
        if (baseline == null || edited == null || edited.deviceID == null || edited.deviceID.isEmpty()) {
            deliverDirectError(callback, ErrorType.INVALID_RESPONSE, "Missing device baseline or ID");
            return;
        }
        final List<String> segments = Collections.singletonList(edited.deviceID);
        enqueue(callback, handle -> {
            Cancellable getReq = mTransport.get(ConfigRequest.URI_DEVICES, segments, new ResponseCallback() {
                @Override
                public void onSuccess(String responseBody) {
                    JsonObject fresh = StrictJson.parseObject(responseBody);
                    if (fresh == null) {
                        failOperation(handle, ErrorType.INVALID_RESPONSE,
                                "Invalid JSON response from GET /rest/config/devices/" + edited.deviceID, callback);
                        return;
                    }
                    JsonObject patch;
                    try {
                        patch = ConfigJsonPatcher.buildDevicePatch(baseline, edited, fresh);
                    } catch (ConfigJsonPatcher.ConflictException e) {
                        failOperation(handle, ErrorType.CONFLICT, e.getMessage(), callback);
                        return;
                    }
                    if (patch.size() == 0) {
                        succeedOperation(handle, false, false, callback);
                        return;
                    }
                    Cancellable patchReq = mTransport.patch(
                            ConfigRequest.URI_DEVICES, segments, patch.toString(),
                            writeCallback(handle, false, callback));
                    attachRequest(handle, patchReq);
                }

                @Override
                public void onError(String errorMessage) {
                    failOperation(handle, ErrorType.NETWORK_OR_HTTP, errorMessage, callback);
                }
            });
            attachRequest(handle, getReq);
        });
    }

    void addDevice(Device device, String normalizedDeviceId, MutationCallback callback) {
        if (device == null || normalizedDeviceId == null || normalizedDeviceId.isEmpty()) {
            deliverDirectError(callback, ErrorType.INVALID_RESPONSE, "Missing device or normalized ID");
            return;
        }
        enqueue(callback, handle -> checkDuplicateAndPostDevice(handle, device, normalizedDeviceId, callback));
    }

    /**
     * Normalizes {@code device.deviceID}, checks for an existing device with that normalized ID,
     * and creates it — all inside a single serialized FIFO queue item so subsequent mutations
     * (such as {@link #removeDevice}) can never overtake {@code addDevice}.
     */
    void addDeviceNormalized(Device device, DeviceAddCallback callback) {
        if (device == null || device.deviceID == null || device.deviceID.isEmpty()) {
            deliverDirectError(callback, ErrorType.INVALID_RESPONSE, "Missing device or device ID");
            return;
        }
        enqueue(callback, handle -> {
            Cancellable normReq = mTransport.normalizeDeviceId(device.deviceID, new ResponseCallback() {
                @Override
                public void onSuccess(String responseBody) {
                    JsonObject obj = StrictJson.parseObject(responseBody);
                    if (obj == null) {
                        failOperation(handle, ErrorType.INVALID_RESPONSE,
                                "Invalid JSON response from /rest/svc/deviceid", callback);
                        return;
                    }
                    JsonElement errEl = obj.get("error");
                    if (errEl != null && errEl.isJsonPrimitive() && errEl.getAsJsonPrimitive().isString()) {
                        String errMsg = errEl.getAsString();
                        if (!errMsg.isEmpty()) {
                            if (callback != null) {
                                callback.onValidationError(errMsg);
                            }
                            failOperation(handle, ErrorType.INVALID_RESPONSE, errMsg, callback);
                            return;
                        }
                    }
                    JsonElement idEl = obj.get("id");
                    if (idEl == null || !idEl.isJsonPrimitive() || !idEl.getAsJsonPrimitive().isString()
                            || idEl.getAsString().trim().isEmpty()) {
                        failOperation(handle, ErrorType.INVALID_RESPONSE,
                                "Missing normalized id in /rest/svc/deviceid response", callback);
                        return;
                    }
                    String normalizedId = idEl.getAsString().trim();
                    if (callback != null) {
                        callback.onDeviceIdNormalized(normalizedId);
                    }
                    checkDuplicateAndPostDevice(handle, device, normalizedId, callback);
                }

                @Override
                public void onError(String errorMessage) {
                    failOperation(handle, ErrorType.NETWORK_OR_HTTP, errorMessage, callback);
                }
            });
            attachRequest(handle, normReq);
        });
    }

    private void checkDuplicateAndPostDevice(
            OperationHandle handle,
            Device device,
            String normalizedDeviceId,
            MutationCallback callback) {
        Cancellable listReq = mTransport.get(ConfigRequest.URI_DEVICES, Collections.emptyList(), new ResponseCallback() {
            @Override
            public void onSuccess(String responseBody) {
                JsonElement parsed = StrictJson.parseDocument(responseBody);
                if (parsed == null || !parsed.isJsonArray()) {
                    failOperation(handle, ErrorType.INVALID_RESPONSE,
                            "Invalid JSON response from GET /rest/config/devices", callback);
                    return;
                }
                if (containsEntryWithId(parsed.getAsJsonArray(), "deviceID", normalizedDeviceId)) {
                    failOperation(handle, ErrorType.CONFLICT,
                            "Device already exists: " + normalizedDeviceId, callback);
                    return;
                }
                String body = ConfigJsonPatcher.buildCreateDevicePayload(device, normalizedDeviceId).toString();
                Cancellable postReq = mTransport.post(
                        ConfigRequest.URI_DEVICES, Collections.emptyList(), body,
                        writeCallback(handle, false, callback));
                attachRequest(handle, postReq);
            }

            @Override
            public void onError(String errorMessage) {
                failOperation(handle, ErrorType.NETWORK_OR_HTTP, errorMessage, callback);
            }
        });
        attachRequest(handle, listReq);
    }

    private static boolean containsEntryWithId(JsonArray array, String idField, String targetId) {
        for (JsonElement el : array) {
            if (el != null && el.isJsonObject()) {
                JsonElement idEl = el.getAsJsonObject().get(idField);
                if (idEl != null && idEl.isJsonPrimitive() && idEl.getAsJsonPrimitive().isString()
                        && targetId.equals(idEl.getAsString())) {
                    return true;
                }
            }
        }
        return false;
    }

    void removeDevice(String deviceId, MutationCallback callback) {
        if (deviceId == null || deviceId.isEmpty()) {
            deliverDirectError(callback, ErrorType.INVALID_RESPONSE, "Missing device ID");
            return;
        }
        final List<String> segments = Collections.singletonList(deviceId);
        enqueue(callback, handle -> {
            Cancellable req = mTransport.delete(
                    ConfigRequest.URI_DEVICES, segments,
                    writeCallback(handle, false, callback));
            attachRequest(handle, req);
        });
    }

    void ignoreFolder(
            String deviceId,
            String folderId,
            String folderLabel,
            String timestamp,
            MutationCallback callback) {
        if (deviceId == null || deviceId.isEmpty() || folderId == null || folderId.isEmpty()) {
            deliverDirectError(callback, ErrorType.INVALID_RESPONSE, "Missing deviceId or folderId");
            return;
        }
        final List<String> segments = Collections.singletonList(deviceId);
        enqueue(callback, handle -> {
            Cancellable getReq = mTransport.get(ConfigRequest.URI_DEVICES, segments, new ResponseCallback() {
                @Override
                public void onSuccess(String responseBody) {
                    JsonObject fresh = StrictJson.parseObject(responseBody);
                    if (fresh == null) {
                        failOperation(handle, ErrorType.INVALID_RESPONSE,
                                "Invalid JSON response from GET /rest/config/devices/" + deviceId, callback);
                        return;
                    }
                    JsonObject patch = ConfigJsonPatcher.buildIgnoreFolderPatch(
                            fresh, folderId, folderLabel, timestamp);
                    if (patch == null) {
                        succeedOperation(handle, false, false, callback);
                        return;
                    }
                    Cancellable patchReq = mTransport.patch(
                            ConfigRequest.URI_DEVICES, segments, patch.toString(),
                            writeCallback(handle, false, callback));
                    attachRequest(handle, patchReq);
                }

                @Override
                public void onError(String errorMessage) {
                    failOperation(handle, ErrorType.NETWORK_OR_HTTP, errorMessage, callback);
                }
            });
            attachRequest(handle, getReq);
        });
    }

    void ignoreDevice(
            String deviceId,
            String deviceName,
            String deviceAddress,
            String timestamp,
            MutationCallback callback) {
        if (deviceId == null || deviceId.isEmpty()) {
            deliverDirectError(callback, ErrorType.INVALID_RESPONSE, "Missing deviceId");
            return;
        }
        enqueue(callback, handle -> {
            Cancellable getReq = mTransport.get(ConfigRequest.URI_CONFIG, Collections.emptyList(),
                    new ResponseCallback() {
                        @Override
                        public void onSuccess(String responseBody) {
                            JsonObject fresh = StrictJson.parseObject(responseBody);
                            if (fresh == null) {
                                failOperation(handle, ErrorType.INVALID_RESPONSE,
                                        "Invalid JSON response from GET /rest/config", callback);
                                return;
                            }
                            JsonObject updated = ConfigJsonPatcher.applyIgnoreDevice(
                                    fresh, deviceId, deviceName, deviceAddress, timestamp);
                            if (updated == null) {
                                succeedOperation(handle, false, false, callback);
                                return;
                            }
                            Cancellable putReq = mTransport.put(
                                    ConfigRequest.URI_CONFIG, Collections.emptyList(), updated.toString(),
                                    writeCallback(handle, false, callback));
                            attachRequest(handle, putReq);
                        }

                        @Override
                        public void onError(String errorMessage) {
                            failOperation(handle, ErrorType.NETWORK_OR_HTTP, errorMessage, callback);
                        }
                    });
            attachRequest(handle, getReq);
        });
    }

    void undoIgnoredDevicesAndFolders(MutationCallback callback) {
        enqueue(callback, handle -> {
            Cancellable getReq = mTransport.get(ConfigRequest.URI_CONFIG, Collections.emptyList(),
                    new ResponseCallback() {
                        @Override
                        public void onSuccess(String responseBody) {
                            JsonObject fresh = StrictJson.parseObject(responseBody);
                            if (fresh == null) {
                                failOperation(handle, ErrorType.INVALID_RESPONSE,
                                        "Invalid JSON response from GET /rest/config", callback);
                                return;
                            }
                            JsonObject updated = ConfigJsonPatcher.applyUndoIgnoredDevicesAndFolders(fresh);
                            Cancellable putReq = mTransport.put(
                                    ConfigRequest.URI_CONFIG, Collections.emptyList(), updated.toString(),
                                    writeCallback(handle, false, callback));
                            attachRequest(handle, putReq);
                        }

                        @Override
                        public void onError(String errorMessage) {
                            failOperation(handle, ErrorType.NETWORK_OR_HTTP, errorMessage, callback);
                        }
                    });
            attachRequest(handle, getReq);
        });
    }

    /**
     * Hybrid settings save:
     * <ul>
     *   <li>Options-only delta -> {@code GET /rest/config/options} -> {@code PATCH /rest/config/options}</li>
     *   <li>GUI-only delta -> {@code GET /rest/config/gui} -> {@code PATCH /rest/config/gui}</li>
     *   <li>Compound GUI + Options delta -> {@code GET /rest/config} -> single atomic {@code PUT /rest/config}</li>
     * </ul>
     */
    void saveSettings(
            Config.Gui baselineGui,
            Config.Gui editedGui,
            Options baselineOptions,
            Options editedOptions,
            boolean restartAfterSuccess,
            MutationCallback callback) {
        final boolean guiChanged = ConfigJsonPatcher.hasGuiChanges(baselineGui, editedGui);
        final boolean optionsChanged = ConfigJsonPatcher.hasOptionsChanges(baselineOptions, editedOptions);

        if (!guiChanged && !optionsChanged) {
            enqueue(callback, handle -> succeedOperation(handle, false, false, callback));
            return;
        }

        if (optionsChanged && !guiChanged) {
            enqueue(callback, handle -> {
                Cancellable getReq = mTransport.get(ConfigRequest.URI_OPTIONS, Collections.emptyList(),
                        new ResponseCallback() {
                            @Override
                            public void onSuccess(String responseBody) {
                                JsonObject fresh = StrictJson.parseObject(responseBody);
                                if (fresh == null) {
                                    failOperation(handle, ErrorType.INVALID_RESPONSE,
                                            "Invalid JSON response from GET /rest/config/options", callback);
                                    return;
                                }
                                JsonObject patch;
                                try {
                                    patch = ConfigJsonPatcher.buildOptionsPatch(baselineOptions, editedOptions, fresh);
                                } catch (ConfigJsonPatcher.ConflictException e) {
                                    failOperation(handle, ErrorType.CONFLICT, e.getMessage(), callback);
                                    return;
                                }
                                if (patch.size() == 0) {
                                    succeedOperation(handle, false, false, callback);
                                    return;
                                }
                                Cancellable patchReq = mTransport.patch(
                                        ConfigRequest.URI_OPTIONS, Collections.emptyList(), patch.toString(),
                                        writeCallback(handle, restartAfterSuccess, callback));
                                attachRequest(handle, patchReq);
                            }

                            @Override
                            public void onError(String errorMessage) {
                                failOperation(handle, ErrorType.NETWORK_OR_HTTP, errorMessage, callback);
                            }
                        });
                attachRequest(handle, getReq);
            });
            return;
        }

        if (guiChanged && !optionsChanged) {
            enqueue(callback, handle -> {
                Cancellable getReq = mTransport.get(ConfigRequest.URI_GUI, Collections.emptyList(),
                        new ResponseCallback() {
                            @Override
                            public void onSuccess(String responseBody) {
                                JsonObject fresh = StrictJson.parseObject(responseBody);
                                if (fresh == null) {
                                    failOperation(handle, ErrorType.INVALID_RESPONSE,
                                            "Invalid JSON response from GET /rest/config/gui", callback);
                                    return;
                                }
                                JsonObject patch;
                                try {
                                    patch = ConfigJsonPatcher.buildGuiPatch(baselineGui, editedGui, fresh);
                                } catch (ConfigJsonPatcher.ConflictException e) {
                                    failOperation(handle, ErrorType.CONFLICT, e.getMessage(), callback);
                                    return;
                                }
                                if (patch.size() == 0) {
                                    succeedOperation(handle, false, false, callback);
                                    return;
                                }
                                Cancellable patchReq = mTransport.patch(
                                        ConfigRequest.URI_GUI, Collections.emptyList(), patch.toString(),
                                        writeCallback(handle, restartAfterSuccess, callback));
                                attachRequest(handle, patchReq);
                            }

                            @Override
                            public void onError(String errorMessage) {
                                failOperation(handle, ErrorType.NETWORK_OR_HTTP, errorMessage, callback);
                            }
                        });
                attachRequest(handle, getReq);
            });
            return;
        }

        // Compound GUI + Options edit: single atomic GET /rest/config -> PUT /rest/config.
        enqueue(callback, handle -> {
            Cancellable getReq = mTransport.get(ConfigRequest.URI_CONFIG, Collections.emptyList(),
                    new ResponseCallback() {
                        @Override
                        public void onSuccess(String responseBody) {
                            JsonObject fresh = StrictJson.parseObject(responseBody);
                            if (fresh == null
                                    || fresh.get("gui") == null || !fresh.get("gui").isJsonObject()
                                    || fresh.get("options") == null || !fresh.get("options").isJsonObject()) {
                                failOperation(handle, ErrorType.INVALID_RESPONSE,
                                        "Invalid JSON response from GET /rest/config", callback);
                                return;
                            }
                            JsonObject updated;
                            try {
                                updated = ConfigJsonPatcher.applyCompoundSettingsPatch(
                                        fresh, baselineGui, editedGui, baselineOptions, editedOptions);
                            } catch (ConfigJsonPatcher.ConflictException e) {
                                failOperation(handle, ErrorType.CONFLICT, e.getMessage(), callback);
                                return;
                            }
                            if (updated == null) {
                                succeedOperation(handle, false, false, callback);
                                return;
                            }
                            Cancellable putReq = mTransport.put(
                                    ConfigRequest.URI_CONFIG, Collections.emptyList(), updated.toString(),
                                    writeCallback(handle, restartAfterSuccess, callback));
                            attachRequest(handle, putReq);
                        }

                        @Override
                        public void onError(String errorMessage) {
                            failOperation(handle, ErrorType.NETWORK_OR_HTTP, errorMessage, callback);
                        }
                    });
            attachRequest(handle, getReq);
        });
    }

    void setUsageReporting(
            Options baselineOptions,
            int newUrAccepted,
            boolean restartAfterSuccess,
            MutationCallback callback) {
        if (baselineOptions == null) {
            deliverDirectError(callback, ErrorType.INVALID_RESPONSE, "Missing options baseline");
            return;
        }
        Options edited = copyOptionsWithUrAccepted(baselineOptions, newUrAccepted);
        saveSettings(null, null, baselineOptions, edited, restartAfterSuccess, callback);
    }

    void shutdown() {
        Cancellable activeReq;
        OperationHandle activeOp;
        List<QueuedOperation> cancelledQueue;
        synchronized (mLock) {
            if (mShutdown) {
                return;
            }
            mShutdown = true;
            activeReq = mCurrentRequest;
            activeOp = mCurrentOperation;
            mCurrentRequest = null;
            mCurrentOperation = null;
            mInFlight = false;
            cancelledQueue = new ArrayList<>(mQueue);
            mQueue.clear();
        }
        if (activeReq != null) {
            activeReq.cancel();
        }
        if (activeOp != null && activeOp.finishOnce()) {
            notifyCancelled(activeOp.callback);
        }
        for (QueuedOperation op : cancelledQueue) {
            notifyCancelled(op.callback);
        }
    }

    private ResponseCallback writeCallback(
            OperationHandle handle,
            boolean restartAfterSuccess,
            MutationCallback callback) {
        return new ResponseCallback() {
            @Override
            public void onSuccess(String responseBody) {
                succeedOperation(handle, true, restartAfterSuccess, callback);
            }

            @Override
            public void onError(String errorMessage) {
                failOperation(handle, ErrorType.NETWORK_OR_HTTP, errorMessage, callback);
            }
        };
    }

    private interface OperationRunner {
        void run(OperationHandle handle);
    }

    private static final class QueuedOperation {
        final MutationCallback callback;
        final OperationRunner runner;

        QueuedOperation(MutationCallback callback, OperationRunner runner) {
            this.callback = callback;
            this.runner = runner;
        }
    }

    private static final class OperationHandle {
        final MutationCallback callback;
        private final AtomicBoolean finished = new AtomicBoolean(false);

        OperationHandle(MutationCallback callback) {
            this.callback = callback;
        }

        boolean finishOnce() {
            return finished.compareAndSet(false, true);
        }

        boolean isFinished() {
            return finished.get();
        }
    }

    private void enqueue(MutationCallback callback, OperationRunner runner) {
        boolean shouldDrain = false;
        boolean alreadyShutdown;
        synchronized (mLock) {
            alreadyShutdown = mShutdown;
            if (!alreadyShutdown) {
                mQueue.addLast(new QueuedOperation(callback, runner));
                if (!mDraining && !mInFlight) {
                    mDraining = true;
                    shouldDrain = true;
                }
            }
        }
        if (alreadyShutdown) {
            notifyCancelled(callback);
            return;
        }
        if (shouldDrain) {
            drainLoop();
        }
    }

    private void drainLoop() {
        while (true) {
            QueuedOperation next;
            OperationHandle handle;
            synchronized (mLock) {
                if (mShutdown || mInFlight || mQueue.isEmpty()) {
                    mDraining = false;
                    return;
                }
                next = mQueue.removeFirst();
                handle = new OperationHandle(next.callback);
                mInFlight = true;
                mCurrentOperation = handle;
                mCurrentRequest = null;
            }
            next.runner.run(handle);
        }
    }

    private void attachRequest(OperationHandle handle, Cancellable request) {
        if (request == null) {
            return;
        }
        boolean cancelImmediately = false;
        synchronized (mLock) {
            if (mShutdown || handle.isFinished() || mCurrentOperation != handle) {
                cancelImmediately = true;
            } else {
                mCurrentRequest = request;
            }
        }
        if (cancelImmediately) {
            request.cancel();
        }
    }

    private void succeedOperation(
            OperationHandle handle,
            boolean mutated,
            boolean restartRequired,
            MutationCallback callback) {
        completeOperation(handle, true, mutated, restartRequired, null, null, callback);
    }

    private void failOperation(
            OperationHandle handle,
            ErrorType errorType,
            String message,
            MutationCallback callback) {
        completeOperation(handle, false, false, false, errorType, message, callback);
    }

    private void completeOperation(
            OperationHandle handle,
            boolean succeeded,
            boolean mutated,
            boolean restartRequired,
            ErrorType errorType,
            String errorMessage,
            MutationCallback callback) {
        if (!handle.finishOnce()) {
            return;
        }
        boolean wasShutdown;
        boolean shouldDrain = false;
        synchronized (mLock) {
            wasShutdown = mShutdown;
            if (mCurrentOperation == handle) {
                mCurrentOperation = null;
                mCurrentRequest = null;
                mInFlight = false;
            }
            if (!wasShutdown && !mDraining && !mQueue.isEmpty()) {
                mDraining = true;
                shouldDrain = true;
            }
        }
        if (wasShutdown) {
            notifyCancelled(callback);
            return;
        }
        if (succeeded) {
            if (callback != null) {
                callback.onSuccess();
            }
            if (mutated && mHooks != null) {
                mHooks.onMutationSucceeded(restartRequired);
            }
        } else {
            if (mHooks != null) {
                mHooks.onReloadRequested();
                mHooks.onMutationFailed(errorType, errorMessage);
            }
            if (callback != null) {
                callback.onError(errorType, errorMessage);
            }
        }
        if (shouldDrain) {
            drainLoop();
        }
    }

    private void deliverDirectError(MutationCallback callback, ErrorType errorType, String message) {
        if (mHooks != null) {
            mHooks.onMutationFailed(errorType, message);
        }
        if (callback != null) {
            callback.onError(errorType, message);
        }
    }

    private static void notifyCancelled(MutationCallback callback) {
        if (callback != null) {
            callback.onError(ErrorType.CANCELLED, "Config mutation cancelled");
        }
    }

    private static Options copyOptionsWithUrAccepted(Options src, int newUrAccepted) {
        Options copy = new Options();
        copy.listenAddresses = src.listenAddresses != null ? src.listenAddresses.clone() : null;
        copy.globalAnnounceServers = src.globalAnnounceServers != null ? src.globalAnnounceServers.clone() : null;
        copy.globalAnnounceEnabled = src.globalAnnounceEnabled;
        copy.localAnnounceEnabled = src.localAnnounceEnabled;
        copy.localAnnouncePort = src.localAnnouncePort;
        copy.localAnnounceMCAddr = src.localAnnounceMCAddr;
        copy.maxSendKbps = src.maxSendKbps;
        copy.maxRecvKbps = src.maxRecvKbps;
        copy.reconnectionIntervalS = src.reconnectionIntervalS;
        copy.relaysEnabled = src.relaysEnabled;
        copy.relayReconnectIntervalM = src.relayReconnectIntervalM;
        copy.startBrowser = src.startBrowser;
        copy.natEnabled = src.natEnabled;
        copy.natLeaseMinutes = src.natLeaseMinutes;
        copy.natRenewalMinutes = src.natRenewalMinutes;
        copy.natTimeoutSeconds = src.natTimeoutSeconds;
        copy.urAccepted = newUrAccepted;
        copy.urUniqueId = src.urUniqueId;
        copy.urURL = src.urURL;
        copy.urPostInsecurely = src.urPostInsecurely;
        copy.urInitialDelayS = src.urInitialDelayS;
        copy.autoUpgradeIntervalH = src.autoUpgradeIntervalH;
        copy.keepTemporariesH = src.keepTemporariesH;
        copy.cacheIgnoredFiles = src.cacheIgnoredFiles;
        copy.progressUpdateIntervalS = src.progressUpdateIntervalS;
        copy.symlinksEnabled = src.symlinksEnabled;
        copy.limitBandwidthInLan = src.limitBandwidthInLan;
        copy.minHomeDiskFreePct = src.minHomeDiskFreePct;
        copy.releasesURL = src.releasesURL;
        copy.alwaysLocalNets = src.alwaysLocalNets != null ? src.alwaysLocalNets.clone() : null;
        copy.overwriteRemoteDeviceNamesOnConnect = src.overwriteRemoteDeviceNamesOnConnect;
        copy.tempIndexMinBlocks = src.tempIndexMinBlocks;
        return copy;
    }
}
