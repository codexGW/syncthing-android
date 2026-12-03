package com.nutomic.syncthingandroid.http;

import com.android.volley.NetworkResponse;
import com.android.volley.Request;
import com.android.volley.Response;
import com.android.volley.toolbox.StringRequest;

import org.junit.Test;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;

/**
 * Pure-JVM tests verifying that {@link ApiRequest} decodes JSON responses without an explicit
 * {@code charset=} parameter as UTF-8 instead of Volley's {@code ISO-8859-1} default.
 */
public class ApiRequestTest {

    private static final class TestApiRequest extends ApiRequest {
        TestApiRequest() {
            super(null, null, "/rest/config", "test-key");
        }
    }

    @Test
    public void decodeResponseBodyDefaultsToUtf8WhenContentTypeOmitsCharset() {
        String original = "{\"folders\":[{\"id\":\"cafe\",\"label\":\"Café 日本語 — docs\"}]}";
        byte[] utf8Bytes = original.getBytes(StandardCharsets.UTF_8);

        Map<String, String> headers = Collections.singletonMap("Content-Type", "application/json");
        assertEquals(original, ApiRequest.decodeResponseBody(utf8Bytes, headers));
        assertEquals(original, ApiRequest.decodeResponseBody(utf8Bytes, Collections.emptyMap()));
        assertEquals(original, ApiRequest.decodeResponseBody(utf8Bytes, null));
    }

    @Test
    public void decodeResponseBodyHonorsExplicitCharsetWhenPresent() {
        String latin = "Café";
        byte[] isoBytes = latin.getBytes(StandardCharsets.ISO_8859_1);
        Map<String, String> isoHeaders = Collections.singletonMap(
                "content-type", "text/plain; charset=ISO-8859-1");
        assertEquals(latin, ApiRequest.decodeResponseBody(isoBytes, isoHeaders));

        String utf8Text = "Café 日本語";
        Map<String, String> quotedUtf8 = Collections.singletonMap(
                "Content-Type", "application/json; charset=\"utf-8\"");
        assertEquals(utf8Text,
                ApiRequest.decodeResponseBody(utf8Text.getBytes(StandardCharsets.UTF_8), quotedUtf8));
    }

    @Test
    public void productionStringRequestPreservesUtf8ThroughParseNetworkResponse() throws Exception {
        String original = "{\"folders\":[{\"id\":\"cafe\",\"label\":\"Café 日本語\"}]}";
        byte[] utf8Bytes = original.getBytes(StandardCharsets.UTF_8);

        Map<String, String> headers = new HashMap<>();
        headers.put("Content-Type", "application/json");
        NetworkResponse networkResponse = new NetworkResponse(200, utf8Bytes, headers, false);

        TestApiRequest apiRequest = new TestApiRequest();
        StringRequest stringRequest = apiRequest.createStringRequest(
                Request.Method.GET, "https://127.0.0.1:8384/rest/config",
                null, null, null, null);

        Method parseMethod = stringRequest.getClass().getDeclaredMethod(
                "parseNetworkResponse", NetworkResponse.class);
        parseMethod.setAccessible(true);
        @SuppressWarnings("unchecked")
        Response<String> parsed = (Response<String>) parseMethod.invoke(stringRequest, networkResponse);

        assertNotNull(parsed);
        assertEquals(original, parsed.result);
    }
}
