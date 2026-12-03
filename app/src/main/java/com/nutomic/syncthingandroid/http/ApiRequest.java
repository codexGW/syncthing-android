package com.nutomic.syncthingandroid.http;


import android.content.Context;
import android.graphics.Bitmap;
import android.net.Uri;
import androidx.annotation.Nullable;
import android.util.Log;
import android.widget.ImageView;

import com.android.volley.AuthFailureError;
import com.android.volley.DefaultRetryPolicy;
import com.android.volley.NetworkResponse;
import com.android.volley.Request;
import com.android.volley.RequestQueue;
import com.android.volley.Response;
import com.android.volley.VolleyError;
import com.android.volley.toolbox.HttpHeaderParser;
import com.android.volley.toolbox.HurlStack;
import com.android.volley.toolbox.ImageRequest;
import com.android.volley.toolbox.StringRequest;
import com.android.volley.toolbox.Volley;
import com.google.common.collect.ImmutableMap;
import com.nutomic.syncthingandroid.service.Constants;

import java.io.File;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.security.KeyManagementException;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;

public abstract class ApiRequest {

    private static final String TAG = "ApiRequest";

    /**
     * The name of the HTTP header used for the syncthing API key.
     */
    private static final String HEADER_API_KEY = "X-API-Key";

    public interface OnSuccessListener {
        void onSuccess(String result);
    }

    public interface OnImageSuccessListener {
        void onImageSuccess(Bitmap result);
    }

    public interface OnErrorListener {
        void onError(VolleyError error);
    }

    private static volatile RequestQueue sVolleyQueue;

    private RequestQueue getVolleyQueue() {
        RequestQueue queue = sVolleyQueue;
        if (queue == null) {
            synchronized (ApiRequest.class) {
                queue = sVolleyQueue;
                if (queue == null) {
                    Context context = mContext.getApplicationContext();
                    queue = Volley.newRequestQueue(context, new NetworkStack());
                    sVolleyQueue = queue;
                }
            }
        }
        return queue;
    }

    /**
     * Cancels all queued or in-flight Volley requests bearing {@code tag}.
     */
    public static void cancelRequestsByTag(@Nullable Object tag) {
        RequestQueue queue = sVolleyQueue;
        if (queue != null && tag != null) {
            queue.cancelAll(tag);
        }
    }

    private final Context mContext;
    private final URL mUrl;
    private final String mPath;
    private final String mApiKey;
    private volatile @Nullable Request<?> mActiveRequest;

    public void cancel() {
        Request<?> req = mActiveRequest;
        if (req != null) {
            req.cancel();
        }
    }

    ApiRequest(Context context, URL url, String path, String apiKey) {
        mContext = context;
        mUrl           = url;
        mPath          = path;
        mApiKey        = apiKey;
    }

    Uri buildUri(Map<String, String> params) {
        return buildUri(null, params);
    }

    Uri buildUri(@Nullable List<String> extraPathSegments, @Nullable Map<String, String> params) {
        Uri.Builder uriBuilder = Uri.parse(mUrl.toString())
                .buildUpon()
                .path(mPath);
        if (extraPathSegments != null) {
            for (String segment : extraPathSegments) {
                uriBuilder.appendPath(segment);
            }
        }
        if (params != null) {
            for (Map.Entry<String, String> entry : params.entrySet()) {
                uriBuilder.appendQueryParameter(entry.getKey(), entry.getValue());
            }
        }
        return uriBuilder.build();
    }

    /**
     * Opens the connection, then returns success status and response string.
     */
    void connect(int requestMethod, Uri uri, @Nullable String requestBody,
                 @Nullable OnSuccessListener listener, @Nullable OnErrorListener errorListener) {
        connect(requestMethod, uri, requestBody, null, listener, errorListener, null, 5);
    }

    /**
     * Opens the connection with an optional cancellation tag and explicit Volley retry count.
     */
    Request<?> connect(int requestMethod, Uri uri, @Nullable String requestBody,
                       @Nullable OnSuccessListener listener, @Nullable OnErrorListener errorListener,
                       @Nullable Object requestTag, int maxRetries) {
        return connect(requestMethod, uri, requestBody, null, listener, errorListener, requestTag, maxRetries);
    }

    /**
     * Decodes a Volley response body using an explicit {@code Content-Type} charset parameter
     * when present, and otherwise defaults to UTF-8 (matching RFC 8259 JSON, where Syncthing
     * omits {@code ; charset=utf-8} and Volley's default {@code ISO-8859-1} would corrupt
     * non-ASCII Unicode text).
     */
    public static String decodeResponseBody(@Nullable byte[] data, @Nullable Map<String, String> headers) {
        if (data == null || data.length == 0) {
            return "";
        }
        String charsetName = parseExplicitCharset(headers);
        if (charsetName != null) {
            try {
                return new String(data, Charset.forName(charsetName));
            } catch (Exception ignored) {
                // Fall back to UTF-8 below if an unsupported charset token was sent.
            }
        }
        return new String(data, StandardCharsets.UTF_8);
    }

    @Nullable
    private static String parseExplicitCharset(@Nullable Map<String, String> headers) {
        if (headers == null || headers.isEmpty()) {
            return null;
        }
        String contentType = null;
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if (entry.getKey() != null && "content-type".equalsIgnoreCase(entry.getKey())) {
                contentType = entry.getValue();
                break;
            }
        }
        if (contentType == null || contentType.isEmpty()) {
            return null;
        }
        String[] params = contentType.split(";");
        for (int i = 1; i < params.length; i++) {
            String param = params[i].trim();
            int eq = param.indexOf('=');
            if (eq > 0 && "charset".equalsIgnoreCase(param.substring(0, eq).trim())) {
                String value = param.substring(eq + 1).trim();
                if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
                    value = value.substring(1, value.length() - 1).trim();
                }
                if (!value.isEmpty()) {
                    return value.toUpperCase(Locale.US);
                }
            }
        }
        return null;
    }

    /**
     * Builds the UTF-8-defaulting {@link StringRequest} used by {@link #connect}.
     * Package-visible for pure-JVM unit testing of response charset decoding.
     */
    StringRequest createStringRequest(
            int requestMethod,
            String urlString,
            @Nullable String requestBody,
            @Nullable String bodyContentType,
            @Nullable OnSuccessListener listener,
            @Nullable OnErrorListener errorListener) {
        return new StringRequest(requestMethod, urlString, reply -> {
            if (listener != null) {
                listener.onSuccess(reply);
            }
        }, error -> {
            if (errorListener != null) {
                errorListener.onError(error);
            } else {
                Log.w(TAG, "Request to " + urlString + " failed, " + error.getMessage());
            }
        }) {
            @Override
            protected Response<String> parseNetworkResponse(NetworkResponse response) {
                String parsed = decodeResponseBody(response.data, response.headers);
                return Response.success(parsed, HttpHeaderParser.parseCacheHeaders(response));
            }

            @Override
            public Map<String, String> getHeaders() throws AuthFailureError {
                if (mApiKey == null || mApiKey.isEmpty()) {
                    return Collections.emptyMap();
                }
                return ImmutableMap.of(HEADER_API_KEY, mApiKey);
            }

            @Override
            public String getBodyContentType() {
                if (bodyContentType != null) {
                    return bodyContentType;
                }
                return super.getBodyContentType();
            }

            @Override
            public byte[] getBody() throws AuthFailureError {
                if (requestBody == null) {
                    return null;
                }
                return requestBody.getBytes(StandardCharsets.UTF_8);
            }
        };
    }

    /**
     * Opens the connection with an optional body Content-Type, cancellation tag, and explicit Volley retry count.
     */
    Request<?> connect(int requestMethod, Uri uri, @Nullable String requestBody,
                       @Nullable String bodyContentType,
                       @Nullable OnSuccessListener listener, @Nullable OnErrorListener errorListener,
                       @Nullable Object requestTag, int maxRetries) {
        Log.v(TAG, "Performing request to " + uri.toString());
        StringRequest request = createStringRequest(
                requestMethod, uri.toString(), requestBody, bodyContentType, listener, errorListener);

        // Some requests seem to be slow or fail, make sure this doesn't break the app
        // (eg if an event request fails, new event requests won't be triggered).
        request.setRetryPolicy(new DefaultRetryPolicy(5000, Math.max(0, maxRetries),
                DefaultRetryPolicy.DEFAULT_BACKOFF_MULT));
        if (requestTag != null) {
            request.setTag(requestTag);
        }
        mActiveRequest = request;
        getVolleyQueue().add(request);
        return request;
    }

    /**
     * Opens the connection, then returns success status and response bitmap.
     */
    void makeImageRequest(Uri uri, @Nullable OnImageSuccessListener imageListener,
                          @Nullable OnErrorListener errorListener) {
        ImageRequest imageRequest =  new ImageRequest(uri.toString(), bitmap -> {
            if (imageListener != null) {
                imageListener.onImageSuccess(bitmap);
            }
        }, 0, 0, ImageView.ScaleType.CENTER, Bitmap.Config.RGB_565, volleyError -> {
            if(errorListener != null) {
                errorListener.onError(volleyError);
            }
            Log.d(TAG, "onErrorResponse: " + volleyError);
        }) {
            @Override
            public Map<String, String> getHeaders() throws AuthFailureError {
                if (mApiKey == null || mApiKey.isEmpty()) {
                    return Collections.emptyMap();
                }
                return ImmutableMap.of(HEADER_API_KEY, mApiKey);
            }
        };

        getVolleyQueue().add(imageRequest);
    }

    /**
     * Extends {@link HurlStack}, uses {@link #getSslSocketFactory()} and disables hostname
     * verification.
     */
    private class NetworkStack extends HurlStack {

        public NetworkStack() {
            super(null, getSslSocketFactory());
        }
        @Override
        protected HttpURLConnection createConnection(URL url) throws IOException {
            if (mUrl.toString().startsWith("https://")) {
                HttpsURLConnection connection = (HttpsURLConnection) super.createConnection(url);
                connection.setHostnameVerifier((hostname, session) -> true);
                return connection;
            }
            return super.createConnection(url);
        }
    }

    private SSLSocketFactory getSslSocketFactory() {
        try {
            SSLContext sslContext = SSLContext.getInstance("TLS");
            File httpsCertPath = Constants.getHttpsCertFile(mContext);
            sslContext.init(null, new TrustManager[]{new SyncthingTrustManager(httpsCertPath)},
                    new SecureRandom());
            return sslContext.getSocketFactory();
        } catch (NoSuchAlgorithmException | KeyManagementException e) {
            Log.w(TAG, e);
            return null;
        }
    }
}
