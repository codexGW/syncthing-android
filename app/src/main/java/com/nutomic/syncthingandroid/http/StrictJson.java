package com.nutomic.syncthingandroid.http;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;

import java.io.StringReader;

/**
 * Strict, whole-document JSON parsing helpers backed by Gson's {@link JsonReader}
 * in non-lenient mode. Rejects unquoted keys/strings, comments, and trailing tokens.
 */
public final class StrictJson {

    private StrictJson() {
    }

    /**
     * Parses a complete JSON document strictly, returning {@code null} on blank input,
     * JSON {@code null}, syntax violations, lenient-only constructs, or trailing tokens.
     */
    public static JsonElement parseDocument(String input) {
        if (input == null || input.trim().isEmpty()) {
            return null;
        }
        try {
            JsonReader reader = new JsonReader(new StringReader(input));
            reader.setLenient(false);
            JsonElement element = JsonParser.parseReader(reader);
            if (element == null || element.isJsonNull()) {
                return null;
            }
            if (reader.peek() != JsonToken.END_DOCUMENT) {
                return null;
            }
            return element;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Strictly parses a complete JSON document and returns it as a {@link JsonObject},
     * or {@code null} if invalid or not a JSON object.
     */
    public static JsonObject parseObject(String input) {
        JsonElement element = parseDocument(input);
        if (element == null || !element.isJsonObject()) {
            return null;
        }
        return element.getAsJsonObject();
    }
}
