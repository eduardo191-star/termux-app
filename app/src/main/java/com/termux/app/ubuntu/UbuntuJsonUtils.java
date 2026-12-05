package com.termux.app.debian;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Minimal dependency free JSON parser used by the Debian proot distribution installer.
 *
 * <p>
 * Produces {@link Map} (insertion order preserved), {@link List}, {@link String},
 * {@link Long}/{@link Double}, {@link Boolean} and {@code null} values. Regular expression
 * based JSON "parsing" is not used on purpose: the OCI image indexes served for official
 * images nest the platform object inside every manifest entry, which flat object matching
 * cannot handle.
 */
public final class DebianJsonUtils {

    private DebianJsonUtils() {
    }

    /** Parse a complete JSON document into Java objects. */
    @NonNull
    public static Object parse(@NonNull String json) throws IOException {
        Parser parser = new Parser(json);
        parser.skipWhitespace();
        Object value = parser.parseValue();
        parser.skipWhitespace();
        if (!parser.atEnd())
            throw parser.error("unexpected trailing content");
        return value;
    }

    /** The String value of {@code key} when {@code object} is a Map, otherwise null. */
    @Nullable
    public static String text(@Nullable Object object, @NonNull String key) {
        if (!(object instanceof Map)) return null;
        Object value = ((Map<?, ?>) object).get(key);
        return value instanceof String ? (String) value : null;
    }

    /** The Map value of {@code key} when {@code object} is a Map, otherwise null. */
    @Nullable
    public static Map<String, Object> map(@Nullable Object object, @NonNull String key) {
        if (!(object instanceof Map)) return null;
        return asMap(((Map<?, ?>) object).get(key));
    }

    /** The given object as a Map when it is one, otherwise null. */
    @Nullable
    public static Map<String, Object> asMap(@Nullable Object object) {
        if (!(object instanceof Map)) return null;
        @SuppressWarnings("unchecked")
        Map<String, Object> map = (Map<String, Object>) object;
        return map;
    }

    private static final class Parser {
        private final String text;
        private int offset;

        Parser(@NonNull String text) {
            this.text = text;
        }

        boolean atEnd() {
            return offset >= text.length();
        }

        void skipWhitespace() {
            while (!atEnd()) {
                char character = text.charAt(offset);
                if (character != ' ' && character != '\t' && character != '\r' && character != '\n')
                    break;
                offset++;
            }
        }

        IOException error(@NonNull String message) {
            return new IOException("Malformed JSON (" + message + ") at offset " + offset);
        }

        Object parseValue() throws IOException {
            if (atEnd()) throw error("unexpected end of input");
            char character = text.charAt(offset);
            switch (character) {
                case '{':
                    return parseObject();
                case '[':
                    return parseArray();
                case '"':
                    return parseString();
                case 't':
                    expect("true");
                    return Boolean.TRUE;
                case 'f':
                    expect("false");
                    return Boolean.FALSE;
                case 'n':
                    expect("null");
                    return null;
                default:
                    if (character == '-' || (character >= '0' && character <= '9'))
                        return parseNumber();
                    throw error("unexpected character '" + character + "'");
            }
        }

        private void expect(@NonNull String literal) throws IOException {
            if (!text.startsWith(literal, offset))
                throw error("expected \"" + literal + "\"");
            offset += literal.length();
        }

        private Map<String, Object> parseObject() throws IOException {
            Map<String, Object> object = new LinkedHashMap<>();
            offset++; // Consume '{'.
            skipWhitespace();
            if (!atEnd() && text.charAt(offset) == '}') {
                offset++;
                return object;
            }
            while (true) {
                skipWhitespace();
                if (atEnd() || text.charAt(offset) != '"')
                    throw error("expected object key");
                String key = parseString();
                skipWhitespace();
                if (atEnd() || text.charAt(offset) != ':')
                    throw error("expected ':'");
                offset++;
                skipWhitespace();
                object.put(key, parseValue());
                skipWhitespace();
                if (atEnd())
                    throw error("unterminated object");
                char character = text.charAt(offset);
                offset++;
                if (character == '}') return object;
                if (character != ',') throw error("expected ',' or '}'");
            }
        }

        private List<Object> parseArray() throws IOException {
            List<Object> array = new ArrayList<>();
            offset++; // Consume '['.
            skipWhitespace();
            if (!atEnd() && text.charAt(offset) == ']') {
                offset++;
                return array;
            }
            while (true) {
                skipWhitespace();
                array.add(parseValue());
                skipWhitespace();
                if (atEnd())
                    throw error("unterminated array");
                char character = text.charAt(offset);
                offset++;
                if (character == ']') return array;
                if (character != ',') throw error("expected ',' or ']'");
            }
        }

        private String parseString() throws IOException {
            offset++; // Consume the opening quote.
            StringBuilder builder = new StringBuilder();
            while (true) {
                if (atEnd())
                    throw error("unterminated string");
                char character = text.charAt(offset++);
                if (character == '"')
                    return builder.toString();
                if (character != '\\') {
                    builder.append(character);
                    continue;
                }
                if (atEnd())
                    throw error("unterminated escape sequence");
                char escape = text.charAt(offset++);
                switch (escape) {
                    case '"': builder.append('"'); break;
                    case '\\': builder.append('\\'); break;
                    case '/': builder.append('/'); break;
                    case 'b': builder.append('\b'); break;
                    case 'f': builder.append('\f'); break;
                    case 'n': builder.append('\n'); break;
                    case 'r': builder.append('\r'); break;
                    case 't': builder.append('\t'); break;
                    case 'u':
                        if (offset + 4 > text.length())
                            throw error("incomplete unicode escape");
                        String hex = text.substring(offset, offset + 4);
                        offset += 4;
                        try {
                            builder.append((char) Integer.parseInt(hex, 16));
                        } catch (NumberFormatException e) {
                            throw error("invalid unicode escape \"\\u" + hex + "\"");
                        }
                        break;
                    default:
                        throw error("invalid escape '\\" + escape + "'");
                }
            }
        }

        private Object parseNumber() throws IOException {
            int start = offset;
            if (text.charAt(offset) == '-')
                offset++;
            boolean fractional = false;
            while (!atEnd()) {
                char character = text.charAt(offset);
                if (character >= '0' && character <= '9') {
                    offset++;
                } else if (character == '.' || character == 'e' || character == 'E'
                    || ((character == '+' || character == '-') && offset > start
                    && (text.charAt(offset - 1) == 'e' || text.charAt(offset - 1) == 'E'))) {
                    if (character == '.' || character == 'e' || character == 'E')
                        fractional = true;
                    offset++;
                } else {
                    break;
                }
            }
            String number = text.substring(start, offset);
            try {
                if (!fractional)
                    return Long.parseLong(number);
            } catch (NumberFormatException ignored) {
                // Integer overflow: fall through to the double parse below.
            }
            try {
                return Double.parseDouble(number);
            } catch (NumberFormatException e) {
                throw error("invalid number \"" + number + "\"");
            }
        }
    }
}
