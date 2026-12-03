package com.nutomic.syncthingandroid.http;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.util.Log;

import com.android.volley.Request;
import com.android.volley.VolleyError;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.net.ConnectException;
import java.net.URL;
import java.util.Collections;

/**
 * Polls Syncthing's unauthenticated health endpoint until it reports {@code {"status":"OK"}}.
 */
public class PollWebGuiAvailableTask extends ApiRequest {

    private static final String TAG = "PollWebGuiAvailableTask";
    public static final String URI_HEALTH = "/rest/noauth/health";
    /**
     * Interval in ms, at which connections to the web gui are performed on first start
     * to find out if it's online.
     */
    private static final long WEB_GUI_POLL_INTERVAL = 100;

    private final Handler mHandler = new Handler();

    private OnSuccessListener mListener;

    private Integer logIncidence = 0;

    /**
     * Object that must be locked upon accessing mListener
     */
    private final Object mListenerLock = new Object();
    private final Object mRequestTag = new Object();

    public PollWebGuiAvailableTask(Context context, URL url, String apiKey,
                                   OnSuccessListener listener) {
        // /rest/noauth/health requires no credential; omit X-API-Key before readiness.
        super(context, url, URI_HEALTH, null);
        Log.i(TAG, "Starting to poll for web gui availability");
        mListener = listener;
        performRequest();
    }

    /**
     * Returns true only when the response body is a strict, complete JSON object with
     * string {@code "status": "OK"}. Plain-text 200 responses (such as Syncthing v2's
     * database migration listener), HTML, lenient/unquoted JSON, or trailing garbage
     * return false so readiness polling continues.
     */
    static boolean isHealthResponseOk(String responseBody) {
        JsonObject obj = StrictJson.parseObject(responseBody);
        if (obj == null) {
            return false;
        }
        JsonElement statusElement = obj.get("status");
        if (statusElement == null
                || !statusElement.isJsonPrimitive()
                || !statusElement.getAsJsonPrimitive().isString()) {
            return false;
        }
        return "OK".equals(statusElement.getAsString());
    }

    public void cancelRequestsAndCallback() {
        synchronized (mListenerLock) {
            mListener = null;
        }
        mHandler.removeCallbacksAndMessages(null);
        cancel();
        ApiRequest.cancelRequestsByTag(mRequestTag);
    }

    private void performRequest() {
        Uri uri = buildUri(Collections.emptyMap());
        connect(Request.Method.GET, uri, null, this::onSuccess, this::onError, mRequestTag, 0);
    }

    private void onSuccess(String result) {
        if (!isHealthResponseOk(result)) {
            synchronized (mListenerLock) {
                if (mListener == null) {
                    Log.v(TAG, "Cancelled callback and outstanding requests");
                    return;
                }
                logIncidence++;
                if (logIncidence == 1 || logIncidence % 10 == 0) {
                    Log.v(TAG, "Web GUI health endpoint not ready yet ... (" + logIncidence + ")");
                }
                mHandler.postDelayed(this::performRequest, WEB_GUI_POLL_INTERVAL);
            }
            return;
        }

        synchronized (mListenerLock) {
            if (mListener != null) {
                OnSuccessListener listener = mListener;
                mListener = null;
                listener.onSuccess(result);
            } else {
                Log.v(TAG, "Cancelled callback and outstanding requests");
            }
        }
    }

    private void onError(VolleyError error) {
        synchronized (mListenerLock) {
            if (mListener == null) {
                Log.v(TAG, "Cancelled callback and outstanding requests");
                return;
            }
            mHandler.postDelayed(this::performRequest, WEB_GUI_POLL_INTERVAL);
        }

        Throwable cause = error.getCause();
        if (cause == null || cause.getClass().equals(ConnectException.class)) {
            // Reduce lag caused by massively logging the same line while waiting.
            logIncidence++;
            if (logIncidence == 1 || logIncidence % 10 == 0) {
                Log.v(TAG, "Polling web gui ... (" + logIncidence + ")");
            }
        } else {
            Log.w(TAG, "Unexpected error while polling web gui", error);
        }
    }

}
