package com.nutomic.syncthingandroid.service;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.nutomic.syncthingandroid.http.StrictJson;
import com.nutomic.syncthingandroid.model.Config;
import com.nutomic.syncthingandroid.model.Device;
import com.nutomic.syncthingandroid.model.Folder;
import com.nutomic.syncthingandroid.model.IgnoredFolder;
import com.nutomic.syncthingandroid.model.RemoteIgnoredDevice;
import com.nutomic.syncthingandroid.model.SystemInfo;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Coordinates the three authenticated startup REST requests ({@code /rest/system/version},
 * {@code /rest/system/config}, and {@code /rest/system/status}) with RFC-strict JSON and
 * consumer-invariant validation, per-endpoint in-flight tracking, request cancellation,
 * bounded exponential-backoff retries, generation gating against superseded startups,
 * and explicit terminal success/failure delivery.
 */
final class RestApiInitCoordinator {

    static final int DEFAULT_MAX_RETRIES = 5;
    static final long DEFAULT_INITIAL_BACKOFF_MS = 250L;
    static final int MIN_DEVICE_ID_LENGTH = 7;

    interface Cancellable {
        Cancellable NO_OP = () -> {};
        void cancel();
    }

    interface ResponseCallback {
        void onResponse(String body);
        void onError(String reason);
    }

    interface Transport {
        Cancellable fetchVersion(ResponseCallback callback);
        Cancellable fetchConfig(ResponseCallback callback);
        Cancellable fetchSystemInfo(ResponseCallback callback);
    }

    interface Scheduler {
        void schedule(Runnable task, long delayMs);
        void cancelAll();
    }

    interface CompletionListener {
        void onInitSuccess(String version, Config config, SystemInfo systemInfo);
        void onInitFailure(String reason);
    }

    private final Transport mTransport;
    private final Scheduler mScheduler;
    private final CompletionListener mListener;
    private final int mMaxRetries;
    private final long mInitialBackoffMs;
    private final Object mLock = new Object();

    private long mGeneration;
    private boolean mActive;
    private boolean mCancelled;
    private int mRetryCount;
    private boolean mRetryScheduled;

    private String mVersion;
    private Config mConfig;
    private SystemInfo mSystemInfo;

    private boolean mVersionInFlight;
    private boolean mConfigInFlight;
    private boolean mSystemInfoInFlight;

    private long mVersionAttemptId;
    private long mConfigAttemptId;
    private long mSystemInfoAttemptId;

    private Cancellable mVersionRequest;
    private Cancellable mConfigRequest;
    private Cancellable mSystemInfoRequest;

    RestApiInitCoordinator(
            Transport transport,
            Scheduler scheduler,
            CompletionListener listener) {
        this(transport, scheduler, listener, DEFAULT_MAX_RETRIES, DEFAULT_INITIAL_BACKOFF_MS);
    }

    RestApiInitCoordinator(
            Transport transport,
            Scheduler scheduler,
            CompletionListener listener,
            int maxRetries,
            long initialBackoffMs) {
        mTransport = transport;
        mScheduler = scheduler;
        mListener = listener;
        mMaxRetries = Math.max(0, maxRetries);
        mInitialBackoffMs = Math.max(1L, initialBackoffMs);
    }

    static String parseVersion(String body) {
        JsonObject obj = StrictJson.parseObject(body);
        if (obj == null) {
            return null;
        }
        JsonElement ver = obj.get("version");
        if (!isNonEmptyString(ver)) {
            return null;
        }
        return ver.getAsString().trim();
    }

    static Config parseConfig(String body) {
        return parseConfig(body, null);
    }

    static Config parseConfig(String body, String requiredLocalDeviceId) {
        JsonObject obj = StrictJson.parseObject(body);
        if (obj == null) {
            return null;
        }
        if (!validateRawConfigStructure(obj)) {
            return null;
        }
        try {
            Config cfg = new Gson().fromJson(obj, Config.class);
            if (!validateParsedConfig(cfg)) {
                return null;
            }
            if (requiredLocalDeviceId != null && !hasLocalDevice(cfg, requiredLocalDeviceId)) {
                return null;
            }
            return cfg;
        } catch (Exception e) {
            return null;
        }
    }

    static boolean hasLocalDevice(Config cfg, String localDeviceId) {
        if (cfg == null || cfg.devices == null || localDeviceId == null || localDeviceId.trim().isEmpty()) {
            return false;
        }
        for (Device d : cfg.devices) {
            if (d != null && localDeviceId.equals(d.deviceID)) {
                return true;
            }
        }
        return false;
    }

    private static boolean validateRawConfigStructure(JsonObject obj) {
        JsonElement devicesEl = obj.get("devices");
        JsonElement foldersEl = obj.get("folders");
        JsonElement guiEl = obj.get("gui");
        JsonElement optionsEl = obj.get("options");
        if (devicesEl == null || !devicesEl.isJsonArray()
                || foldersEl == null || !foldersEl.isJsonArray()
                || guiEl == null || !guiEl.isJsonObject()
                || optionsEl == null || !optionsEl.isJsonObject()) {
            return false;
        }

        JsonArray devices = devicesEl.getAsJsonArray();
        if (devices.size() == 0) {
            return false;
        }
        for (JsonElement el : devices) {
            if (el == null || !el.isJsonObject()) {
                return false;
            }
            JsonObject dev = el.getAsJsonObject();
            if (!isValidDeviceId(dev.get("deviceID"))) {
                return false;
            }
            if (dev.has("addresses") && !dev.get("addresses").isJsonNull()) {
                if (!isStringArray(dev.get("addresses"))) {
                    return false;
                }
            }
            if (dev.has("ignoredFolders") && !dev.get("ignoredFolders").isJsonNull()) {
                if (!dev.get("ignoredFolders").isJsonArray()) {
                    return false;
                }
                for (JsonElement ig : dev.get("ignoredFolders").getAsJsonArray()) {
                    if (ig == null || !ig.isJsonObject() || !isNonEmptyString(ig.getAsJsonObject().get("id"))) {
                        return false;
                    }
                }
            }
        }

        JsonArray folders = foldersEl.getAsJsonArray();
        for (JsonElement el : folders) {
            if (el == null || !el.isJsonObject()) {
                return false;
            }
            JsonObject folder = el.getAsJsonObject();
            if (!isNonEmptyString(folder.get("id"))) {
                return false;
            }
            if (folder.has("type") && !isNonEmptyString(folder.get("type"))) {
                return false;
            }
            if (!validateRawFolderVersioning(folder.get("versioning"))) {
                return false;
            }
            if (folder.has("devices")) {
                JsonElement folderDevicesEl = folder.get("devices");
                if (folderDevicesEl == null || !folderDevicesEl.isJsonArray()) {
                    return false;
                }
                for (JsonElement fd : folderDevicesEl.getAsJsonArray()) {
                    if (fd == null || !fd.isJsonObject() || !isValidDeviceId(fd.getAsJsonObject().get("deviceID"))) {
                        return false;
                    }
                }
            }
        }

        JsonObject gui = guiEl.getAsJsonObject();
        if (gui.has("address") && !isString(gui.get("address"))) {
            return false;
        }

        JsonObject options = optionsEl.getAsJsonObject();
        if (!isStringArray(options.get("listenAddresses"))
                || !isStringArray(options.get("globalAnnounceServers"))) {
            return false;
        }

        if (obj.has("remoteIgnoredDevices") && !obj.get("remoteIgnoredDevices").isJsonNull()) {
            JsonElement ignoredEl = obj.get("remoteIgnoredDevices");
            if (!ignoredEl.isJsonArray()) {
                return false;
            }
            for (JsonElement item : ignoredEl.getAsJsonArray()) {
                if (item == null || !item.isJsonObject() || !isValidDeviceId(item.getAsJsonObject().get("deviceID"))) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean validateRawFolderVersioning(JsonElement versioningEl) {
        if (versioningEl == null || !versioningEl.isJsonObject()) {
            return false;
        }
        JsonObject versioning = versioningEl.getAsJsonObject();
        if (versioning.has("type") && !versioning.get("type").isJsonNull() && !isString(versioning.get("type"))) {
            return false;
        }
        if (versioning.has("params") && !versioning.get("params").isJsonNull()) {
            JsonElement paramsEl = versioning.get("params");
            if (!paramsEl.isJsonObject()) {
                return false;
            }
            for (Map.Entry<String, JsonElement> entry : paramsEl.getAsJsonObject().entrySet()) {
                if (!isString(entry.getValue())) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean validateParsedConfig(Config cfg) {
        if (cfg == null
                || cfg.devices == null
                || cfg.devices.isEmpty()
                || cfg.folders == null
                || cfg.gui == null
                || cfg.options == null
                || cfg.options.listenAddresses == null
                || cfg.options.globalAnnounceServers == null) {
            return false;
        }
        for (String addr : cfg.options.listenAddresses) {
            if (addr == null) {
                return false;
            }
        }
        for (String srv : cfg.options.globalAnnounceServers) {
            if (srv == null) {
                return false;
            }
        }
        for (Device d : cfg.devices) {
            if (d == null || !isValidDeviceIdString(d.deviceID)) {
                return false;
            }
            if (d.ignoredFolders == null) {
                d.ignoredFolders = new ArrayList<>();
            } else {
                for (IgnoredFolder ig : d.ignoredFolders) {
                    if (ig == null || ig.id == null || ig.id.trim().isEmpty()) {
                        return false;
                    }
                }
            }
            if (d.addresses == null) {
                d.addresses = new ArrayList<>();
            }
        }
        for (Folder f : cfg.folders) {
            if (f == null || f.id == null || f.id.trim().isEmpty()
                    || f.type == null || f.type.trim().isEmpty()
                    || f.versioning == null) {
                return false;
            }
            if (f.versioning.type == null) {
                f.versioning.type = "";
            }
            if (f.versioning.params == null) {
                f.versioning.params = new HashMap<>();
            }
            if ("staggered".equals(f.versioning.type)) {
                String maxAge = f.versioning.params.get("maxAge");
                if (maxAge == null) {
                    return false;
                }
                try {
                    Long.valueOf(maxAge);
                } catch (NumberFormatException e) {
                    return false;
                }
            }
        }
        if (cfg.remoteIgnoredDevices == null) {
            cfg.remoteIgnoredDevices = new ArrayList<>();
        } else {
            for (RemoteIgnoredDevice ignored : cfg.remoteIgnoredDevices) {
                if (ignored == null || !isValidDeviceIdString(ignored.deviceID)) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean isString(JsonElement el) {
        return el != null && el.isJsonPrimitive() && el.getAsJsonPrimitive().isString();
    }

    private static boolean isNonEmptyString(JsonElement el) {
        return isString(el) && !el.getAsString().trim().isEmpty();
    }

    private static boolean isValidDeviceIdString(String id) {
        return id != null && id.length() >= MIN_DEVICE_ID_LENGTH && id.equals(id.trim());
    }

    private static boolean isValidDeviceId(JsonElement el) {
        return isString(el) && isValidDeviceIdString(el.getAsString());
    }

    private static boolean isStringArray(JsonElement el) {
        if (el == null || !el.isJsonArray()) {
            return false;
        }
        for (JsonElement item : el.getAsJsonArray()) {
            if (!isString(item)) {
                return false;
            }
        }
        return true;
    }

    static SystemInfo parseSystemInfo(String body) {
        JsonObject obj = StrictJson.parseObject(body);
        if (obj == null) {
            return null;
        }
        if (!isValidDeviceId(obj.get("myID"))) {
            return null;
        }
        try {
            SystemInfo info = new Gson().fromJson(obj, SystemInfo.class);
            if (info == null || !isValidDeviceIdString(info.myID)) {
                return null;
            }
            return info;
        } catch (Exception e) {
            return null;
        }
    }

    void start() {
        final long gen;
        final List<Cancellable> toCancel;
        synchronized (mLock) {
            toCancel = takeInFlightRequestsLocked();
            mGeneration++;
            gen = mGeneration;
            mActive = true;
            mCancelled = false;
            mRetryCount = 0;
            mRetryScheduled = false;
            mVersion = null;
            mConfig = null;
            mSystemInfo = null;
            mVersionInFlight = false;
            mConfigInFlight = false;
            mSystemInfoInFlight = false;
        }
        mScheduler.cancelAll();
        cancelHandles(toCancel);
        dispatchMissingRequests(gen);
    }

    void cancel() {
        final List<Cancellable> toCancel;
        synchronized (mLock) {
            toCancel = takeInFlightRequestsLocked();
            mGeneration++;
            mActive = false;
            mCancelled = true;
            mRetryScheduled = false;
            mVersionInFlight = false;
            mConfigInFlight = false;
            mSystemInfoInFlight = false;
        }
        mScheduler.cancelAll();
        cancelHandles(toCancel);
    }

    private List<Cancellable> takeInFlightRequestsLocked() {
        List<Cancellable> handles = new ArrayList<>(3);
        if (mVersionRequest != null) {
            handles.add(mVersionRequest);
            mVersionRequest = null;
        }
        if (mConfigRequest != null) {
            handles.add(mConfigRequest);
            mConfigRequest = null;
        }
        if (mSystemInfoRequest != null) {
            handles.add(mSystemInfoRequest);
            mSystemInfoRequest = null;
        }
        return handles;
    }

    private static void cancelHandles(List<Cancellable> handles) {
        for (Cancellable handle : handles) {
            if (handle != null) {
                handle.cancel();
            }
        }
    }

    private void dispatchMissingRequests(final long gen) {
        final long versionAttempt;
        final long configAttempt;
        final long statusAttempt;
        synchronized (mLock) {
            if (!isCurrentAttemptLocked(gen)) {
                return;
            }
            mRetryScheduled = false;
            if (mVersion == null && !mVersionInFlight) {
                mVersionInFlight = true;
                versionAttempt = ++mVersionAttemptId;
            } else {
                versionAttempt = 0L;
            }
            if (mConfig == null && !mConfigInFlight) {
                mConfigInFlight = true;
                configAttempt = ++mConfigAttemptId;
            } else {
                configAttempt = 0L;
            }
            if (mSystemInfo == null && !mSystemInfoInFlight) {
                mSystemInfoInFlight = true;
                statusAttempt = ++mSystemInfoAttemptId;
            } else {
                statusAttempt = 0L;
            }
        }

        if (versionAttempt != 0L) {
            Cancellable handle = mTransport.fetchVersion(new ResponseCallback() {
                @Override
                public void onResponse(String body) {
                    String parsed = parseVersion(body);
                    if (parsed == null) {
                        handleEndpointError(gen, Endpoint.VERSION, versionAttempt,
                                "Invalid /rest/system/version response");
                        return;
                    }
                    handleVersionSuccess(gen, versionAttempt, parsed);
                }

                @Override
                public void onError(String reason) {
                    handleEndpointError(gen, Endpoint.VERSION, versionAttempt,
                            "/rest/system/version failed: " + reason);
                }
            });
            attachHandle(gen, Endpoint.VERSION, versionAttempt, handle);
        }

        if (configAttempt != 0L) {
            Cancellable handle = mTransport.fetchConfig(new ResponseCallback() {
                @Override
                public void onResponse(String body) {
                    Config parsed = parseConfig(body);
                    if (parsed == null) {
                        handleEndpointError(gen, Endpoint.CONFIG, configAttempt,
                                "Invalid /rest/system/config response");
                        return;
                    }
                    handleConfigSuccess(gen, configAttempt, parsed);
                }

                @Override
                public void onError(String reason) {
                    handleEndpointError(gen, Endpoint.CONFIG, configAttempt,
                            "/rest/system/config failed: " + reason);
                }
            });
            attachHandle(gen, Endpoint.CONFIG, configAttempt, handle);
        }

        if (statusAttempt != 0L) {
            Cancellable handle = mTransport.fetchSystemInfo(new ResponseCallback() {
                @Override
                public void onResponse(String body) {
                    SystemInfo parsed = parseSystemInfo(body);
                    if (parsed == null) {
                        handleEndpointError(gen, Endpoint.STATUS, statusAttempt,
                                "Invalid /rest/system/status response");
                        return;
                    }
                    handleSystemInfoSuccess(gen, statusAttempt, parsed);
                }

                @Override
                public void onError(String reason) {
                    handleEndpointError(gen, Endpoint.STATUS, statusAttempt,
                            "/rest/system/status failed: " + reason);
                }
            });
            attachHandle(gen, Endpoint.STATUS, statusAttempt, handle);
        }
    }

    private enum Endpoint {
        VERSION,
        CONFIG,
        STATUS
    }

    private void attachHandle(long gen, Endpoint endpoint, long attemptId, Cancellable handle) {
        if (handle == null) {
            return;
        }
        boolean shouldCancelImmediately = false;
        synchronized (mLock) {
            if (!isCurrentAttemptLocked(gen)) {
                shouldCancelImmediately = true;
            } else {
                switch (endpoint) {
                    case VERSION:
                        if (mVersionInFlight && mVersionAttemptId == attemptId) {
                            mVersionRequest = handle;
                        }
                        break;
                    case CONFIG:
                        if (mConfigInFlight && mConfigAttemptId == attemptId) {
                            mConfigRequest = handle;
                        }
                        break;
                    case STATUS:
                        if (mSystemInfoInFlight && mSystemInfoAttemptId == attemptId) {
                            mSystemInfoRequest = handle;
                        }
                        break;
                }
            }
        }
        if (shouldCancelImmediately) {
            handle.cancel();
        }
    }

    private boolean isCurrentAttemptLocked(long gen) {
        return mActive && !mCancelled && mGeneration == gen;
    }

    private void handleVersionSuccess(long gen, long attemptId, String version) {
        synchronized (mLock) {
            if (!isCurrentAttemptLocked(gen) || mVersionAttemptId != attemptId) {
                return;
            }
            mVersionInFlight = false;
            mVersionRequest = null;
            mVersion = version;
        }
        checkCompletionOrConsistency(gen);
    }

    private void handleConfigSuccess(long gen, long attemptId, Config config) {
        synchronized (mLock) {
            if (!isCurrentAttemptLocked(gen) || mConfigAttemptId != attemptId) {
                return;
            }
            mConfigInFlight = false;
            mConfigRequest = null;
            mConfig = config;
        }
        checkCompletionOrConsistency(gen);
    }

    private void handleSystemInfoSuccess(long gen, long attemptId, SystemInfo info) {
        synchronized (mLock) {
            if (!isCurrentAttemptLocked(gen) || mSystemInfoAttemptId != attemptId) {
                return;
            }
            mSystemInfoInFlight = false;
            mSystemInfoRequest = null;
            mSystemInfo = info;
        }
        checkCompletionOrConsistency(gen);
    }

    private void checkCompletionOrConsistency(final long gen) {
        String readyVersion = null;
        Config readyConfig = null;
        SystemInfo readyInfo = null;
        boolean scheduleRetry = false;
        boolean terminalFailure = false;
        long delayMs = 0L;
        String failureReason = null;
        List<Cancellable> toCancel = null;

        synchronized (mLock) {
            if (!isCurrentAttemptLocked(gen)) {
                return;
            }
            if (mConfig != null && mSystemInfo != null && !hasLocalDevice(mConfig, mSystemInfo.myID)) {
                failureReason = "Config does not contain local device " + mSystemInfo.myID;
                mConfig = null;
                mSystemInfo = null;
                if (!mRetryScheduled) {
                    if (mRetryCount < mMaxRetries) {
                        delayMs = mInitialBackoffMs << mRetryCount;
                        mRetryCount++;
                        mRetryScheduled = true;
                        scheduleRetry = true;
                    } else {
                        mActive = false;
                        terminalFailure = true;
                        toCancel = takeInFlightRequestsLocked();
                        mVersionInFlight = false;
                        mConfigInFlight = false;
                        mSystemInfoInFlight = false;
                    }
                }
            } else if (mVersion != null && mConfig != null && mSystemInfo != null) {
                mActive = false;
                readyVersion = mVersion;
                readyConfig = mConfig;
                readyInfo = mSystemInfo;
                toCancel = takeInFlightRequestsLocked();
            }
        }

        if (readyVersion != null) {
            mScheduler.cancelAll();
            if (toCancel != null) {
                cancelHandles(toCancel);
            }
            mListener.onInitSuccess(readyVersion, readyConfig, readyInfo);
        } else if (scheduleRetry) {
            mScheduler.schedule(() -> dispatchMissingRequests(gen), delayMs);
        } else if (terminalFailure) {
            mScheduler.cancelAll();
            if (toCancel != null) {
                cancelHandles(toCancel);
            }
            mListener.onInitFailure(failureReason);
        }
    }

    private void handleEndpointError(
            final long gen,
            final Endpoint endpoint,
            final long attemptId,
            final String reason) {
        boolean scheduleRetry = false;
        boolean terminalFailure = false;
        long delayMs = 0L;
        List<Cancellable> toCancel = null;
        synchronized (mLock) {
            if (!isCurrentAttemptLocked(gen)) {
                return;
            }
            switch (endpoint) {
                case VERSION:
                    if (mVersionAttemptId != attemptId) {
                        return;
                    }
                    mVersionInFlight = false;
                    mVersionRequest = null;
                    break;
                case CONFIG:
                    if (mConfigAttemptId != attemptId) {
                        return;
                    }
                    mConfigInFlight = false;
                    mConfigRequest = null;
                    break;
                case STATUS:
                    if (mSystemInfoAttemptId != attemptId) {
                        return;
                    }
                    mSystemInfoInFlight = false;
                    mSystemInfoRequest = null;
                    break;
            }
            if (mRetryScheduled) {
                return;
            }
            if (mRetryCount < mMaxRetries) {
                delayMs = mInitialBackoffMs << mRetryCount;
                mRetryCount++;
                mRetryScheduled = true;
                scheduleRetry = true;
            } else {
                mActive = false;
                terminalFailure = true;
                toCancel = takeInFlightRequestsLocked();
                mVersionInFlight = false;
                mConfigInFlight = false;
                mSystemInfoInFlight = false;
            }
        }
        if (scheduleRetry) {
            mScheduler.schedule(() -> dispatchMissingRequests(gen), delayMs);
        } else if (terminalFailure) {
            mScheduler.cancelAll();
            if (toCancel != null) {
                cancelHandles(toCancel);
            }
            mListener.onInitFailure(reason);
        }
    }
}
