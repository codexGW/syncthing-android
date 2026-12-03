package com.nutomic.syncthingandroid.http;

import android.content.Context;
import android.net.Uri;
import androidx.annotation.Nullable;

import com.android.volley.Request;

import java.net.URL;
import java.util.Collections;
import java.util.List;

/**
 * Performs lossless Syncthing v2 {@code /rest/config} API requests (GET, POST, PUT, PATCH, DELETE)
 * with explicit URL path-segment encoding, UTF-8 JSON Content-Type on write bodies, owner-tag
 * cancellation, explicit error delivery, and zero hidden Volley retries.
 */
public class ConfigRequest extends ApiRequest {

    public static final String URI_CONFIG         = "/rest/config";
    public static final String URI_FOLDERS        = "/rest/config/folders";
    public static final String URI_DEFAULT_FOLDER = "/rest/config/defaults/folder";
    public static final String URI_DEVICES        = "/rest/config/devices";
    public static final String URI_OPTIONS        = "/rest/config/options";
    public static final String URI_GUI            = "/rest/config/gui";

    public static final String CONTENT_TYPE_JSON = "application/json; charset=utf-8";

    public ConfigRequest(
            Context context,
            URL url,
            int method,
            String basePath,
            String apiKey,
            @Nullable String jsonBody,
            @Nullable OnSuccessListener listener,
            @Nullable OnErrorListener errorListener,
            @Nullable Object requestTag) {
        this(context, url, method, basePath, null, apiKey, jsonBody, listener, errorListener, requestTag);
    }

    public ConfigRequest(
            Context context,
            URL url,
            int method,
            String basePath,
            @Nullable List<String> pathSegments,
            String apiKey,
            @Nullable String jsonBody,
            @Nullable OnSuccessListener listener,
            @Nullable OnErrorListener errorListener,
            @Nullable Object requestTag) {
        super(context, url, basePath, apiKey);
        validateMethod(method);
        Uri uri = buildUri(pathSegments, Collections.emptyMap());
        String contentType = jsonBody != null ? CONTENT_TYPE_JSON : null;
        connect(method, uri, jsonBody, contentType, listener, errorListener, requestTag, 0);
    }

    private static void validateMethod(int method) {
        switch (method) {
            case Request.Method.GET:
            case Request.Method.POST:
            case Request.Method.PUT:
            case Request.Method.PATCH:
            case Request.Method.DELETE:
                return;
            default:
                throw new IllegalArgumentException("Unsupported ConfigRequest HTTP method: " + method);
        }
    }
}
