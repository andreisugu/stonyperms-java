package dev.stonyperms.core.local;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.stonyperms.core.ApiException;
import dev.stonyperms.core.GroupRecord;
import dev.stonyperms.core.MetaEntry;
import dev.stonyperms.core.Node;
import dev.stonyperms.core.ParentEntry;
import dev.stonyperms.core.PriorityMeta;
import dev.stonyperms.core.TrackRecord;
import dev.stonyperms.core.UserRecord;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Converts LuckPerms v5 (and legacy v4) JSON exports ({@code /lp export}) into canonical
 * StonyPerms records, matching {@code stonyperms-gate/manager/luckperms_import.go}.
 */
public final class LuckPermsImporter {

    private static final int MAX_EXPANDED_CONTEXTS = 64;

    private LuckPermsImporter() {
    }

    public record ExportBundle(
            int schemaVersion,
            long exportedAt,
            String exportedBy,
            List<GroupRecord> groups,
            List<TrackRecord> tracks,
            List<UserRecord> users) {
    }

    /**
     * Returns true when the JSON document looks like a LuckPerms export (where
     * {@code groups}/{@code tracks}/{@code users} are objects keyed by name/UUID rather than
     * StonyPerms arrays).
     */
    public static boolean isLuckPermsExport(byte[] jsonBytes) {
        if (jsonBytes == null || jsonBytes.length == 0) {
            return false;
        }
        try {
            JsonElement root = JsonParser.parseString(new String(jsonBytes, StandardCharsets.UTF_8));
            if (!root.isJsonObject()) {
                return false;
            }
            return isLuckPermsExport(root.getAsJsonObject());
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    public static boolean isLuckPermsExport(JsonObject obj) {
        if (obj == null) {
            return false;
        }
        if (obj.has("schemaVersion") && obj.get("schemaVersion").isJsonPrimitive()) {
            try {
                if (obj.get("schemaVersion").getAsInt() > 0) {
                    return false;
                }
            } catch (RuntimeException ignored) {
                // fall through
            }
        }
        for (String field : new String[]{"groups", "tracks", "users"}) {
            if (!obj.has(field) || obj.get(field).isJsonNull()) {
                continue;
            }
            if (obj.get(field).isJsonObject()) {
                return true;
            }
            if (obj.get(field).isJsonArray()) {
                return false;
            }
        }
        return obj.has("metadata");
    }

    public static ExportBundle convert(byte[] jsonBytes) throws ApiException {
        return convert(jsonBytes, "default");
    }

    public static ExportBundle convert(byte[] jsonBytes, String defaultGroup) throws ApiException {
        String fallbackPrimary = (defaultGroup == null || defaultGroup.isBlank())
                ? "default"
                : defaultGroup.trim().toLowerCase(Locale.ROOT);
        JsonObject root;
        try {
            JsonElement parsed = JsonParser.parseString(new String(jsonBytes, StandardCharsets.UTF_8));
            if (!parsed.isJsonObject()) {
                throw new ApiException(400, "invalid_bundle", "LuckPerms export must be a JSON object");
            }
            root = parsed.getAsJsonObject();
        } catch (ApiException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new ApiException(400, "invalid_bundle", "invalid LuckPerms export JSON: " + e.getMessage());
        }

        if (!isLuckPermsExport(root)) {
            throw new ApiException(400, "invalid_bundle", "input is not a LuckPerms export JSON document");
        }

        List<GroupRecord> groups = new ArrayList<>();
        if (root.has("groups") && root.get("groups").isJsonObject()) {
            TreeMap<String, JsonObject> sortedGroups = new TreeMap<>();
            for (Map.Entry<String, JsonElement> entry : root.getAsJsonObject("groups").entrySet()) {
                if (entry.getValue().isJsonObject()) {
                    sortedGroups.put(entry.getKey(), entry.getValue().getAsJsonObject());
                }
            }
            for (Map.Entry<String, JsonObject> entry : sortedGroups.entrySet()) {
                String cleanName = entry.getKey() == null ? "" : entry.getKey().trim().toLowerCase(Locale.ROOT);
                if (cleanName.isEmpty()) {
                    continue;
                }
                groups.add(convertGroup(cleanName, entry.getValue()));
            }
        }

        List<TrackRecord> tracks = new ArrayList<>();
        if (root.has("tracks") && root.get("tracks").isJsonObject()) {
            TreeMap<String, JsonObject> sortedTracks = new TreeMap<>();
            for (Map.Entry<String, JsonElement> entry : root.getAsJsonObject("tracks").entrySet()) {
                if (entry.getValue().isJsonObject()) {
                    sortedTracks.put(entry.getKey(), entry.getValue().getAsJsonObject());
                }
            }
            for (Map.Entry<String, JsonObject> entry : sortedTracks.entrySet()) {
                String cleanName = entry.getKey() == null ? "" : entry.getKey().trim().toLowerCase(Locale.ROOT);
                if (cleanName.isEmpty()) {
                    continue;
                }
                List<String> trackGroups = new ArrayList<>();
                JsonObject trackObj = entry.getValue();
                if (trackObj.has("groups") && trackObj.get("groups").isJsonArray()) {
                    for (JsonElement gEl : trackObj.getAsJsonArray("groups")) {
                        if (gEl.isJsonPrimitive()) {
                            String gn = gEl.getAsString().trim().toLowerCase(Locale.ROOT);
                            if (!gn.isEmpty() && !trackGroups.contains(gn)) {
                                trackGroups.add(gn);
                            }
                        }
                    }
                }
                tracks.add(new TrackRecord(cleanName, trackGroups));
            }
        }

        List<UserRecord> users = new ArrayList<>();
        if (root.has("users") && root.get("users").isJsonObject()) {
            TreeMap<String, JsonObject> sortedUsers = new TreeMap<>();
            for (Map.Entry<String, JsonElement> entry : root.getAsJsonObject("users").entrySet()) {
                if (entry.getValue().isJsonObject()) {
                    sortedUsers.put(entry.getKey(), entry.getValue().getAsJsonObject());
                }
            }
            for (Map.Entry<String, JsonObject> entry : sortedUsers.entrySet()) {
                UUID parsedId;
                try {
                    parsedId = UUID.fromString(entry.getKey().trim());
                } catch (IllegalArgumentException ignored) {
                    continue;
                }
                if (parsedId.getMostSignificantBits() == 0L && parsedId.getLeastSignificantBits() == 0L) {
                    continue;
                }
                users.add(convertUser(parsedId, entry.getValue(), fallbackPrimary));
            }
        }

        return new ExportBundle(1, Instant.now().getEpochSecond(), "luckperms-import", groups, tracks, users);
    }

    private static GroupRecord convertGroup(String name, JsonObject obj) {
        int weight = 0;
        boolean hasWeight = false;
        String displayName = "";
        List<ParentEntry> parents = new ArrayList<>();
        List<Node> nodes = new ArrayList<>();
        Map<String, String> meta = new LinkedHashMap<>();
        List<MetaEntry> metaEntries = new ArrayList<>();
        List<PriorityMeta> prefixes = new ArrayList<>();
        List<PriorityMeta> suffixes = new ArrayList<>();

        JsonArray rawNodes = obj.has("nodes") && obj.get("nodes").isJsonArray()
                ? obj.getAsJsonArray("nodes") : null;
        if (rawNodes != null) {
            for (JsonElement el : rawNodes) {
                if (!el.isJsonObject()) {
                    continue;
                }
                JsonObject n = el.getAsJsonObject();
                String key = nodeKey(n);
                if (key.isEmpty()) {
                    continue;
                }
                boolean value = nodeBool(n, "value", true);
                long expiry = nodeLong(n, "expiry", 0L);
                String kind = classifyNode(nodeString(n, "type"), key);
                List<Map<String, String>> ctxSets = expandContexts(n);

                switch (kind) {
                    case "weight" -> {
                        if (!value) continue;
                        List<String> parts = splitKey(key, 2);
                        if (parts.size() == 2) {
                            try {
                                int w = Integer.parseInt(parts.get(1).trim());
                                if (!hasWeight || w > weight) {
                                    weight = w;
                                    hasWeight = true;
                                }
                            } catch (NumberFormatException ignored) {
                            }
                        }
                    }
                    case "display_name" -> {
                        if (!value) continue;
                        List<String> parts = splitKey(key, 2);
                        if (parts.size() == 2 && !parts.get(1).trim().isEmpty()) {
                            displayName = parts.get(1);
                        }
                    }
                    case "inheritance" -> {
                        if (!value) continue;
                        List<String> parts = splitKey(key, 2);
                        if (parts.size() == 2) {
                            String parent = parts.get(1).trim().toLowerCase(Locale.ROOT);
                            if (!parent.isEmpty() && !parent.equals(name)) {
                                for (Map<String, String> ctx : ctxSets) {
                                    parents.add(new ParentEntry(parent, expiry, ctx));
                                }
                            }
                        }
                    }
                    case "prefix" -> {
                        if (!value) continue;
                        AffixSpec affix = parseAffix(key);
                        if (affix != null) {
                            for (Map<String, String> ctx : ctxSets) {
                                prefixes.add(new PriorityMeta(affix.priority, affix.value, expiry, ctx));
                            }
                        }
                    }
                    case "suffix" -> {
                        if (!value) continue;
                        AffixSpec affix = parseAffix(key);
                        if (affix != null) {
                            for (Map<String, String> ctx : ctxSets) {
                                suffixes.add(new PriorityMeta(affix.priority, affix.value, expiry, ctx));
                            }
                        }
                    }
                    case "meta" -> {
                        if (!value) continue;
                        MetaSpec ms = parseMeta(key);
                        if (ms != null) {
                            for (Map<String, String> ctx : ctxSets) {
                                if (ctx.isEmpty() && expiry <= 0L) {
                                    meta.put(ms.key, ms.value);
                                } else {
                                    metaEntries.add(new MetaEntry(ms.key, ms.value, 0, expiry, ctx));
                                }
                            }
                        }
                    }
                    case "regex_permission" -> {
                        String rk = key.toLowerCase(Locale.ROOT).startsWith("r=") ? key : "r=" + key;
                        for (Map<String, String> ctx : ctxSets) {
                            nodes.add(new Node(rk, value, expiry, ctx));
                        }
                    }
                    default -> {
                        String lowerKey = key.trim().toLowerCase(Locale.ROOT);
                        for (Map<String, String> ctx : ctxSets) {
                            nodes.add(new Node(lowerKey, value, expiry, ctx));
                        }
                    }
                }
            }
        }
        return new GroupRecord(name, displayName, weight, parents, nodes, meta, prefixes, suffixes, metaEntries);
    }

    private static UserRecord convertUser(UUID id, JsonObject obj, String defaultGroup) {
        String username = nodeString(obj, "username").trim();
        String primaryGroup = nodeString(obj, "primaryGroup").trim().toLowerCase(Locale.ROOT);
        if (primaryGroup.isEmpty()) {
            primaryGroup = (defaultGroup == null || defaultGroup.isBlank()) ? "default" : defaultGroup;
        }
        List<ParentEntry> parents = new ArrayList<>();
        List<Node> nodes = new ArrayList<>();
        Map<String, String> meta = new LinkedHashMap<>();
        List<MetaEntry> metaEntries = new ArrayList<>();
        List<PriorityMeta> prefixes = new ArrayList<>();
        List<PriorityMeta> suffixes = new ArrayList<>();

        JsonArray rawNodes = obj.has("nodes") && obj.get("nodes").isJsonArray()
                ? obj.getAsJsonArray("nodes") : null;
        if (rawNodes != null) {
            for (JsonElement el : rawNodes) {
                if (!el.isJsonObject()) {
                    continue;
                }
                JsonObject n = el.getAsJsonObject();
                String key = nodeKey(n);
                if (key.isEmpty()) {
                    continue;
                }
                boolean value = nodeBool(n, "value", true);
                long expiry = nodeLong(n, "expiry", 0L);
                String kind = classifyNode(nodeString(n, "type"), key);
                List<Map<String, String>> ctxSets = expandContexts(n);

                switch (kind) {
                    case "weight", "display_name" -> {
                        // Group-only metadata in LuckPerms.
                    }
                    case "inheritance" -> {
                        if (!value) continue;
                        List<String> parts = splitKey(key, 2);
                        if (parts.size() == 2) {
                            String parent = parts.get(1).trim().toLowerCase(Locale.ROOT);
                            if (!parent.isEmpty()) {
                                for (Map<String, String> ctx : ctxSets) {
                                    parents.add(new ParentEntry(parent, expiry, ctx));
                                }
                            }
                        }
                    }
                    case "prefix" -> {
                        if (!value) continue;
                        AffixSpec affix = parseAffix(key);
                        if (affix != null) {
                            for (Map<String, String> ctx : ctxSets) {
                                prefixes.add(new PriorityMeta(affix.priority, affix.value, expiry, ctx));
                            }
                        }
                    }
                    case "suffix" -> {
                        if (!value) continue;
                        AffixSpec affix = parseAffix(key);
                        if (affix != null) {
                            for (Map<String, String> ctx : ctxSets) {
                                suffixes.add(new PriorityMeta(affix.priority, affix.value, expiry, ctx));
                            }
                        }
                    }
                    case "meta" -> {
                        if (!value) continue;
                        MetaSpec ms = parseMeta(key);
                        if (ms != null) {
                            for (Map<String, String> ctx : ctxSets) {
                                if (ctx.isEmpty() && expiry <= 0L) {
                                    meta.put(ms.key, ms.value);
                                } else {
                                    metaEntries.add(new MetaEntry(ms.key, ms.value, 0, expiry, ctx));
                                }
                            }
                        }
                    }
                    case "regex_permission" -> {
                        String rk = key.toLowerCase(Locale.ROOT).startsWith("r=") ? key : "r=" + key;
                        for (Map<String, String> ctx : ctxSets) {
                            nodes.add(new Node(rk, value, expiry, ctx));
                        }
                    }
                    default -> {
                        String lowerKey = key.trim().toLowerCase(Locale.ROOT);
                        for (Map<String, String> ctx : ctxSets) {
                            nodes.add(new Node(lowerKey, value, expiry, ctx));
                        }
                    }
                }
            }
        }
        return new UserRecord(id, username, primaryGroup, parents, nodes, meta, prefixes, suffixes, metaEntries);
    }

    private record AffixSpec(int priority, String value) {
    }

    private record MetaSpec(String key, String value) {
    }

    private static AffixSpec parseAffix(String key) {
        List<String> parts = splitKey(key, 3);
        if (parts.size() < 3) {
            return null;
        }
        try {
            int prio = Integer.parseInt(parts.get(1).trim());
            return new AffixSpec(prio, parts.get(2));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static MetaSpec parseMeta(String key) {
        List<String> parts = splitKey(key, 3);
        if (parts.size() < 3) {
            return null;
        }
        String mk = parts.get(1).trim();
        if (mk.isEmpty()) {
            return null;
        }
        return new MetaSpec(mk, parts.get(2));
    }

    private static String classifyNode(String rawType, String key) {
        String t = rawType == null ? "" : rawType.trim().toLowerCase(Locale.ROOT);
        switch (t) {
            case "weight", "display_name", "inheritance", "prefix", "suffix", "meta", "regex_permission", "permission" -> {
                return t;
            }
            case "displayname" -> {
                return "display_name";
            }
            default -> {
            }
        }
        String lower = key.toLowerCase(Locale.ROOT);
        if (lower.startsWith("weight.")) return "weight";
        if (lower.startsWith("displayname.")) return "display_name";
        if (lower.startsWith("group.")) return "inheritance";
        if (lower.startsWith("prefix.")) return "prefix";
        if (lower.startsWith("suffix.")) return "suffix";
        if (lower.startsWith("meta.")) return "meta";
        if (lower.startsWith("r=")) return "regex_permission";
        return "permission";
    }

    static List<String> splitKey(String s, int maxParts) {
        List<String> out = new ArrayList<>(Math.max(1, maxParts));
        StringBuilder buf = new StringBuilder();
        boolean escaped = false;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (escaped) {
                buf.append(ch);
                escaped = false;
                continue;
            }
            if (ch == '\\') {
                escaped = true;
                continue;
            }
            if (ch == '.' && out.size() < maxParts - 1) {
                out.add(buf.toString());
                buf.setLength(0);
                continue;
            }
            buf.append(ch);
        }
        if (escaped) {
            buf.append('\\');
        }
        out.add(buf.toString());
        return out;
    }

    private static List<Map<String, String>> expandContexts(JsonObject node) {
        JsonObject ctxObj = null;
        if (node.has("context") && node.get("context").isJsonObject()) {
            ctxObj = node.getAsJsonObject("context");
        } else if (node.has("contexts") && node.get("contexts").isJsonObject()) {
            ctxObj = node.getAsJsonObject("contexts");
        }
        if (ctxObj == null || ctxObj.isEmpty()) {
            return List.of(Map.of());
        }
        TreeMap<String, List<String>> sorted = new TreeMap<>();
        for (Map.Entry<String, JsonElement> entry : ctxObj.entrySet()) {
            String ck = entry.getKey() == null ? "" : entry.getKey().trim().toLowerCase(Locale.ROOT);
            if (ck.isEmpty()) {
                continue;
            }
            List<String> vals = parseContextValues(entry.getValue());
            if (!vals.isEmpty()) {
                sorted.put(ck, vals);
            }
        }
        if (sorted.isEmpty()) {
            return List.of(Map.of());
        }
        List<Map<String, String>> combos = new ArrayList<>();
        combos.add(new LinkedHashMap<>());
        for (Map.Entry<String, List<String>> entry : sorted.entrySet()) {
            List<Map<String, String>> next = new ArrayList<>();
            for (Map<String, String> base : combos) {
                for (String val : entry.getValue()) {
                    if (next.size() >= MAX_EXPANDED_CONTEXTS) {
                        break;
                    }
                    Map<String, String> copy = new LinkedHashMap<>(base);
                    copy.put(entry.getKey(), val);
                    next.add(Collections.unmodifiableMap(copy));
                }
                if (next.size() >= MAX_EXPANDED_CONTEXTS) {
                    break;
                }
            }
            if (!next.isEmpty()) {
                combos = next;
            }
        }
        return combos;
    }

    private static List<String> parseContextValues(JsonElement el) {
        if (el == null || el.isJsonNull()) {
            return List.of();
        }
        if (el.isJsonPrimitive()) {
            String s = el.getAsString().trim();
            return s.isEmpty() ? List.of() : List.of(s);
        }
        if (el.isJsonArray()) {
            List<String> out = new ArrayList<>();
            for (JsonElement item : el.getAsJsonArray()) {
                if (item.isJsonPrimitive()) {
                    String s = item.getAsString().trim();
                    if (!s.isEmpty()) {
                        out.add(s);
                    }
                }
            }
            return out;
        }
        return List.of();
    }

    private static String nodeKey(JsonObject obj) {
        String key = nodeString(obj, "key");
        if (!key.isBlank()) {
            return key;
        }
        String perm = nodeString(obj, "permission");
        return perm.isBlank() ? "" : perm;
    }

    private static String nodeString(JsonObject obj, String field) {
        if (!obj.has(field) || !obj.get(field).isJsonPrimitive()) {
            return "";
        }
        return obj.get(field).getAsString();
    }

    private static boolean nodeBool(JsonObject obj, String field, boolean fallback) {
        if (!obj.has(field) || !obj.get(field).isJsonPrimitive()) {
            return fallback;
        }
        try {
            return obj.get(field).getAsBoolean();
        } catch (RuntimeException ignored) {
            return fallback;
        }
    }

    private static long nodeLong(JsonObject obj, String field, long fallback) {
        if (!obj.has(field) || !obj.get(field).isJsonPrimitive()) {
            return fallback;
        }
        try {
            return obj.get(field).getAsLong();
        } catch (RuntimeException ignored) {
            return fallback;
        }
    }
}
