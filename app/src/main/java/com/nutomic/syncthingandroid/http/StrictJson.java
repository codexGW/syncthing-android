package com.nutomic.syncthingandroid.http;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import java.math.BigDecimal;

/**
 * RFC 8259 strict whole-document JSON parser producing Gson {@link JsonElement} trees.
 * Avoids Gson's {@code JsonParser} / {@code JsonReader} leniency (such as case-insensitive
 * booleans like {@code TRUE} or unescaped control characters inside strings).
 */
public final class StrictJson {

    private static final int MAX_DEPTH = 128;

    private StrictJson() {
    }

    /**
     * Parses a complete RFC 8259 JSON document strictly, returning {@code null} on blank input,
     * JSON {@code null}, any syntax violation, unescaped control characters, non-lowercase literals,
     * or trailing tokens.
     */
    public static JsonElement parseDocument(String input) {
        if (input == null || input.isEmpty()) {
            return null;
        }
        try {
            Parser parser = new Parser(input);
            parser.skipWhitespace();
            if (parser.isAtEnd()) {
                return null;
            }
            JsonElement element = parser.parseValue(0);
            parser.skipWhitespace();
            if (!parser.isAtEnd()) {
                return null;
            }
            if (element == null || element.isJsonNull()) {
                return null;
            }
            return element;
        } catch (ParseException e) {
            return null;
        }
    }

    /**
     * Strictly parses a complete RFC 8259 JSON document and returns it as a {@link JsonObject},
     * or {@code null} if invalid or not a JSON object.
     */
    public static JsonObject parseObject(String input) {
        JsonElement element = parseDocument(input);
        if (element == null || !element.isJsonObject()) {
            return null;
        }
        return element.getAsJsonObject();
    }

    private static final class ParseException extends RuntimeException {
        ParseException(String message) {
            super(message);
        }
    }

    private static final class Parser {
        private final String s;
        private final int len;
        private int pos;

        Parser(String input) {
            this.s = input;
            this.len = input.length();
            this.pos = 0;
        }

        boolean isAtEnd() {
            return pos >= len;
        }

        void skipWhitespace() {
            while (pos < len) {
                char c = s.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') {
                    pos++;
                } else {
                    break;
                }
            }
        }

        JsonElement parseValue(int depth) {
            if (depth > MAX_DEPTH) {
                throw new ParseException("Nesting depth exceeded");
            }
            skipWhitespace();
            if (isAtEnd()) {
                throw new ParseException("Unexpected end of input");
            }
            char c = s.charAt(pos);
            switch (c) {
                case '{':
                    return parseObject(depth + 1);
                case '[':
                    return parseArray(depth + 1);
                case '"':
                    return new JsonPrimitive(parseString());
                case 't':
                    expectLiteral("true");
                    return new JsonPrimitive(true);
                case 'f':
                    expectLiteral("false");
                    return new JsonPrimitive(false);
                case 'n':
                    expectLiteral("null");
                    return JsonNull.INSTANCE;
                default:
                    if (c == '-' || (c >= '0' && c <= '9')) {
                        return parseNumber();
                    }
                    throw new ParseException("Unexpected char: " + c);
            }
        }

        private JsonObject parseObject(int depth) {
            expectChar('{');
            JsonObject obj = new JsonObject();
            skipWhitespace();
            if (pos < len && s.charAt(pos) == '}') {
                pos++;
                return obj;
            }
            while (true) {
                skipWhitespace();
                if (isAtEnd() || s.charAt(pos) != '"') {
                    throw new ParseException("Expected string key");
                }
                String key = parseString();
                skipWhitespace();
                expectChar(':');
                JsonElement val = parseValue(depth);
                obj.add(key, val);
                skipWhitespace();
                if (isAtEnd()) {
                    throw new ParseException("Unterminated object");
                }
                char next = s.charAt(pos);
                if (next == ',') {
                    pos++;
                } else if (next == '}') {
                    pos++;
                    return obj;
                } else {
                    throw new ParseException("Expected ',' or '}'");
                }
            }
        }

        private JsonArray parseArray(int depth) {
            expectChar('[');
            JsonArray arr = new JsonArray();
            skipWhitespace();
            if (pos < len && s.charAt(pos) == ']') {
                pos++;
                return arr;
            }
            while (true) {
                arr.add(parseValue(depth));
                skipWhitespace();
                if (isAtEnd()) {
                    throw new ParseException("Unterminated array");
                }
                char next = s.charAt(pos);
                if (next == ',') {
                    pos++;
                } else if (next == ']') {
                    pos++;
                    return arr;
                } else {
                    throw new ParseException("Expected ',' or ']'");
                }
            }
        }

        private String parseString() {
            expectChar('"');
            StringBuilder sb = new StringBuilder();
            while (pos < len) {
                char c = s.charAt(pos++);
                if (c == '"') {
                    return sb.toString();
                }
                if (c < 0x20) {
                    throw new ParseException("Unescaped control character");
                }
                if (c == '\\') {
                    if (isAtEnd()) {
                        throw new ParseException("Unterminated escape");
                    }
                    char esc = s.charAt(pos++);
                    switch (esc) {
                        case '"':  sb.append('"'); break;
                        case '\\': sb.append('\\'); break;
                        case '/':  sb.append('/'); break;
                        case 'b':  sb.append('\b'); break;
                        case 'f':  sb.append('\f'); break;
                        case 'n':  sb.append('\n'); break;
                        case 'r':  sb.append('\r'); break;
                        case 't':  sb.append('\t'); break;
                        case 'u':
                            sb.append(parseHex4());
                            break;
                        default:
                            throw new ParseException("Invalid escape: \\" + esc);
                    }
                } else {
                    sb.append(c);
                }
            }
            throw new ParseException("Unterminated string");
        }

        private char parseHex4() {
            if (pos + 4 > len) {
                throw new ParseException("Truncated unicode escape");
            }
            int code = 0;
            for (int i = 0; i < 4; i++) {
                char h = s.charAt(pos++);
                int digit;
                if (h >= '0' && h <= '9') {
                    digit = h - '0';
                } else if (h >= 'a' && h <= 'f') {
                    digit = 10 + (h - 'a');
                } else if (h >= 'A' && h <= 'F') {
                    digit = 10 + (h - 'A');
                } else {
                    throw new ParseException("Invalid hex digit");
                }
                code = (code << 4) | digit;
            }
            return (char) code;
        }

        private JsonPrimitive parseNumber() {
            int start = pos;
            if (s.charAt(pos) == '-') {
                pos++;
                if (isAtEnd()) {
                    throw new ParseException("Dangling minus");
                }
            }
            char firstDigit = s.charAt(pos);
            if (firstDigit == '0') {
                pos++;
                if (pos < len && isDigit(s.charAt(pos))) {
                    throw new ParseException("Leading zero not allowed");
                }
            } else if (firstDigit >= '1' && firstDigit <= '9') {
                pos++;
                while (pos < len && isDigit(s.charAt(pos))) {
                    pos++;
                }
            } else {
                throw new ParseException("Expected digit");
            }

            if (pos < len && s.charAt(pos) == '.') {
                pos++;
                if (isAtEnd() || !isDigit(s.charAt(pos))) {
                    throw new ParseException("Expected fractional digit");
                }
                while (pos < len && isDigit(s.charAt(pos))) {
                    pos++;
                }
            }

            if (pos < len && (s.charAt(pos) == 'e' || s.charAt(pos) == 'E')) {
                pos++;
                if (pos < len && (s.charAt(pos) == '+' || s.charAt(pos) == '-')) {
                    pos++;
                }
                if (isAtEnd() || !isDigit(s.charAt(pos))) {
                    throw new ParseException("Expected exponent digit");
                }
                while (pos < len && isDigit(s.charAt(pos))) {
                    pos++;
                }
            }

            String token = s.substring(start, pos);
            try {
                return new JsonPrimitive(new BigDecimal(token));
            } catch (NumberFormatException e) {
                throw new ParseException("Invalid number");
            }
        }

        private void expectChar(char expected) {
            if (isAtEnd() || s.charAt(pos) != expected) {
                throw new ParseException("Expected '" + expected + "'");
            }
            pos++;
        }

        private void expectLiteral(String literal) {
            if (!s.startsWith(literal, pos)) {
                throw new ParseException("Expected literal " + literal);
            }
            pos += literal.length();
        }

        private static boolean isDigit(char c) {
            return c >= '0' && c <= '9';
        }
    }
}
