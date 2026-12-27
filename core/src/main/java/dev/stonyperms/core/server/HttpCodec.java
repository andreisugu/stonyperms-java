package dev.stonyperms.core.server;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.annotations.SerializedName;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import dev.stonyperms.core.ApiException;
import dev.stonyperms.core.EditorApplyResult;
import dev.stonyperms.core.GroupRecord;
import dev.stonyperms.core.ParentMode;
import dev.stonyperms.core.Snapshot;
import dev.stonyperms.core.TrackRecord;
import dev.stonyperms.core.UserRecord;
import dev.stonyperms.core.local.JsonLocalStorage;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Stateless HTTP/JSON wire encoding, request decoding, validation, and ETag helpers
 * shared across {@link StonyPermsHttpServer}, {@link WriteHandlers}, and {@link SseHub}.
 */
final class HttpCodec {

    static final int MAX_REQUEST_BODY_BYTES = 64 << 10;
    static final int MAX_SESSION_CREATE_BODY_BYTES = 512 << 10;
    static final int MAX_EDITOR_SAVE_BODY_BYTES = 2 << 20;
    static final int MAX_CONTEXT_ENTRIES = 16;
    static final int MAX_CONTEXT_KEY_LEN = 32;
    static final int MAX_CONTEXT_VALUE_BYTES = 128;
    static final int MAX_PERMISSION_LEN = 256;
    static final int MAX_BATCH_PLAYERS = 100;
    static final int DEFAULT_USERS_LIMIT = 50;
    static final int MAX_USERS_LIMIT = 200;
    static final int MAX_ACTOR_LEN = 64;
    static final int MAX_BATCH_OPERATIONS = 32;
    static final UUID NIL_UUID = new UUID(0L, 0L);

    static final Pattern CONTEXT_KEY_PATTERN = Pattern.compile("^[a-z0-9_-]{1,32}$");
    static final Pattern META_KEY_PATTERN = Pattern.compile("^[a-zA-Z0-9._:-]{1,64}$");

    static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    record ResponsePayload(int status, Map<String, String> headers, byte[] body) {
    }

    private HttpCodec() {
    }

    static Map<String, Object> userRecordMap(long revision, UserRecord user) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("revision", revision);
        m.put("user", JsonLocalStorage.toStoredUser(user));
        return m;
    }

    static Map<String, Object> groupRecordMap(long revision, GroupRecord group) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("revision", revision);
        m.put("group", JsonLocalStorage.toStoredGroup(group));
        return m;
    }

    static Map<String, Object> trackRecordMap(long revision, TrackRecord track) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("revision", revision);
        m.put("track", JsonLocalStorage.toStoredTrack(track));
        return m;
    }

    static Map<String, Object> editorApplyMap(EditorApplyResult r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("applied", r.applied());
        m.put("revision", r.revision());
        m.put("groupsUpdated", r.groupsUpdated());
        m.put("groupsDeleted", r.groupsDeleted());
        m.put("tracksUpdated", r.tracksUpdated());
        m.put("tracksDeleted", r.tracksDeleted());
        m.put("usersUpdated", r.usersUpdated());
        m.put("usersDeleted", r.usersDeleted());
        return m;
    }

    static ResponsePayload jsonPayload(int status, long revision, Object bodyObj) {
        byte[] bytes = GSON.toJson(bodyObj).getBytes(StandardCharsets.UTF_8);
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "application/json; charset=utf-8");
        if (revision >= 0) {
            headers.put("X-StonyPerms-Revision", Long.toString(revision));
        }
        return new ResponsePayload(status, headers, bytes);
    }

    static ResponsePayload errorPayload(int status, String code, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", code);
        if (message != null && !message.isBlank()) {
            body.put("message", message);
        }
        byte[] bytes = GSON.toJson(body).getBytes(StandardCharsets.UTF_8);
        return new ResponsePayload(status, Map.of("Content-Type", "application/json; charset=utf-8"), bytes);
    }

    static void writeResponsePayload(HttpExchange exchange, ResponsePayload res, boolean replayed) throws IOException {
        Headers h = exchange.getResponseHeaders();
        for (Map.Entry<String, String> e : res.headers().entrySet()) {
            h.set(e.getKey(), e.getValue());
        }
        if (replayed) {
            h.set("X-Idempotency-Replayed", "true");
        }
        exchange.sendResponseHeaders(res.status(), res.body().length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(res.body());
        }
    }

    static void writeCapturedResponse(HttpExchange exchange, IdempotencyCache.CapturedResponse cap, boolean replayed)
            throws IOException {
        Headers h = exchange.getResponseHeaders();
        for (Map.Entry<String, List<String>> e : cap.headers().entrySet()) {
            h.put(e.getKey(), new ArrayList<>(e.getValue()));
        }
        if (replayed) {
            h.set("X-Idempotency-Replayed", "true");
        }
        exchange.sendResponseHeaders(cap.status(), cap.body().length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(cap.body());
        }
    }

    static void sendJson(HttpExchange exchange, int status, Object bodyObj) throws IOException {
        byte[] bytes = GSON.toJson(bodyObj).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    static void sendError(HttpExchange exchange, int status, String code, String message) throws IOException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", code);
        if (message != null && !message.isBlank()) {
            body.put("message", message);
        }
        sendJson(exchange, status, body);
    }

    static void safeSendError(HttpExchange exchange, int status, String code, String message) {
        try {
            if (exchange.getResponseCode() == -1) {
                sendError(exchange, status, code, message);
            }
        } catch (IOException ignored) {
        }
    }

    static String computeSnapshotETag(String generation, Snapshot snapshot) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("user", snapshot.user());
        payload.put("groups", snapshot.groups());
        payload.put("nodes", snapshot.nodes());
        byte[] data = GSON.toJson(payload).getBytes(StandardCharsets.UTF_8);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(data);
            String shortHash = HexFormat.of().formatHex(digest, 0, 8);
            return "\"sp-" + generation + "-" + snapshot.revision() + "-" + shortHash + "\"";
        } catch (NoSuchAlgorithmException e) {
            return "\"sp-" + generation + "-" + snapshot.revision() + "\"";
        }
    }

    static boolean etagMatches(String header, String etag) {
        if (header == null || header.isBlank()) {
            return false;
        }
        for (String candidate : header.split(",")) {
            String c = candidate.trim();
            if (c.startsWith("W/")) {
                c = c.substring(2);
            }
            if ("*".equals(c) || etag.equals(c)) {
                return true;
            }
        }
        return false;
    }

    static String parseActorHeader(HttpExchange exchange) throws ApiException {
        List<String> vals = exchange.getRequestHeaders().get("X-StonyPerms-Actor");
        if (vals == null || vals.isEmpty()) {
            return "api";
        }
        String actor = vals.getFirst();
        if (actor == null || actor.isBlank() || actor.length() > MAX_ACTOR_LEN || !isPrintableAscii(actor, true)) {
            throw new ApiException(400, "invalid_actor", "X-StonyPerms-Actor must be 1-64 printable ASCII characters");
        }
        return actor;
    }

    static boolean isPrintableAscii(String s, boolean allowSpace) {
        int min = allowSpace ? 0x20 : 0x21;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < min || c > 0x7e) {
                return false;
            }
        }
        return true;
    }

    static byte[] readBodyBounded(HttpExchange exchange, int maxBytes) throws IOException {
        try (InputStream in = exchange.getRequestBody();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int total = 0;
            int read;
            while ((read = in.read(buf)) != -1) {
                total += read;
                if (total > maxBytes) {
                    throw new ApiException(400, "invalid_body", "request body exceeds size limit");
                }
                out.write(buf, 0, read);
            }
            return out.toByteArray();
        }
    }

    static boolean hasBody(byte[] body) {
        if (body == null || body.length == 0) {
            return false;
        }
        for (byte b : body) {
            if (b != ' ' && b != '\t' && b != '\r' && b != '\n') {
                return true;
            }
        }
        return false;
    }

    static JsonObject parseJsonObject(byte[] raw) throws ApiException {
        if (!hasBody(raw)) {
            throw new ApiException(400, "invalid_body", "request body must be a JSON object");
        }
        try {
            JsonElement el = JsonParser.parseString(new String(raw, StandardCharsets.UTF_8));
            if (el == null || !el.isJsonObject()) {
                throw new ApiException(400, "invalid_body", "request body must be a JSON object");
            }
            return el.getAsJsonObject();
        } catch (ApiException e) {
            throw e;
        } catch (RuntimeException | StackOverflowError error) {
            throw new ApiException(400, "invalid_body", "request body contains invalid JSON");
        }
    }

    /** Parses a JSON object and rejects any top-level field not in the allow list. */
    static JsonObject parseJsonObjectStrict(byte[] raw, String... allowedFields) throws ApiException {
        JsonObject obj = parseJsonObject(raw);
        Set<String> allowed = Set.of(allowedFields);
        for (String key : obj.keySet()) {
            if (!allowed.contains(key)) {
                throw new ApiException(400, "invalid_body", "unknown field \"" + key + "\"");
            }
        }
        return obj;
    }

    static <T> T parseJsonStrict(byte[] raw, Class<T> type) throws ApiException {
        if (!hasBody(raw)) {
            throw new ApiException(400, "invalid_body", "request body is required");
        }
        try {
            JsonObject obj = parseJsonObject(raw);
            Set<String> allowed = declaredFieldNames(type);
            for (String key : obj.keySet()) {
                if (!allowed.contains(key)) {
                    throw new ApiException(400, "invalid_body", "unknown field \"" + key + "\"");
                }
            }
            T parsed = GSON.fromJson(obj, type);
            if (parsed == null) {
                throw new ApiException(400, "invalid_body", "request body must be valid JSON");
            }
            return parsed;
        } catch (ApiException e) {
            throw e;
        } catch (RuntimeException | StackOverflowError error) {
            throw new ApiException(400, "invalid_body", "request body contains invalid JSON");
        }
    }

    private static Set<String> declaredFieldNames(Class<?> type) {
        Set<String> names = new HashSet<>();
        Class<?> current = type;
        while (current != null && current != Object.class) {
            for (Field field : current.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers()) || field.isSynthetic()) {
                    continue;
                }
                SerializedName alias = field.getAnnotation(SerializedName.class);
                names.add(alias != null && !alias.value().isEmpty() ? alias.value() : field.getName());
            }
            current = current.getSuperclass();
        }
        return names;
    }

    static List<String> splitPathSegments(String rawPath) throws ApiException {
        List<String> out = new ArrayList<>();
        for (String seg : rawPath.split("/")) {
            if (!seg.isEmpty()) {
                out.add(decodePathSegment(seg));
            }
        }
        return out;
    }

    /**
     * Percent-decodes a URL path segment (RFC 3986) without translating literal {@code '+'}
     * into a space, so group and track names such as {@code vip+} round-trip intact.
     */
    static String decodePathSegment(String raw) throws ApiException {
        if (raw == null || raw.indexOf('%') < 0) {
            return raw == null ? "" : raw;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '%') {
                if (i + 2 >= raw.length()) {
                    throw new ApiException(400, "invalid_request", "invalid percent-encoding in path");
                }
                int hi = Character.digit(raw.charAt(i + 1), 16);
                int lo = Character.digit(raw.charAt(i + 2), 16);
                if (hi < 0 || lo < 0) {
                    throw new ApiException(400, "invalid_request", "invalid percent-encoding in path");
                }
                out.write((hi << 4) | lo);
                i += 2;
            } else {
                byte[] utf8 = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
                out.write(utf8, 0, utf8.length);
            }
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    static Map<String, String> parseQueryParams(HttpExchange exchange) {
        Map<String, String> out = new LinkedHashMap<>();
        String rawQuery = exchange.getRequestURI().getRawQuery();
        if (rawQuery == null || rawQuery.isEmpty()) {
            return out;
        }
        for (String pair : rawQuery.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String k = URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq), StandardCharsets.UTF_8);
            String v = eq < 0 ? "" : URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
            out.putIfAbsent(k, v);
        }
        return out;
    }

    static Map<String, String> parseContextsFromQuery(Map<String, String> q) throws ApiException {
        validateContexts(q);
        return q;
    }

    static Map<String, String> parseContextsObject(JsonElement el) throws ApiException {
        if (el == null || el.isJsonNull()) {
            return Map.of();
        }
        if (!el.isJsonObject()) {
            throw new ApiException(400, "invalid_context", "contexts must be a JSON object");
        }
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, JsonElement> e : el.getAsJsonObject().entrySet()) {
            if (!e.getValue().isJsonPrimitive() || !e.getValue().getAsJsonPrimitive().isString()) {
                throw new ApiException(400, "invalid_context", "context value for " + e.getKey() + " must be a string");
            }
            out.put(e.getKey(), e.getValue().getAsString());
        }
        validateContexts(out);
        return out;
    }

    static void validateContexts(Map<String, String> contexts) throws ApiException {
        if (contexts == null || contexts.isEmpty()) {
            return;
        }
        if (contexts.size() > MAX_CONTEXT_ENTRIES) {
            throw new ApiException(400, "invalid_context", "at most " + MAX_CONTEXT_ENTRIES + " contexts are allowed");
        }
        for (Map.Entry<String, String> e : contexts.entrySet()) {
            String key = e.getKey();
            String val = e.getValue() == null ? "" : e.getValue();
            if (key == null || key.length() > MAX_CONTEXT_KEY_LEN || !CONTEXT_KEY_PATTERN.matcher(key).matches()) {
                throw new ApiException(400, "invalid_context", "invalid context key \"" + key + "\"");
            }
            if (val.getBytes(StandardCharsets.UTF_8).length > MAX_CONTEXT_VALUE_BYTES) {
                throw new ApiException(400, "invalid_context", "context \"" + key + "\" is too long");
            }
            for (int i = 0; i < val.length(); i++) {
                char c = val.charAt(i);
                if (c < 0x20 || c == 0x7f) {
                    throw new ApiException(400, "invalid_context", "context \"" + key + "\" contains control characters");
                }
            }
        }
    }

    static UUID parseUuid(String raw) throws ApiException {
        if (raw == null || raw.isBlank()) {
            throw new ApiException(400, "invalid_uuid", "uuid must be a standard UUID");
        }
        try {
            return UUID.fromString(raw.trim());
        } catch (IllegalArgumentException error) {
            throw new ApiException(400, "invalid_uuid", "uuid must be a standard UUID");
        }
    }

    static UUID parseNonNilUuid(String raw) throws ApiException {
        UUID parsed = parseUuid(raw);
        if (NIL_UUID.equals(parsed)) {
            throw new ApiException(400, "invalid_uuid", "uuid cannot be nil");
        }
        return parsed;
    }

    static ParentMode parseParentMode(String rawMode, String rawMod) throws ApiException {
        String m = rawMode == null || rawMode.isEmpty() ? "add" : rawMode;
        return switch (m) {
            case "add" -> {
                if (rawMod == null || rawMod.isEmpty() || rawMod.equals("replace")) yield ParentMode.ADD;
                if (rawMod.equals("accumulate")) yield ParentMode.ACCUMULATE;
                if (rawMod.equals("deny")) yield ParentMode.DENY;
                throw new ApiException(400, "invalid_modifier", "modifier must be accumulate, replace, or deny");
            }
            case "set" -> ParentMode.SET;
            case "accumulate" -> ParentMode.ACCUMULATE;
            case "replace" -> ParentMode.REPLACE;
            case "deny" -> ParentMode.DENY;
            default -> throw new ApiException(400, "invalid_mode", "mode must be add, set, accumulate, replace, or deny");
        };
    }

    static String parseTempModifier(String raw) throws ApiException {
        String clean = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        if (clean.isEmpty()) {
            return "replace";
        }
        return switch (clean) {
            case "accumulate", "replace", "deny" -> clean;
            default -> throw new ApiException(400, "invalid_modifier", "modifier must be accumulate, replace, or deny");
        };
    }

    static void validateExpiryArgs(long durationSeconds, long expiry, boolean accumulate) throws ApiException {
        if (durationSeconds < 0 || durationSeconds > 315_360_000L) {
            throw new ApiException(400, "invalid_expiry", "durationSeconds must be between 0 and 315360000");
        }
        if (expiry < 0) {
            throw new ApiException(400, "invalid_expiry", "expiry must not be negative");
        }
        if (durationSeconds > 0 && expiry > 0) {
            throw new ApiException(400, "invalid_expiry", "cannot specify both durationSeconds and expiry");
        }
        if (accumulate && expiry > 0) {
            throw new ApiException(400, "invalid_expiry", "accumulate mode requires durationSeconds rather than explicit expiry");
        }
    }

    static int parseIntOrThrow(String raw, String code, String msg) throws ApiException {
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException error) {
            throw new ApiException(400, code, msg);
        }
    }

    static String getString(JsonObject obj, String key) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) {
            return "";
        }
        JsonElement el = obj.get(key);
        return el.isJsonPrimitive() ? el.getAsString() : "";
    }

    static String optionalStrictString(JsonObject obj, String key, String errorCode) throws ApiException {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) {
            return null;
        }
        JsonElement el = obj.get(key);
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isString()) {
            throw new ApiException(400, errorCode, key + " must be a string");
        }
        return el.getAsString();
    }

    static Integer optionalStrictInt(JsonObject obj, String key, String errorCode) throws ApiException {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) {
            return null;
        }
        JsonElement el = obj.get(key);
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isNumber()) {
            throw new ApiException(400, errorCode, key + " must be an integer");
        }
        try {
            double d = el.getAsDouble();
            if (!Double.isFinite(d) || d != Math.rint(d) || d < Integer.MIN_VALUE || d > Integer.MAX_VALUE) {
                throw new ApiException(400, errorCode, key + " must be an integer");
            }
            return el.getAsBigDecimal().intValueExact();
        } catch (ArithmeticException | NumberFormatException error) {
            throw new ApiException(400, errorCode, key + " must be an integer");
        }
    }

    static Long optionalStrictLong(JsonObject obj, String key, String errorCode) throws ApiException {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) {
            return null;
        }
        JsonElement el = obj.get(key);
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isNumber()) {
            throw new ApiException(400, errorCode, key + " must be an integer");
        }
        try {
            return el.getAsBigDecimal().longValueExact();
        } catch (ArithmeticException | NumberFormatException error) {
            throw new ApiException(400, errorCode, key + " must be an integer");
        }
    }

    static Boolean optionalStrictBoolean(JsonObject obj, String key, String errorCode) throws ApiException {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) {
            return null;
        }
        JsonElement el = obj.get(key);
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isBoolean()) {
            throw new ApiException(400, errorCode, key + " must be a boolean");
        }
        return el.getAsBoolean();
    }

    static boolean getBoolean(JsonObject obj, String key, boolean def) throws ApiException {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) {
            return def;
        }
        JsonElement el = obj.get(key);
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isBoolean()) {
            throw new ApiException(400, "invalid_body", key + " must be a boolean");
        }
        return el.getAsBoolean();
    }

    static int getIntStrict(JsonObject obj, String key, int def) throws ApiException {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) {
            return def;
        }
        JsonElement el = obj.get(key);
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isNumber()) {
            throw new ApiException(400, "invalid_body", key + " must be an integer");
        }
        try {
            return el.getAsInt();
        } catch (NumberFormatException error) {
            throw new ApiException(400, "invalid_body", key + " must be an integer");
        }
    }

    static int getInt(JsonObject obj, String key, int def) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) {
            return def;
        }
        JsonElement el = obj.get(key);
        return el.isJsonPrimitive() && el.getAsJsonPrimitive().isNumber() ? el.getAsInt() : def;
    }

    static long getLong(JsonObject obj, String key, long def) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) {
            return def;
        }
        JsonElement el = obj.get(key);
        return el.isJsonPrimitive() && el.getAsJsonPrimitive().isNumber() ? el.getAsLong() : def;
    }

    static List<String> getStringList(JsonObject obj, String key) {
        if (obj == null || !obj.has(key) || !obj.get(key).isJsonArray()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (JsonElement el : obj.getAsJsonArray(key)) {
            if (el.isJsonPrimitive()) {
                out.add(el.getAsString());
            }
        }
        return out;
    }

    static Map<String, List<String>> getStringListMap(JsonObject obj, String key) {
        if (obj == null || !obj.has(key) || !obj.get(key).isJsonObject()) {
            return Map.of();
        }
        Map<String, List<String>> out = new LinkedHashMap<>();
        for (Map.Entry<String, JsonElement> e : obj.getAsJsonObject(key).entrySet()) {
            if (e.getValue().isJsonArray()) {
                List<String> vals = new ArrayList<>();
                for (JsonElement v : e.getValue().getAsJsonArray()) {
                    if (v.isJsonPrimitive()) {
                        vals.add(v.getAsString());
                    }
                }
                out.put(e.getKey(), vals);
            }
        }
        return out;
    }

    static String clientIp(HttpExchange exchange) {
        InetSocketAddress remote = exchange.getRemoteAddress();
        if (remote == null || remote.getAddress() == null) {
            return "unknown";
        }
        return remote.getAddress().getHostAddress();
    }
}
