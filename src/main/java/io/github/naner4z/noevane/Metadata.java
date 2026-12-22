package io.github.naner4z.noevane;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.regex.Pattern;

/** Wire fields are a closed set. Do not accept arbitrary maps from application code. */
final class Metadata {
    private Metadata() {}

    private static final Pattern SECRET = Pattern.compile(
            "(?iU)(?:\\b(?:sk|pk|ghp|gho|xoxb|akia)[-_][\\w-]{8,}|\\bbearer\\s+\\S+|"
                    + "\\b(?:api[_-]?key|token|secret|password)\\s*[:=]\\s*\\S+)");

    static String label(String value) {
        if (value == null || value.isBlank() || value.length() > 512
                || value.codePointCount(0, value.length()) > 256
                || value.chars().anyMatch(ch -> ch < 32 || ch == 127)
                || !StandardCharsets.UTF_8.newEncoder().canEncode(value)) {
            throw new IllegalArgumentException("Invalid metadata identifier");
        }
        String clean = SECRET.matcher(value.strip()).replaceAll("[redacted]");
        if (clean.codePointCount(0, clean.length()) > 256) {
            return "[redacted]";
        }
        return clean;
    }

    static String identifier(String value) {
        String id = label(value);
        if (id.contains("[redacted]")) {
            throw new IllegalArgumentException("Use non-sensitive identifiers");
        }
        return id;
    }

    static long counter(long value) {
        if (value < 0 || value > 1_000_000_000_000L) {
            throw new IllegalArgumentException("Invalid count");
        }
        return value;
    }

    // Keys are constants. Values are validated labels, identifiers, finite numbers or booleans.
    static String json(Map<String, Object> fields) {
        StringBuilder out = new StringBuilder("{");
        fields.forEach((key, value) -> {
            if (out.length() > 1) {
                out.append(',');
            }
            out.append('"').append(key).append("\":");
            if (value instanceof String) {
                String escaped = ((String) value).replace("\\", "\\\\").replace("\"", "\\\"");
                out.append('"').append(escaped).append('"');
            } else {
                out.append(value);
            }
        });
        return out.append('}').toString();
    }
}
