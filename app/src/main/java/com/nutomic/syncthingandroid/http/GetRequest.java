package com.nutomic.syncthingandroid.http;

import android.content.Context;
import android.net.Uri;
import androidx.annotation.Nullable;

import com.android.volley.Request;
import com.google.common.base.Optional;

import java.net.URL;
import java.util.Collections;
import java.util.Map;

/**
 * Performs a GET request to the Syncthing API
 */
public class GetRequest extends ApiRequest {

    public static final String URI_CONFIG      = "/rest/system/config";
    public static final String URI_LOGLEVELS   = "/rest/system/loglevels";
    public static final String URI_VERSION     = "/rest/system/version";
    public static final String URI_SYSTEM      = "/rest/system/status";
    public static final String URI_CONNECTIONS = "/rest/system/connections";
    public static final String URI_STATUS      = "/rest/db/status";
    public static final String URI_DEVICEID    = "/rest/svc/deviceid";
    public static final String URI_REPORT      = "/rest/svc/report";
    public static final String URI_EVENTS      = "/rest/events";

    public GetRequest(Context context, URL url, String path, String apiKey,
                      @Nullable Map<String, String> params, OnSuccessListener listener) {
        this(context, url, path, apiKey, params, listener, null);
    }

    public GetRequest(Context context, URL url, String path, String apiKey,
                      @Nullable Map<String, String> params, OnSuccessListener listener,
                      @Nullable OnErrorListener errorListener) {
        this(context, url, path, apiKey, params, listener, errorListener, null, 5);
    }

    public GetRequest(Context context, URL url, String path, String apiKey,
                      @Nullable Map<String, String> params, OnSuccessListener listener,
                      @Nullable OnErrorListener errorListener,
                      @Nullable Object requestTag, int maxVolleyRetries) {
        super(context, url, path, apiKey);
        Map<String, String> safeParams = Optional.fromNullable(params).or(Collections.emptyMap());
        Uri uri = buildUri(safeParams);
        connect(Request.Method.GET, uri, null, listener, errorListener, requestTag, maxVolleyRetries);
    }

}
