package com.nutomic.syncthingandroid.http;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;

import java.io.IOException;
import java.io.StringReader;
import java.math.BigDecimal;

/**
 * Strict, whole-document JSON parsing helpers backed directly by Gson's {@link JsonReader}
 * with {@code setLenient(false)}. Avoids {@code JsonParser.parseReader}, which temporarily
 * enables lenient mode in Gson 2.10.x.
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
        try (JsonReader reader = new JsonReader(new StringReader(input))) {
            reader.setLenient(false);
            JsonElement element = readStrictElement(reader);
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

    private static JsonElement readStrictElement(JsonReader reader) throws IOException {
        JsonToken token = reader.peek();
        switch (token) {
            case BEGIN_OBJECT: {
                JsonObject obj = new JsonObject();
                reader.beginObject();
                while (reader.hasNext()) {
                    String name = reader.nextName();
                    obj.add(name, readStrictElement(reader));
                }
                reader.endObject();
                return obj;
            }
            case BEGIN_ARRAY: {
                JsonArray arr = new JsonArray();
                reader.beginArray();
                while (reader.hasNext()) {
                    arr.add(readStrictElement(reader));
                }
                reader.endArray();
                return arr;
            }
            case STRING:
                return new JsonPrimitive(reader.nextString());
            case NUMBER:
                return new JsonPrimitive(new BigDecimal(reader.nextString()));
            case BOOLEAN:
                return new JsonPrimitive(reader.nextBoolean());
            case NULL:
                reader.nextNull();
                return JsonNull.INSTANCE;
            default:
                throw new IOException("Unexpected JSON token: " + token);
        }
    }
}
