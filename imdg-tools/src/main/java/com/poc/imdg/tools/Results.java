package com.poc.imdg.tools;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Writes a small, flat JSON object; keeps the tools free of a JSON dependency. */
public final class Results {

    private Results() {
    }

    public static Path write(Path directory, String fileName, Map<String, Object> values) throws IOException {
        Files.createDirectories(directory);
        Path file = directory.resolve(fileName);
        Files.writeString(file, toJson(values), StandardCharsets.UTF_8);
        return file;
    }

    public static String toJson(Map<String, Object> values) {
        StringBuilder json = new StringBuilder("{\n");
        int index = 0;
        for (Map.Entry<String, Object> entry : values.entrySet()) {
            json.append("  \"").append(escape(entry.getKey())).append("\": ");
            append(json, entry.getValue());
            json.append(++index < values.size() ? ",\n" : "\n");
        }
        return json.append("}\n").toString();
    }

    private static void append(StringBuilder json, Object value) {
        switch (value) {
            case null -> json.append("null");
            case Number number -> json.append(number instanceof Double || value instanceof Float
                    ? String.format(Locale.ROOT, "%.3f", number.doubleValue())
                    : number.toString());
            case Boolean bool -> json.append(bool);
            case List<?> list -> {
                json.append('[');
                for (int i = 0; i < list.size(); i++) {
                    if (i > 0) {
                        json.append(", ");
                    }
                    append(json, list.get(i));
                }
                json.append(']');
            }
            case Map<?, ?> map -> {
                json.append('{');
                int index = 0;
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    if (index++ > 0) {
                        json.append(", ");
                    }
                    json.append('"').append(escape(String.valueOf(entry.getKey()))).append("\": ");
                    append(json, entry.getValue());
                }
                json.append('}');
            }
            default -> json.append('"').append(escape(String.valueOf(value))).append('"');
        }
    }

    private static String escape(String text) {
        StringBuilder escaped = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '"' -> escaped.append("\\\"");
                case '\\' -> escaped.append("\\\\");
                case '\n' -> escaped.append("\\n");
                case '\r' -> escaped.append("\\r");
                case '\t' -> escaped.append("\\t");
                default -> {
                    if (c < 0x20) {
                        escaped.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        escaped.append(c);
                    }
                }
            }
        }
        return escaped.toString();
    }
}
