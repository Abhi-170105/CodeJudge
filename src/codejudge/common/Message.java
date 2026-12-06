package codejudge.common;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Represents a custom text protocol message with a type, key-value headers, and optional UTF-8 body.
 *
 * <p>Payload format:
 * <pre>
 * TYPE
 * key1: value1
 * key2: value2
 *
 * optional body text...
 * </pre>
 */
public final class Message {
    private final String type;
    private final Map<String, String> headers;
    private final String body;

    public Message(String type, Map<String, String> headers, String body) {
        if (type == null || type.trim().isEmpty()) {
            throw new IllegalArgumentException("Message type must not be empty");
        }
        String normalizedType = type.trim().toUpperCase(Locale.ROOT);
        if (normalizedType.indexOf('\n') >= 0 || normalizedType.indexOf('\r') >= 0) {
            throw new IllegalArgumentException("Message type must be single-line");
        }
        this.type = normalizedType;

        Map<String, String> cleanHeaders = new LinkedHashMap<>();
        if (headers != null) {
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                String k = Objects.requireNonNull(entry.getKey(), "Header key must not be null")
                        .trim()
                        .toLowerCase(Locale.ROOT);
                String v = entry.getValue() == null ? "" : entry.getValue().trim();
                if (k.isEmpty() || k.indexOf(':') >= 0 || k.indexOf('\n') >= 0 || k.indexOf('\r') >= 0) {
                    throw new IllegalArgumentException("Invalid header key: " + k);
                }
                if (v.indexOf('\n') >= 0 || v.indexOf('\r') >= 0) {
                    throw new IllegalArgumentException("Header value must be single-line for key: " + k);
                }
                cleanHeaders.put(k, v);
            }
        }
        this.headers = Collections.unmodifiableMap(cleanHeaders);
        this.body = body == null ? "" : body;
    }

    public static Builder builder(String type) {
        return new Builder(type);
    }

    public String getType() {
        return type;
    }

    public Map<String, String> getHeaders() {
        return headers;
    }

    public String getHeader(String key) {
        if (key == null) {
            return null;
        }
        return headers.get(key.trim().toLowerCase(Locale.ROOT));
    }

    public String getHeaderOrDefault(String key, String defaultValue) {
        String value = getHeader(key);
        return value != null ? value : defaultValue;
    }

    public String getBody() {
        return body;
    }

    /**
     * Serializes this message into its UTF-8 text payload (without the outer wire byte-length prefix).
     */
    public String serialize() {
        StringBuilder sb = new StringBuilder(64 + body.length());
        sb.append(type);
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            sb.append('\n').append(entry.getKey()).append(": ").append(entry.getValue());
        }
        if (!body.isEmpty()) {
            sb.append("\n\n").append(body);
        }
        return sb.toString();
    }

    /**
     * Parses a UTF-8 text payload (after wire length-prefix framing) into a {@link Message}.
     */
    public static Message parse(String payload) {
        if (payload == null || payload.isEmpty()) {
            throw new IllegalArgumentException("Empty message payload");
        }

        int len = payload.length();
        int firstNl = payload.indexOf('\n');
        String typeLine;
        int pos;
        if (firstNl < 0) {
            typeLine = stripTrailingCr(payload);
            pos = len;
        } else {
            typeLine = stripTrailingCr(payload.substring(0, firstNl));
            pos = firstNl + 1;
        }

        if (typeLine.trim().isEmpty()) {
            throw new IllegalArgumentException("Missing message type");
        }

        Map<String, String> parsedHeaders = new LinkedHashMap<>();
        String body = "";

        while (pos < len) {
            int nextNl = payload.indexOf('\n', pos);
            String line;
            if (nextNl < 0) {
                line = stripTrailingCr(payload.substring(pos));
                pos = len;
            } else {
                line = stripTrailingCr(payload.substring(pos, nextNl));
                pos = nextNl + 1;
            }

            if (line.isEmpty()) {
                // Everything after the single blank separator line is the verbatim body.
                body = pos < len ? payload.substring(pos) : "";
                break;
            }

            int colon = line.indexOf(':');
            if (colon <= 0) {
                throw new IllegalArgumentException("Malformed header line: " + line);
            }
            String key = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
            String value = line.substring(colon + 1).trim();
            parsedHeaders.put(key, value);
        }

        return new Message(typeLine, parsedHeaders, body);
    }

    private static String stripTrailingCr(String line) {
        if (!line.isEmpty() && line.charAt(line.length() - 1) == '\r') {
            return line.substring(0, line.length() - 1);
        }
        return line;
    }

    public static final class Builder {
        private final String type;
        private final Map<String, String> headers = new LinkedHashMap<>();
        private String body = "";

        private Builder(String type) {
            this.type = type;
        }

        public Builder header(String key, String value) {
            if (value != null) {
                headers.put(key, value);
            }
            return this;
        }

        public Builder header(String key, long value) {
            headers.put(key, Long.toString(value));
            return this;
        }

        public Builder body(String body) {
            this.body = body == null ? "" : body;
            return this;
        }

        public Message build() {
            return new Message(type, headers, body);
        }
    }
}
