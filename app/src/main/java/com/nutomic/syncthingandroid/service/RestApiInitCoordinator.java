package com.nutomic.syncthingandroid.service;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.nutomic.syncthingandroid.http.StrictJson;
import com.nutomic.syncthingandroid.model.Config;
import com.nutomic.syncthingandroid.model.SystemInfo;

import java.util.ArrayList;

/**
 * Coordinates the three authenticated startup REST requests ({@code /rest/system/version},
 * {@code /rest/system/config}, and {@code /rest/system/status}) with strict JSON validation,
 * bounded exponential-backoff retries, generation gating against superseded startups, and
 * explicit terminal success/failure delivery.
 */
final class RestApiInitCoordinator {

    static final int DEFAULT_MAX_RETRIES = 5;
    static final long DEFAULT_INITIAL_BACKOFF_MS = 250L;

    interface ResponseCallback {
        void onResponse(String body);
        void onError(String reason);
    }

    interface Transport {
        void fetchVersion(ResponseCallback callback);
        void fetchConfig(ResponseCallback callback);
        void fetchSystemInfo(ResponseCallback callback);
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
    private int mWaveId;
    private boolean mActive;
    private boolean mCancelled;
    private int mRetryCount;
    private boolean mRetryScheduled;

    private String mVersion;
    private Config mConfig;
    private SystemInfo mSystemInfo;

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
        if (ver == null || !ver.isJsonPrimitive() || !ver.getAsJsonPrimitive().isString()) {
            return null;
        }
        String value = ver.getAsString().trim();
        return value.isEmpty() ? null : value;
    }

    static Config parseConfig(String body) {
        JsonObject obj = StrictJson.parseObject(body);
        if (obj == null) {
            return null;
        }
        try {
            Config cfg = new Gson().fromJson(obj, Config.class);
            if (cfg == null
                    || cfg.devices == null
                    || cfg.folders == null
                    || cfg.gui == null
                    || cfg.options == null) {
                return null;
            }
            if (cfg.remoteIgnoredDevices == null) {
                cfg.remoteIgnoredDevices = new ArrayList<>();
            }
            return cfg;
        } catch (Exception e) {
            return null;
        }
    }

    static SystemInfo parseSystemInfo(String body) {
        JsonObject obj = StrictJson.parseObject(body);
        if (obj == null) {
            return null;
        }
        try {
            SystemInfo info = new Gson().fromJson(obj, SystemInfo.class);
            if (info == null || info.myID == null || info.myID.trim().isEmpty()) {
                return null;
            }
            return info;
        } catch (Exception e) {
            return null;
        }
    }

    void start() {
        final long gen;
        synchronized (mLock) {
            mGeneration++;
            mWaveId = 0;
            gen = mGeneration;
            mActive = true;
            mCancelled = false;
            mRetryCount = 0;
            mRetryScheduled = false;
            mVersion = null;
            mConfig = null;
            mSystemInfo = null;
        }
        mScheduler.cancelAll();
        dispatchMissingRequests(gen);
    }

    void cancel() {
        synchronized (mLock) {
            mGeneration++;
            mActive = false;
            mCancelled = true;
            mRetryScheduled = false;
        }
        mScheduler.cancelAll();
    }

    private void dispatchMissingRequests(final long gen) {
        final int waveId;
        final boolean needVersion;
        final boolean needConfig;
        final boolean needSystemInfo;
        synchronized (mLock) {
            if (!isCurrentAttemptLocked(gen)) {
                return;
            }
            mWaveId++;
            waveId = mWaveId;
            mRetryScheduled = false;
            needVersion = (mVersion == null);
            needConfig = (mConfig == null);
            needSystemInfo = (mSystemInfo == null);
        }

        if (needVersion) {
            mTransport.fetchVersion(new ResponseCallback() {
                @Override
                public void onResponse(String body) {
                    String parsed = parseVersion(body);
                    if (parsed == null) {
                        handleAttemptError(gen, waveId, "Invalid /rest/system/version response");
                        return;
                    }
                    handleVersionSuccess(gen, parsed);
                }

                @Override
                public void onError(String reason) {
                    handleAttemptError(gen, waveId, "/rest/system/version failed: " + reason);
                }
            });
        }

        if (needConfig) {
            mTransport.fetchConfig(new ResponseCallback() {
                @Override
                public void onResponse(String body) {
                    Config parsed = parseConfig(body);
                    if (parsed == null) {
                        handleAttemptError(gen, waveId, "Invalid /rest/system/config response");
                        return;
                    }
                    handleConfigSuccess(gen, parsed);
                }

                @Override
                public void onError(String reason) {
                    handleAttemptError(gen, waveId, "/rest/system/config failed: " + reason);
                }
            });
        }

        if (needSystemInfo) {
            mTransport.fetchSystemInfo(new ResponseCallback() {
                @Override
                public void onResponse(String body) {
                    SystemInfo parsed = parseSystemInfo(body);
                    if (parsed == null) {
                        handleAttemptError(gen, waveId, "Invalid /rest/system/status response");
                        return;
                    }
                    handleSystemInfoSuccess(gen, parsed);
                }

                @Override
                public void onError(String reason) {
                    handleAttemptError(gen, waveId, "/rest/system/status failed: " + reason);
                }
            });
        }
    }

    private boolean isCurrentAttemptLocked(long gen) {
        return mActive && !mCancelled && mGeneration == gen;
    }

    private void handleVersionSuccess(long gen, String version) {
        String readyVersion = null;
        Config readyConfig = null;
        SystemInfo readyInfo = null;
        synchronized (mLock) {
            if (!isCurrentAttemptLocked(gen)) {
                return;
            }
            mVersion = version;
            if (mVersion != null && mConfig != null && mSystemInfo != null) {
                mActive = false;
                readyVersion = mVersion;
                readyConfig = mConfig;
                readyInfo = mSystemInfo;
            }
        }
        if (readyVersion != null) {
            mScheduler.cancelAll();
            mListener.onInitSuccess(readyVersion, readyConfig, readyInfo);
        }
    }

    private void handleConfigSuccess(long gen, Config config) {
        String readyVersion = null;
        Config readyConfig = null;
        SystemInfo readyInfo = null;
        synchronized (mLock) {
            if (!isCurrentAttemptLocked(gen)) {
                return;
            }
            mConfig = config;
            if (mVersion != null && mConfig != null && mSystemInfo != null) {
                mActive = false;
                readyVersion = mVersion;
                readyConfig = mConfig;
                readyInfo = mSystemInfo;
            }
        }
        if (readyVersion != null) {
            mScheduler.cancelAll();
            mListener.onInitSuccess(readyVersion, readyConfig, readyInfo);
        }
    }

    private void handleSystemInfoSuccess(long gen, SystemInfo info) {
        String readyVersion = null;
        Config readyConfig = null;
        SystemInfo readyInfo = null;
        synchronized (mLock) {
            if (!isCurrentAttemptLocked(gen)) {
                return;
            }
            mSystemInfo = info;
            if (mVersion != null && mConfig != null && mSystemInfo != null) {
                mActive = false;
                readyVersion = mVersion;
                readyConfig = mConfig;
                readyInfo = mSystemInfo;
            }
        }
        if (readyVersion != null) {
            mScheduler.cancelAll();
            mListener.onInitSuccess(readyVersion, readyConfig, readyInfo);
        }
    }

    private void handleAttemptError(final long gen, final int waveId, final String reason) {
        boolean scheduleRetry = false;
        boolean terminalFailure = false;
        long delayMs = 0L;
        synchronized (mLock) {
            if (!isCurrentAttemptLocked(gen) || mWaveId != waveId) {
                return;
            }
            if (mRetryScheduled) {
                // Another request in the same wave already scheduled the retry.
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
            }
        }
        if (scheduleRetry) {
            mScheduler.schedule(() -> dispatchMissingRequests(gen), delayMs);
        } else if (terminalFailure) {
            mScheduler.cancelAll();
            mListener.onInitFailure(reason);
        }
    }
}
