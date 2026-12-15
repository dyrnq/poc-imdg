package com.poc.imdg.tools;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Minimal {@code --key value}, {@code --key=value} and {@code --flag} parser.
 * Keys keep their leading dashes: look a value up as {@code get("--mode", "embedded")}.
 */
public final class Args {

    private final Map<String, String> values = new LinkedHashMap<>();

    private Args() {
    }

    public static Args parse(String[] argv) {
        Args args = new Args();
        for (int i = 0; i < argv.length; i++) {
            String arg = argv[i];
            if (!arg.startsWith("--")) {
                throw new IllegalArgumentException("Unexpected argument '" + arg + "'");
            }
            int equals = arg.indexOf('=');
            if (equals >= 0) {
                args.values.put(arg.substring(0, equals), arg.substring(equals + 1));
            } else if (i + 1 < argv.length && !argv[i + 1].startsWith("--")) {
                args.values.put(arg, argv[++i]);
            } else {
                args.values.put(arg, "true");
            }
        }
        return args;
    }

    public boolean has(String key) {
        return values.containsKey(key);
    }

    public String get(String key, String fallback) {
        return values.getOrDefault(key, fallback);
    }

    public String require(String key) {
        String value = values.get(key);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Missing required option " + key);
        }
        return value;
    }

    public int getInt(String key, int fallback) {
        return values.containsKey(key) ? Integer.parseInt(values.get(key)) : fallback;
    }

    public long getLong(String key, long fallback) {
        return values.containsKey(key) ? Long.parseLong(values.get(key)) : fallback;
    }

    public double getDouble(String key, double fallback) {
        return values.containsKey(key) ? Double.parseDouble(values.get(key)) : fallback;
    }

    public boolean getBoolean(String key, boolean fallback) {
        if (!values.containsKey(key)) {
            return fallback;
        }
        String value = values.get(key);
        if (!value.equals("true") && !value.equals("false")) {
            throw new IllegalArgumentException("Option " + key + " must be true or false, got '" + value + "'");
        }
        return Boolean.parseBoolean(value);
    }

    public List<String> getList(String key, List<String> fallback) {
        String value = values.get(key);
        if (value == null || value.isBlank()) {
            return fallback;
        }
        List<String> items = new ArrayList<>();
        for (String item : value.split(",")) {
            if (!item.isBlank()) {
                items.add(item.trim());
            }
        }
        return items;
    }
}
