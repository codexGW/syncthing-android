package com.nutomic.syncthingandroid.service;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.preference.PreferenceManager;
import android.util.Log;

import com.google.common.base.Objects;
import com.google.common.base.Optional;
import com.google.common.collect.ImmutableMap;
import com.google.common.reflect.TypeToken;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.nutomic.syncthingandroid.BuildConfig;
import com.nutomic.syncthingandroid.SyncthingApp;
import com.nutomic.syncthingandroid.activities.ShareActivity;
import com.nutomic.syncthingandroid.http.ApiRequest;
import com.nutomic.syncthingandroid.http.GetRequest;
import com.nutomic.syncthingandroid.http.PostRequest;
import com.nutomic.syncthingandroid.http.PostConfigRequest;
import com.nutomic.syncthingandroid.http.StrictJson;
import com.nutomic.syncthingandroid.model.Config;
import com.nutomic.syncthingandroid.model.Completion;
import com.nutomic.syncthingandroid.model.CompletionInfo;
import com.nutomic.syncthingandroid.model.Connections;
import com.nutomic.syncthingandroid.model.Device;
import com.nutomic.syncthingandroid.model.Event;
import com.nutomic.syncthingandroid.model.Folder;
import com.nutomic.syncthingandroid.model.FolderStatus;
import com.nutomic.syncthingandroid.model.IgnoredFolder;
import com.nutomic.syncthingandroid.model.Options;
import com.nutomic.syncthingandroid.model.RemoteIgnoredDevice;
import com.nutomic.syncthingandroid.model.SystemInfo;
import com.nutomic.syncthingandroid.model.SystemVersion;

import java.lang.reflect.Type;
import java.net.URL;
import java.text.SimpleDateFormat;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.inject.Inject;

/**
 * Provides functions to interact with the syncthing REST API.
 */
public class RestApi {

    private static final String TAG = "RestApi";

    private static final SimpleDateFormat dateFormat;
    static {
        if (android.os.Build.VERSION.SDK_INT < 24) {
            dateFormat = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'");
        } else {
            dateFormat = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX");
        }
    }

    /**
     * Compares folders by labels, uses the folder ID as fallback if the label is empty
     */
    private final static Comparator<Folder> FOLDERS_COMPARATOR = (lhs, rhs) -> {
        String lhsLabel = lhs.label != null && !lhs.label.isEmpty() ? lhs.label : lhs.id;
        String rhsLabel = rhs.label != null && !rhs.label.isEmpty() ? rhs.label : rhs.id;

        return lhsLabel.compareTo(rhsLabel);
    };

    public interface OnConfigChangedListener {
        void onConfigChanged();
    }

    public interface OnResultListener1<T> {
        void onResult(T t);
    }

    public interface OnResultListener2<T, R> {
        void onResult(T t, R r);
    }

    private final Context mContext;
    private final URL mUrl;
    private final String mApiKey;

    private String mVersion;
    private Config mConfig;

    /**
     * Results cached from systemInfo
     */
    private String mLocalDeviceId;
    private Integer mUrVersionMax;

    /**
     * Stores the result of the last successful request to {@link GetRequest#URI_CONNECTIONS},
     * or an empty Map.
     */
    private Optional<Connections> mPreviousConnections = Optional.absent();

    /**
     * Stores the timestamp of the last successful request to {@link GetRequest#URI_CONNECTIONS}.
     */
    private long mPreviousConnectionTime = 0;

    static final String PREF_LAST_BINARY_VERSION = "lastBinaryVersion";

    private final Handler mInitHandler = new Handler(Looper.getMainLooper());
    private final RestApiInitCoordinator mInitCoordinator;
    private final Object mRequestTag = new Object();
    private final AtomicBoolean mShutdown = new AtomicBoolean(false);

    /**
     * Object that must be locked upon accessing mConfig
     */
    private final Object mConfigLock = new Object();

    /**
     * Stores the latest result of {@link #getFolderStatus} for each folder
     */
    private HashMap<String, FolderStatus> mCachedFolderStatuses = new HashMap<>();

    /**
     * Stores the latest result of device and folder completion events.
     */
    private Completion mCompletion = new Completion();

    @Inject NotificationHandler mNotificationHandler;

    public interface OnApiAvailableListener {
        void onApiAvailable();
    }

    public interface OnApiInitFailedListener {
        void onApiInitFailed(String reason);
    }

    interface ActiveGuard {
        boolean isActive();
    }

    interface LogLevelCacheStore {
        String getLastBinaryVersion();
        void save(Set<String> packages, String binaryVersion);
    }

    private final OnApiAvailableListener mOnApiAvailableListener;
    private final OnApiInitFailedListener mOnApiInitFailedListener;
    private final OnConfigChangedListener mOnConfigChangedListener;

    public RestApi(Context context, URL url, String apiKey, OnApiAvailableListener apiListener,
                   OnConfigChangedListener configListener) {
        this(context, url, apiKey, apiListener, null, configListener);
    }

    public RestApi(Context context, URL url, String apiKey, OnApiAvailableListener apiListener,
                   OnApiInitFailedListener initFailedListener,
                   OnConfigChangedListener configListener) {
        ((SyncthingApp) context.getApplicationContext()).component().inject(this);
        mContext = context;
        mUrl = url;
        mApiKey = apiKey;
        mOnApiAvailableListener = apiListener;
        mOnApiInitFailedListener = initFailedListener;
        mOnConfigChangedListener = configListener;
        mInitCoordinator = createInitCoordinator();
    }

    private RestApiInitCoordinator createInitCoordinator() {
        RestApiInitCoordinator.Transport transport = new RestApiInitCoordinator.Transport() {
            @Override
            public RestApiInitCoordinator.Cancellable fetchVersion(RestApiInitCoordinator.ResponseCallback callback) {
                GetRequest req = new GetRequest(mContext, mUrl, GetRequest.URI_VERSION, mApiKey, null,
                        callback::onResponse,
                        error -> callback.onError(String.valueOf(error)),
                        mRequestTag, 0);
                return req::cancel;
            }

            @Override
            public RestApiInitCoordinator.Cancellable fetchConfig(RestApiInitCoordinator.ResponseCallback callback) {
                GetRequest req = new GetRequest(mContext, mUrl, GetRequest.URI_CONFIG, mApiKey, null,
                        callback::onResponse,
                        error -> callback.onError(String.valueOf(error)),
                        mRequestTag, 0);
                return req::cancel;
            }

            @Override
            public RestApiInitCoordinator.Cancellable fetchSystemInfo(RestApiInitCoordinator.ResponseCallback callback) {
                GetRequest req = new GetRequest(mContext, mUrl, GetRequest.URI_SYSTEM, mApiKey, null,
                        callback::onResponse,
                        error -> callback.onError(String.valueOf(error)),
                        mRequestTag, 0);
                return req::cancel;
            }
        };
        RestApiInitCoordinator.Scheduler scheduler = new RestApiInitCoordinator.Scheduler() {
            @Override
            public void schedule(Runnable task, long delayMs) {
                mInitHandler.postDelayed(task, delayMs);
            }

            @Override
            public void cancelAll() {
                mInitHandler.removeCallbacksAndMessages(null);
            }
        };
        RestApiInitCoordinator.CompletionListener completion = new RestApiInitCoordinator.CompletionListener() {
            @Override
            public void onInitSuccess(String version, Config config, SystemInfo systemInfo) {
                if (mShutdown.get()) {
                    return;
                }
                mVersion = version;
                Log.i(TAG, "Syncthing version is " + mVersion);
                synchronized (mConfigLock) {
                    mConfig = config;
                }
                mLocalDeviceId = systemInfo.myID;
                mUrVersionMax = systemInfo.urVersionMax;
                mCompletion.updateFromConfig(getDevices(true), getFolders());
                updateDebugFacilitiesCache();
                Log.v(TAG, "Reading config from REST completed.");
                mOnApiAvailableListener.onApiAvailable();
            }

            @Override
            public void onInitFailure(String reason) {
                if (mShutdown.get()) {
                    return;
                }
                Log.e(TAG, "Authenticated REST initialization failed: " + reason);
                if (mOnApiInitFailedListener != null) {
                    mOnApiInitFailedListener.onApiInitFailed(reason);
                }
            }
        };
        return new RestApiInitCoordinator(transport, scheduler, completion);
    }

    /**
     * Gets local device ID, syncthing version and config, then calls {@link OnApiAvailableListener}
     * (or {@link OnApiInitFailedListener} after bounded retries are exhausted).
     */
    public void readConfigFromRestApi() {
        if (mShutdown.get()) {
            return;
        }
        Log.v(TAG, "Reading config from REST ...");
        mInitCoordinator.start();
    }

    public void reloadConfig() {
        if (mShutdown.get()) {
            return;
        }
        new GetRequest(mContext, mUrl, GetRequest.URI_CONFIG, mApiKey, null,
                this::onReloadConfigComplete, null, mRequestTag, 5);
    }

    private void onReloadConfigComplete(String result) {
        if (mShutdown.get()) {
            return;
        }
        Config parsed = RestApiInitCoordinator.parseConfig(result, mLocalDeviceId);
        if (parsed == null) {
            Log.w(TAG, "onReloadConfigComplete: Ignoring malformed config response");
            return;
        }
        synchronized (mConfigLock) {
            mConfig = parsed;
        }
        Log.v(TAG, "onReloadConfigComplete: Successfully parsed configuration.");
        if (BuildConfig.DEBUG) {
            Log.v(TAG, "mConfig.remoteIgnoredDevices = " + new Gson().toJson(parsed.remoteIgnoredDevices));
        }

        // Update cached device and folder information stored in the mCompletion model.
        mCompletion.updateFromConfig(getDevices(true), getFolders());
    }

    /**
     * Strictly parses the Syncthing v2 {@code /rest/system/loglevels} response and returns the
     * package names under {@code "packages"}, or {@code null} if the JSON is malformed/lenient,
     * missing {@code "packages"}, empty, or contains any blank package name or non-string value.
     */
    static Set<String> parseLogLevelPackages(String jsonResult) {
        JsonObject root = StrictJson.parseObject(jsonResult);
        if (root == null) {
            return null;
        }
        JsonElement packagesElement = root.get("packages");
        if (packagesElement == null || !packagesElement.isJsonObject()) {
            return null;
        }
        JsonObject jsonPackages = packagesElement.getAsJsonObject();
        if (jsonPackages.size() == 0) {
            return null;
        }
        Set<String> packages = new HashSet<>();
        for (Map.Entry<String, JsonElement> entry : jsonPackages.entrySet()) {
            String packageName = entry.getKey();
            JsonElement value = entry.getValue();
            if (packageName == null || packageName.isEmpty() || !packageName.equals(packageName.trim())) {
                return null;
            }
            if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
                return null;
            }
            packages.add(packageName);
        }
        return packages.isEmpty() ? null : packages;
    }

    /**
     * Parses and stores log-level packages only if the owner is still active and the payload is
     * valid, preserving the previous cached packages and binary version on any rejected payload
     * or stale callback after shutdown.
     */
    static boolean applyLogLevelPackagesIfValid(String jsonResult, String binaryVersion, LogLevelCacheStore store) {
        return applyLogLevelPackagesIfValid(jsonResult, binaryVersion, store, () -> true);
    }

    static boolean applyLogLevelPackagesIfValid(
            String jsonResult,
            String binaryVersion,
            LogLevelCacheStore store,
            ActiveGuard activeGuard) {
        if (activeGuard == null || !activeGuard.isActive()) {
            return false;
        }
        if (binaryVersion == null || binaryVersion.isEmpty() || store == null) {
            return false;
        }
        Set<String> facilitiesToStore = parseLogLevelPackages(jsonResult);
        if (facilitiesToStore == null || !activeGuard.isActive()) {
            return false;
        }
        store.save(facilitiesToStore, binaryVersion);
        return true;
    }

    /**
     * Queries debug facilities available from the currently running syncthing binary
     * if the syncthing binary version changed. First launch of the binary is also
     * considered as a version change.
     * Precondition: {@link #mVersion} read from REST
     */
    private void updateDebugFacilitiesCache() {
        if (mShutdown.get()) {
            return;
        }
        final SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(mContext);
        final LogLevelCacheStore store = new LogLevelCacheStore() {
            @Override
            public String getLastBinaryVersion() {
                return prefs.getString(PREF_LAST_BINARY_VERSION, "");
            }

            @Override
            public void save(Set<String> packages, String binaryVersion) {
                prefs.edit()
                        .putStringSet(Constants.PREF_DEBUG_FACILITIES_AVAILABLE, packages)
                        .putString(PREF_LAST_BINARY_VERSION, binaryVersion)
                        .apply();
            }
        };
        final String targetVersion = mVersion;
        if (!targetVersion.equals(store.getLastBinaryVersion())) {
            // First binary launch or binary upgraded case.
            new GetRequest(mContext, mUrl, GetRequest.URI_LOGLEVELS, mApiKey, null, result -> {
                if (!applyLogLevelPackagesIfValid(result, targetVersion, store, () -> !mShutdown.get())) {
                    if (!mShutdown.get()) {
                        Log.w(TAG, "updateDebugFacilitiesCache: Rejected invalid log level packages payload");
                    }
                }
            }, null, mRequestTag, 0);
        }
    }

    /**
     * Permanently ignore a device when it tries to connect.
     * Ignored devices will not trigger the "DeviceRejected" event
     * in {@link EventProcessor#onEvent}.
     */
    public void ignoreDevice(String deviceId, String deviceName, String deviceAddress) {
        synchronized (mConfigLock) {
            // Check if the device has already been ignored.
            for (RemoteIgnoredDevice remoteIgnoredDevice : mConfig.remoteIgnoredDevices) {
                if (deviceId.equals(remoteIgnoredDevice.deviceID)) {
                    // Device already ignored.
                    Log.d(TAG, "Device already ignored [" + deviceId + "]");
                    return;
                }
            }

            RemoteIgnoredDevice remoteIgnoredDevice = new RemoteIgnoredDevice();
            remoteIgnoredDevice.deviceID = deviceId;
            remoteIgnoredDevice.address = deviceAddress;
            remoteIgnoredDevice.name = deviceName;
            remoteIgnoredDevice.time = dateFormat.format(new Date());
            mConfig.remoteIgnoredDevices.add(remoteIgnoredDevice);
            sendConfig();
            Log.d(TAG, "Ignored device [" + deviceId + "]");
        }
    }

    /**
     * Permanently ignore a folder share request.
     * Ignored folders will not trigger the "FolderRejected" event
     * in {@link EventProcessor#onEvent}.
     */
    public void ignoreFolder(String deviceId, String folderId, String folderLabel) {
        synchronized (mConfigLock) {
            for (Device device : mConfig.devices) {
                if (deviceId.equals(device.deviceID)) {
                    /**
                     * Check if the folder has already been ignored.
                     */
                    for (IgnoredFolder ignoredFolder : device.ignoredFolders) {
                        if (folderId.equals(ignoredFolder.id)) {
                            // Folder already ignored.
                            Log.d(TAG, "Folder [" + folderId + "] already ignored on device [" + deviceId + "]");
                            return;
                        }
                    }

                    /**
                     * Ignore folder by moving its corresponding "pendingFolder" entry to
                     * a newly created "ignoredFolder" entry.
                     */
                    IgnoredFolder ignoredFolder = new IgnoredFolder();
                    ignoredFolder.id = folderId;
                    ignoredFolder.label = folderLabel;
                    ignoredFolder.time = dateFormat.format(new Date());
                    device.ignoredFolders.add(ignoredFolder);
                    if (BuildConfig.DEBUG) {
                        Log.v(TAG, "device.ignoredFolders = " + new Gson().toJson(device.ignoredFolders));
                    }
                    sendConfig();
                    Log.d(TAG, "Ignored folder [" + folderId + "] announced by device [" + deviceId + "]");

                    // Given deviceId handled.
                    break;
                }
            }
        }
    }

    /**
     * Undo ignoring devices and folders.
     */
    public void undoIgnoredDevicesAndFolders() {
        Log.d(TAG, "Undo ignoring devices and folders ...");
        synchronized (mConfigLock) {
            mConfig.remoteIgnoredDevices.clear();
            for (Device device : mConfig.devices) {
                device.ignoredFolders.clear();
            }
        }
    }

    /**
     * Override folder changes. This is the same as hitting
     * the "override changes" button from the web UI.
     */
    public void overrideChanges(String folderId) {
        Log.d(TAG, "overrideChanges '" + folderId + "'");
        new PostRequest(mContext, mUrl, PostRequest.URI_DB_OVERRIDE, mApiKey,
            ImmutableMap.of("folder", folderId), null);
    }

    /**
     * Sends current config to Syncthing.
     * Will result in a "ConfigSaved" event.
     * EventProcessor will trigger this.reloadConfig().
     */
    private void sendConfig() {
        String jsonConfig;
        synchronized (mConfigLock) {
            jsonConfig = new Gson().toJson(mConfig);
        }
        new PostConfigRequest(mContext, mUrl, mApiKey, jsonConfig, null);
        mOnConfigChangedListener.onConfigChanged();
    }

    /**
     * Sends current config and restarts Syncthing.
     */
    public void saveConfigAndRestart() {
        String jsonConfig;
        synchronized (mConfigLock) {
            jsonConfig = new Gson().toJson(mConfig);
        }
        new PostConfigRequest(mContext, mUrl, mApiKey, jsonConfig, result -> {
            Intent intent = new Intent(mContext, SyncthingService.class)
                    .setAction(SyncthingService.ACTION_RESTART);
            mContext.startService(intent);
        });
        mOnConfigChangedListener.onConfigChanged();
    }

    public void shutdown() {
        mShutdown.set(true);
        mInitCoordinator.cancel();
        ApiRequest.cancelRequestsByTag(mRequestTag);
        mNotificationHandler.cancelRestartNotification();
    }

    /**
     * Returns the version name, or a (text) error message on failure.
     */
    public String getVersion() {
        return mVersion;
    }

    public List<Folder> getFolders() {
        List<Folder> folders;
        synchronized (mConfigLock) {
            folders = deepCopy(mConfig.folders, new TypeToken<List<Folder>>(){}.getType());
        }
        Collections.sort(folders, FOLDERS_COMPARATOR);
        return folders;
    }

    /**
     * This is only used for new folder creation, see {@link FolderActivity}.
     */
    public void createFolder(Folder folder) {
        synchronized (mConfigLock) {
            // Add the new folder to the model.
            mConfig.folders.add(folder);
            // Send model changes to syncthing, does not require a restart.
            sendConfig();
        }
    }

    public void updateFolder(Folder newFolder) {
        synchronized (mConfigLock) {
            removeFolderInternal(newFolder.id);
            mConfig.folders.add(newFolder);
            sendConfig();
        }
    }

    public void removeFolder(String id) {
        synchronized (mConfigLock) {
            removeFolderInternal(id);
            // mCompletion will be updated after the ConfigSaved event.
            sendConfig();
            // Remove saved data from share activity for this folder.
        }
        PreferenceManager.getDefaultSharedPreferences(mContext).edit()
                .remove(ShareActivity.PREF_FOLDER_SAVED_SUBDIRECTORY+id)
                .apply();
    }

    private void removeFolderInternal(String id) {
        synchronized (mConfigLock) {
            Iterator<Folder> it = mConfig.folders.iterator();
            while (it.hasNext()) {
                Folder f = it.next();
                if (f.id.equals(id)) {
                    it.remove();
                    break;
                }
            }
        }
    }

    /**
     * Returns a list of all existing devices.
     *
     * @param includeLocal True if the local device should be included in the result.
     */
    public List<Device> getDevices(boolean includeLocal) {
        List<Device> devices;
        synchronized (mConfigLock) {
            devices = deepCopy(mConfig.devices, new TypeToken<List<Device>>(){}.getType());
        }

        Iterator<Device> it = devices.iterator();
        while (it.hasNext()) {
            Device device = it.next();
            boolean isLocalDevice = Objects.equal(mLocalDeviceId, device.deviceID);
            if (!includeLocal && isLocalDevice) {
                it.remove();
                break;
            }
        }
        return devices;
    }

    public Device getLocalDevice() {
        List<Device> devices = getDevices(true);
        if (devices.isEmpty()) {
            throw new RuntimeException("RestApi.getLocalDevice: devices is empty.");
        }
        Log.v(TAG, "getLocalDevice: Looking for local device ID " + mLocalDeviceId);
        for (Device d : devices) {
            if (d.deviceID.equals(mLocalDeviceId)) {
                return deepCopy(d, Device.class);
            }
        }
        throw new RuntimeException("RestApi.getLocalDevice: Failed to get the local device crucial to continuing execution.");
    }

    public void addDevice(Device device, OnResultListener1<String> errorListener) {
        normalizeDeviceId(device.deviceID, normalizedId -> {
            synchronized (mConfigLock) {
                mConfig.devices.add(device);
                sendConfig();
            }
        }, errorListener);
    }

    public void editDevice(Device newDevice) {
        synchronized (mConfigLock) {
            removeDeviceInternal(newDevice.deviceID);
            mConfig.devices.add(newDevice);
            sendConfig();
        }
    }

    public void removeDevice(String deviceId) {
        synchronized (mConfigLock) {
            removeDeviceInternal(deviceId);
            // mCompletion will be updated after the ConfigSaved event.
            sendConfig();
        }
    }

    private void removeDeviceInternal(String deviceId) {
        synchronized (mConfigLock) {
            Iterator<Device> it = mConfig.devices.iterator();
            while (it.hasNext()) {
                Device d = it.next();
                if (d.deviceID.equals(deviceId)) {
                    it.remove();
                    break;
                }
            }
        }
    }

    public Options getOptions() {
        synchronized (mConfigLock) {
            return deepCopy(mConfig.options, Options.class);
        }
    }

    public Config.Gui getGui() {
        synchronized (mConfigLock) {
            return deepCopy(mConfig.gui, Config.Gui.class);
        }
    }

    public void editSettings(Config.Gui newGui, Options newOptions) {
        synchronized (mConfigLock) {
            mConfig.gui = newGui;
            mConfig.options = newOptions;
        }
    }

    /**
     * Returns a deep copy of object.
     *
     * This method uses Gson and only works with objects that can be converted with Gson.
     */
    private <T> T deepCopy(T object, Type type) {
        Gson gson = new Gson();
        return gson.fromJson(gson.toJson(object, type), type);
    }

    /**
     * Requests and parses information about current system status and resource usage.
     */
    public void getSystemInfo(OnResultListener1<SystemInfo> listener) {
        new GetRequest(mContext, mUrl, GetRequest.URI_SYSTEM, mApiKey, null, result ->
                listener.onResult(new Gson().fromJson(result, SystemInfo.class)));
    }

    public boolean isConfigLoaded() {
        synchronized(mConfigLock) {
            return mConfig != null;
        }
    }

    /**
     * Requests and parses system version information.
     */
    public void getSystemVersion(OnResultListener1<SystemVersion> listener) {
        new GetRequest(mContext, mUrl, GetRequest.URI_VERSION, mApiKey, null, result -> {
            SystemVersion systemVersion = new Gson().fromJson(result, SystemVersion.class);
            listener.onResult(systemVersion);
        });
    }

    /**
     * Returns connection info for the local device and all connected devices.
     */
    public void getConnections(final OnResultListener1<Connections> listener) {
        new GetRequest(mContext, mUrl, GetRequest.URI_CONNECTIONS, mApiKey, null, result -> {
            Long now = System.currentTimeMillis();
            Long msElapsed = now - mPreviousConnectionTime;
            if (msElapsed < Constants.GUI_UPDATE_INTERVAL) {
                listener.onResult(deepCopy(mPreviousConnections.get(), Connections.class));
                return;
            }

            mPreviousConnectionTime = now;
            Connections connections = new Gson().fromJson(result, Connections.class);
            for (Map.Entry<String, Connections.Connection> e : connections.connections.entrySet()) {
                e.getValue().completion = mCompletion.getDeviceCompletion(e.getKey());

                Connections.Connection prev =
                        (mPreviousConnections.isPresent() && mPreviousConnections.get().connections.containsKey(e.getKey()))
                                ? mPreviousConnections.get().connections.get(e.getKey())
                                : new Connections.Connection();
                e.getValue().setTransferRate(prev, msElapsed);
            }
            Connections.Connection prev =
                    mPreviousConnections.transform(c -> c.total).or(new Connections.Connection());
            connections.total.setTransferRate(prev, msElapsed);
            mPreviousConnections = Optional.of(connections);
            listener.onResult(deepCopy(connections, Connections.class));
        });
    }

    /**
     * Returns status information about the folder with the given id.
     */
    public void getFolderStatus(final String folderId, final OnResultListener2<String, FolderStatus> listener) {
        new GetRequest(mContext, mUrl, GetRequest.URI_STATUS, mApiKey,
                    ImmutableMap.of("folder", folderId), result -> {
            FolderStatus m = new Gson().fromJson(result, FolderStatus.class);
            mCachedFolderStatuses.put(folderId, m);
            listener.onResult(folderId, m);
        });
    }

    /**
     * Listener for {@link #getEvents}.
     */
    public interface OnReceiveEventListener {
        /**
         * Called for each event.
         */
        void onEvent(Event event);

        /**
         * Called after all available events have been processed.
         * @param lastId The id of the last event processed. Should be used as a starting point for
         *               the next round of event processing.
         */
        void onDone(long lastId);
    }

    /**
     * Retrieves the events that have accumulated since the given event id.
     *
     * The OnReceiveEventListeners onEvent method is called for each event.
     */
    public final void getEvents(final long sinceId, final long limit, final OnReceiveEventListener listener) {
        Map<String, String> params =
                ImmutableMap.of("since", String.valueOf(sinceId), "limit", String.valueOf(limit));
        new GetRequest(mContext, mUrl, GetRequest.URI_EVENTS, mApiKey, params, result -> {
            JsonArray jsonEvents = new JsonParser().parse(result).getAsJsonArray();
            long lastId = 0;

            for (int i = 0; i < jsonEvents.size(); i++) {
                JsonElement json = jsonEvents.get(i);
                Event event = new Gson().fromJson(json, Event.class);

                if (lastId < event.id)
                    lastId = event.id;

                listener.onEvent(event);
            }

            listener.onDone(lastId);
        });
    }

    /**
     * Normalizes a given device ID.
     */
    private void normalizeDeviceId(String id, OnResultListener1<String> listener,
                                   OnResultListener1<String> errorListener) {
        new GetRequest(mContext, mUrl, GetRequest.URI_DEVICEID, mApiKey,
                ImmutableMap.of("id", id), result -> {
            JsonObject json = new JsonParser().parse(result).getAsJsonObject();
            JsonElement normalizedId = json.get("id");
            JsonElement error = json.get("error");
            if (normalizedId != null)
                listener.onResult(normalizedId.getAsString());
            if (error != null)
                errorListener.onResult(error.getAsString());
        });
    }


    /**
     * Updates cached folder and device completion info according to event data.
     */
    public void setCompletionInfo(String deviceId, String folderId, CompletionInfo completionInfo) {
        mCompletion.setCompletionInfo(deviceId, folderId, completionInfo);
    }

    /**
     * Returns prettyfied usage report.
     */
    public void getUsageReport(final OnResultListener1<String> listener) {
        new GetRequest(mContext, mUrl, GetRequest.URI_REPORT, mApiKey, null, result -> {
            JsonElement json = new JsonParser().parse(result);
            Gson gson = new GsonBuilder().setPrettyPrinting().create();
            listener.onResult(gson.toJson(json));
        });
    }

    public URL getUrl() {
        return mUrl;
    }

    public Boolean isUsageReportingDecided() {
        Options options = getOptions();
        if (options == null) {
            Log.e(TAG, "isUsageReportingDecided called while options == null");
            return true;
        }
        return options.isUsageReportingDecided(mUrVersionMax);
    }

    public void setUsageReporting(Boolean acceptUsageReporting) {
        Options options = getOptions();
        if (options == null) {
            Log.e(TAG, "setUsageReporting called while options == null");
            return;
        }
        options.urAccepted = acceptUsageReporting ? mUrVersionMax : Options.USAGE_REPORTING_DENIED;
        synchronized (mConfigLock) {
            mConfig.options = options;
        }
    }

}
