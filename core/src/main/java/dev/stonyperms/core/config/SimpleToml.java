package dev.stonyperms.core.config;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Zero-dependency TOML parser and string-quoting helper shared across all Java StonyPerms
 * modules (Velocity, Fabric, NeoForge) so every TOML config uses identical syntax rules without
 * extra Jar-in-Jar runtime dependencies.
 *
 * <p>Supports tables ({@code [section]}, {@code [a.b]}), basic and literal strings, integers,
 * floats, booleans, inline string arrays, and {@code #} comments.
 */
public final class SimpleToml {

    private SimpleToml() {
    }

    public static final class TomlException extends Exception {
        public TomlException(String message) {
            super(message);
        }
    }

    public static final class Table {
        private final Map<String, Object> values;

        private Table(Map<String, Object> values) {
            this.values = values;
        }

        public static Table empty() {
            return new Table(Map.of());
        }

        public boolean isEmpty() {
            return values.isEmpty();
        }

        public boolean has(String key) {
            return values.containsKey(key);
        }

        public Table table(String key) throws TomlException {
            Object raw = values.get(key);
            if (raw == null) {
                return empty();
            }
            if (raw instanceof Table t) {
                return t;
            }
            throw new TomlException("Expected table for [" + key + "], got " + typeName(raw));
        }

        public String string(String key, String fallback) throws TomlException {
            Object raw = values.get(key);
            if (raw == null) {
                return fallback;
            }
            if (raw instanceof String s) {
                return s;
            }
            throw new TomlException("Expected string for '" + key + "', got " + typeName(raw));
        }

        public boolean bool(String key, boolean fallback) throws TomlException {
            Object raw = values.get(key);
            if (raw == null) {
                return fallback;
            }
            if (raw instanceof Boolean b) {
                return b;
            }
            throw new TomlException("Expected boolean for '" + key + "', got " + typeName(raw));
        }

        public int integer(String key, int fallback) throws TomlException {
            long val = longVal(key, fallback);
            if (val < Integer.MIN_VALUE || val > Integer.MAX_VALUE) {
                throw new TomlException("Integer out of range for '" + key + "': " + val);
            }
            return (int) val;
        }

        public long longVal(String key, long fallback) throws TomlException {
            Object raw = values.get(key);
            if (raw == null) {
                return fallback;
            }
            if (raw instanceof Long l) {
                return l;
            }
            throw new TomlException("Expected integer for '" + key + "', got " + typeName(raw));
        }

        public double doubleVal(String key, double fallback) throws TomlException {
            Object raw = values.get(key);
            if (raw == null) {
                return fallback;
            }
            if (raw instanceof Double d) {
                return d;
            }
            if (raw instanceof Long l) {
                return l.doubleValue();
            }
            throw new TomlException("Expected number for '" + key + "', got " + typeName(raw));
        }

        @SuppressWarnings("unchecked")
        public List<String> stringList(String key) throws TomlException {
            Object raw = values.get(key);
            if (raw == null) {
                return List.of();
            }
            if (raw instanceof List<?> list) {
                List<String> out = new ArrayList<>(list.size());
                for (Object item : list) {
                    if (!(item instanceof String s)) {
                        throw new TomlException("Expected string array for '" + key + "'");
                    }
                    out.add(s);
                }
                return Collections.unmodifiableList(out);
            }
            throw new TomlException("Expected array for '" + key + "', got " + typeName(raw));
        }

        private static String typeName(Object raw) {
            if (raw instanceof Table) {
                return "table";
            }
            if (raw instanceof List<?>) {
                return "array";
            }
            if (raw instanceof String) {
                return "string";
            }
            if (raw instanceof Boolean) {
                return "boolean";
            }
            if (raw instanceof Long) {
                return "integer";
            }
            if (raw instanceof Double) {
                return "float";
            }
            return raw.getClass().getSimpleName();
        }
    }

    public static Table parse(String text) throws TomlException {
        if (text == null) {
            return Table.empty();
        }
        Map<String, Object> rootMap = new LinkedHashMap<>();
        Map<String, Object> current = rootMap;
        String[] lines = text.split("\\r?\\n", -1);

        for (int idx = 0; idx < lines.length; idx++) {
            int lineNo = idx + 1;
            String stripped = stripComment(lines[idx], lineNo).trim();
            if (stripped.isEmpty()) {
                continue;
            }
            if (stripped.startsWith("[")) {
                if (stripped.startsWith("[[")) {
                    throw new TomlException("Line " + lineNo + ": array-of-tables syntax is not supported");
                }
                if (!stripped.endsWith("]")) {
                    throw new TomlException("Line " + lineNo + ": unterminated table header");
                }
                String header = stripped.substring(1, stripped.length() - 1).trim();
                List<String> path = parseDottedKey(header, lineNo);
                current = navigateTable(rootMap, path, lineNo);
                continue;
            }

            int eq = findEquals(stripped);
            if (eq <= 0) {
                throw new TomlException("Line " + lineNo + ": expected key = value");
            }
            String keyPart = stripped.substring(0, eq).trim();
            String valuePart = stripped.substring(eq + 1).trim();
            if (valuePart.isEmpty()) {
                throw new TomlException("Line " + lineNo + ": missing value for '" + keyPart + "'");
            }
            List<String> keyPath = parseDottedKey(keyPart, lineNo);
            Map<String, Object> target = current;
            if (keyPath.size() > 1) {
                target = navigateTable(current, keyPath.subList(0, keyPath.size() - 1), lineNo);
            }
            String leaf = keyPath.get(keyPath.size() - 1);
            if (target.containsKey(leaf)) {
                throw new TomlException("Line " + lineNo + ": duplicate key '" + keyPart + "'");
            }
            target.put(leaf, parseValue(valuePart, lineNo));
        }

        return wrap(rootMap);
    }

    @SuppressWarnings("unchecked")
    private static Table wrap(Map<String, Object> map) {
        Map<String, Object> out = new LinkedHashMap<>(map.size());
        for (Map.Entry<String, Object> entry : map.entrySet()) {
            Object v = entry.getValue();
            if (v instanceof Map<?, ?> sub) {
                out.put(entry.getKey(), wrap((Map<String, Object>) sub));
            } else {
                out.put(entry.getKey(), v);
            }
        }
        return new Table(Collections.unmodifiableMap(out));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> navigateTable(
            Map<String, Object> start, List<String> path, int lineNo) throws TomlException {
        Map<String, Object> cursor = start;
        for (String segment : path) {
            Object existing = cursor.get(segment);
            if (existing == null) {
                Map<String, Object> next = new LinkedHashMap<>();
                cursor.put(segment, next);
                cursor = next;
            } else if (existing instanceof Map<?, ?> map) {
                cursor = (Map<String, Object>) map;
            } else {
                throw new TomlException("Line " + lineNo + ": key '" + segment + "' is not a table");
            }
        }
        return cursor;
    }

    private static List<String> parseDottedKey(String raw, int lineNo) throws TomlException {
        if (raw.isEmpty()) {
            throw new TomlException("Line " + lineNo + ": empty key");
        }
        List<String> parts = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inDouble = false;
        boolean inSingle = false;
        boolean escaped = false;
        boolean sawQuoted = false;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (inDouble) {
                if (escaped) {
                    current.append(unescapeBasic(c, lineNo));
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == '"') {
                    inDouble = false;
                } else {
                    current.append(c);
                }
            } else if (inSingle) {
                if (c == '\'') {
                    inSingle = false;
                } else {
                    current.append(c);
                }
            } else if (c == '"') {
                inDouble = true;
                sawQuoted = true;
            } else if (c == '\'') {
                inSingle = true;
                sawQuoted = true;
            } else if (c == '.') {
                String seg = sawQuoted ? current.toString() : current.toString().trim();
                if (seg.isEmpty() && !sawQuoted) {
                    throw new TomlException("Line " + lineNo + ": empty key segment in '" + raw + "'");
                }
                if (!sawQuoted) {
                    validateBareKey(seg, lineNo);
                }
                parts.add(seg);
                current.setLength(0);
                sawQuoted = false;
            } else {
                current.append(c);
            }
        }
        if (inDouble || inSingle || escaped) {
            throw new TomlException("Line " + lineNo + ": unterminated quoted key");
        }
        String last = sawQuoted ? current.toString() : current.toString().trim();
        if (last.isEmpty() && !sawQuoted) {
            throw new TomlException("Line " + lineNo + ": empty key segment in '" + raw + "'");
        }
        if (!sawQuoted) {
            validateBareKey(last, lineNo);
        }
        parts.add(last);
        return parts;
    }

    private static void validateBareKey(String key, int lineNo) throws TomlException {
        for (int i = 0; i < key.length(); i++) {
            char c = key.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9')
                    || c == '_'
                    || c == '-';
            if (!ok) {
                throw new TomlException("Line " + lineNo + ": invalid bare key character '" + c + "' in '" + key + "'");
            }
        }
    }

    private static int findEquals(String line) {
        boolean inDouble = false;
        boolean inSingle = false;
        boolean escaped = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (inDouble) {
                if (escaped) {
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == '"') {
                    inDouble = false;
                }
            } else if (inSingle) {
                if (c == '\'') {
                    inSingle = false;
                }
            } else if (c == '"') {
                inDouble = true;
            } else if (c == '\'') {
                inSingle = true;
            } else if (c == '=') {
                return i;
            }
        }
        return -1;
    }

    private static String stripComment(String line, int lineNo) throws TomlException {
        boolean inDouble = false;
        boolean inSingle = false;
        boolean escaped = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (inDouble) {
                if (escaped) {
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == '"') {
                    inDouble = false;
                }
            } else if (inSingle) {
                if (c == '\'') {
                    inSingle = false;
                }
            } else if (c == '"') {
                inDouble = true;
            } else if (c == '\'') {
                inSingle = true;
            } else if (c == '#') {
                return line.substring(0, i);
            }
        }
        if (inDouble || inSingle || escaped) {
            throw new TomlException("Line " + lineNo + ": unterminated string literal");
        }
        return line;
    }

    private static Object parseValue(String raw, int lineNo) throws TomlException {
        if (raw.startsWith("\"")) {
            return parseBasicString(raw, lineNo);
        }
        if (raw.startsWith("'")) {
            return parseLiteralString(raw, lineNo);
        }
        if (raw.startsWith("[")) {
            return parseArray(raw, lineNo);
        }
        if ("true".equals(raw)) {
            return Boolean.TRUE;
        }
        if ("false".equals(raw)) {
            return Boolean.FALSE;
        }
        String numeric = raw.replace("_", "");
        if (numeric.indexOf('.') >= 0 || numeric.indexOf('e') >= 0 || numeric.indexOf('E') >= 0) {
            try {
                double d = Double.parseDouble(numeric);
                if (!Double.isFinite(d)) {
                    throw new TomlException("Line " + lineNo + ": non-finite float value '" + raw + "'");
                }
                return d;
            } catch (NumberFormatException error) {
                throw new TomlException("Line " + lineNo + ": invalid number '" + raw + "'");
            }
        }
        try {
            return Long.parseLong(numeric);
        } catch (NumberFormatException error) {
            throw new TomlException("Line " + lineNo + ": invalid value '" + raw + "'");
        }
    }

    private static String parseBasicString(String raw, int lineNo) throws TomlException {
        if (raw.length() < 2 || !raw.endsWith("\"")) {
            throw new TomlException("Line " + lineNo + ": unterminated string");
        }
        StringBuilder sb = new StringBuilder(raw.length() - 2);
        boolean escaped = false;
        for (int i = 1; i < raw.length() - 1; i++) {
            char c = raw.charAt(i);
            if (escaped) {
                if (c == 'u' && i + 4 < raw.length() - 1) {
                    String hex = raw.substring(i + 1, i + 5);
                    try {
                        sb.append((char) Integer.parseInt(hex, 16));
                    } catch (NumberFormatException error) {
                        throw new TomlException("Line " + lineNo + ": invalid unicode escape \\u" + hex);
                    }
                    i += 4;
                } else {
                    sb.append(unescapeBasic(c, lineNo));
                }
                escaped = false;
            } else if (c == '\\') {
                escaped = true;
            } else if (c == '"') {
                throw new TomlException("Line " + lineNo + ": unexpected quote inside string");
            } else {
                sb.append(c);
            }
        }
        if (escaped) {
            throw new TomlException("Line " + lineNo + ": trailing escape in string");
        }
        return sb.toString();
    }

    private static char unescapeBasic(char c, int lineNo) throws TomlException {
        return switch (c) {
            case 'b' -> '\b';
            case 't' -> '\t';
            case 'n' -> '\n';
            case 'f' -> '\f';
            case 'r' -> '\r';
            case '"' -> '"';
            case '\\' -> '\\';
            default -> throw new TomlException("Line " + lineNo + ": invalid escape sequence \\" + c);
        };
    }

    private static String parseLiteralString(String raw, int lineNo) throws TomlException {
        if (raw.length() < 2 || !raw.endsWith("'")) {
            throw new TomlException("Line " + lineNo + ": unterminated literal string");
        }
        String inner = raw.substring(1, raw.length() - 1);
        if (inner.indexOf('\'') >= 0) {
            throw new TomlException("Line " + lineNo + ": unexpected quote inside literal string");
        }
        return inner;
    }

    private static List<Object> parseArray(String raw, int lineNo) throws TomlException {
        if (!raw.endsWith("]")) {
            throw new TomlException("Line " + lineNo + ": unterminated array");
        }
        String inner = raw.substring(1, raw.length() - 1).trim();
        if (inner.isEmpty()) {
            return List.of();
        }
        List<Object> items = new ArrayList<>();
        StringBuilder token = new StringBuilder();
        boolean inDouble = false;
        boolean inSingle = false;
        boolean escaped = false;
        for (int i = 0; i < inner.length(); i++) {
            char c = inner.charAt(i);
            if (inDouble) {
                token.append(c);
                if (escaped) {
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == '"') {
                    inDouble = false;
                }
            } else if (inSingle) {
                token.append(c);
                if (c == '\'') {
                    inSingle = false;
                }
            } else if (c == '"') {
                inDouble = true;
                token.append(c);
            } else if (c == '\'') {
                inSingle = true;
                token.append(c);
            } else if (c == ',') {
                String piece = token.toString().trim();
                if (!piece.isEmpty()) {
                    items.add(parseValue(piece, lineNo));
                }
                token.setLength(0);
            } else {
                token.append(c);
            }
        }
        String last = token.toString().trim();
        if (!last.isEmpty()) {
            items.add(parseValue(last, lineNo));
        }
        return Collections.unmodifiableList(items);
    }

    /** Formats a Java string as a TOML basic string literal. */
    public static String quote(String value) {
        if (value == null) {
            return "\"\"";
        }
        StringBuilder sb = new StringBuilder(value.length() + 2);
        sb.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '\\' -> sb.append("\\\\");
                case '"' -> sb.append("\\\"");
                case '\b' -> sb.append("\\b");
                case '\t' -> sb.append("\\t");
                case '\n' -> sb.append("\\n");
                case '\f' -> sb.append("\\f");
                case '\r' -> sb.append("\\r");
                default -> {
                    if (c < 0x20 || c == 0x7F) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
        return sb.toString();
    }
}
