package dev.stonyperms.core.server;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpExchange;
import dev.stonyperms.core.ApiException;
import dev.stonyperms.core.BatchOp;
import dev.stonyperms.core.BulkConstraintRecord;
import dev.stonyperms.core.BulkUpdateSummaryRecord;
import dev.stonyperms.core.EditorApplyResult;
import dev.stonyperms.core.EditorSessionResult;
import dev.stonyperms.core.LogEntry;
import dev.stonyperms.core.MutationResult;
import dev.stonyperms.core.ParentMode;
import dev.stonyperms.core.StonyPermsClient;
import dev.stonyperms.core.TrackActionResult;
import dev.stonyperms.core.TreeSessionResult;
import dev.stonyperms.core.VerboseSessionResult;
import dev.stonyperms.core.local.JsonLocalStorage;
import dev.stonyperms.core.local.LocalPermissionManager;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static dev.stonyperms.core.server.HttpCodec.*;

/**
 * Write-tier HTTP mutation handlers (users, groups, tracks, logs, reload, bulkupdate,
 * and editor/tree/verbose session creation). Mirrors {@code stonyperms-gate/api/write.go}.
 */
final class WriteHandlers {

    private final LocalPermissionManager manager;

    WriteHandlers(LocalPermissionManager manager) {
        this.manager = manager;
    }

    // -------------------------------------------------------------------------
    // User Mutations
    // -------------------------------------------------------------------------

    ResponsePayload handleEnsureUser(HttpExchange exchange, byte[] body) throws IOException {
        String actor = parseActorHeader(exchange);
        JsonObject obj = parseJsonObjectStrict(body, "uuid", "username", "primaryGroup", "createOffline");
        String rawUuid = getString(obj, "uuid").trim();
        String username = getString(obj, "username").trim();
        String primaryGroup = getString(obj, "primaryGroup").trim();
        boolean createOffline = getBoolean(obj, "createOffline", false);

        UUID uuid = rawUuid.isEmpty() ? null : parseNonNilUuid(rawUuid);
        MutationResult res = manager.resolveOrCreateUser(uuid, username, primaryGroup, createOffline, actor);
        if (!primaryGroup.isEmpty() && !res.created() && res.user() != null
                && !res.user().primaryGroup().equalsIgnoreCase(primaryGroup)) {
            res = manager.setPrimaryGroup(res.user().uuid().toString(), primaryGroup, actor);
        }
        int status = res.created() ? 201 : 200;
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("revision", res.revision());
        payload.put("created", res.created());
        payload.put("user", JsonLocalStorage.toStoredUser(res.user()));
        return jsonPayload(status, res.revision(), payload);
    }

    ResponsePayload handleDeleteUser(HttpExchange exchange, String id) throws IOException {
        String actor = parseActorHeader(exchange);
        StonyPermsClient.DeleteUserOutcome outcome = manager.deleteUser(id, actor);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("revision", outcome.mutation().revision());
        payload.put("deleted", true);
        payload.put("uuid", outcome.deletedUuid().toString());
        return jsonPayload(200, outcome.mutation().revision(), payload);
    }

    ResponsePayload handleUserAddParent(HttpExchange exchange, String id, byte[] body) throws IOException {
        String actor = parseActorHeader(exchange);
        JsonObject obj = parseJsonObjectStrict(body,
                "group", "mode", "modifier", "durationSeconds", "expiry", "contexts", "setPrimary");
        String group = getString(obj, "group");
        ParentMode mode = parseParentMode(
                getString(obj, "mode").trim().toLowerCase(Locale.ROOT),
                getString(obj, "modifier").trim().toLowerCase(Locale.ROOT));
        long duration = getLong(obj, "durationSeconds", 0L);
        long expiry = getLong(obj, "expiry", 0L);
        validateExpiryArgs(duration, expiry, mode == ParentMode.ACCUMULATE);
        Map<String, String> contexts = parseContextsObject(obj.get("contexts"));
        boolean setPrimary = getBoolean(obj, "setPrimary", false);
        MutationResult res = manager.setParent(id, group, mode, duration, expiry, contexts, setPrimary, actor, true);
        return jsonPayload(200, res.revision(), userRecordMap(res.revision(), res.user()));
    }

    ResponsePayload handleUserRemoveParent(HttpExchange exchange, String id, String group) throws IOException {
        String actor = parseActorHeader(exchange);
        Map<String, String> q = parseQueryParams(exchange);
        boolean tempOnly = "true".equalsIgnoreCase(q.remove("tempOnly"));
        Map<String, String> contexts = parseContextsFromQuery(q);
        MutationResult res = manager.removeParent(id, group, contexts, tempOnly, actor);
        if (!res.changed()) {
            throw new ApiException(404, "parent_not_found", "parent group link does not exist");
        }
        return jsonPayload(200, res.revision(), userRecordMap(res.revision(), res.user()));
    }

    ResponsePayload handleUserPrimaryGroup(HttpExchange exchange, String id, byte[] body) throws IOException {
        String actor = parseActorHeader(exchange);
        JsonObject obj = parseJsonObjectStrict(body, "group");
        MutationResult res = manager.setPrimaryGroup(id, getString(obj, "group"), actor, true);
        return jsonPayload(200, res.revision(), userRecordMap(res.revision(), res.user()));
    }

    ResponsePayload handleSubjectSetPermission(HttpExchange exchange, boolean isUser, String subject, byte[] body)
            throws IOException {
        String actor = parseActorHeader(exchange);
        JsonObject obj = parseJsonObjectStrict(body,
                "key", "value", "durationSeconds", "expiry", "modifier", "contexts");
        String key = getString(obj, "key");
        boolean val = getBoolean(obj, "value", true);
        long duration = getLong(obj, "durationSeconds", 0L);
        long expiry = getLong(obj, "expiry", 0L);
        String modifier = parseTempModifier(getString(obj, "modifier"));
        validateExpiryArgs(duration, expiry, false);
        Map<String, String> contexts = parseContextsObject(obj.get("contexts"));
        MutationResult res = isUser
                ? manager.setPermission(subject, key, val, duration, expiry, contexts, modifier, actor, true)
                : manager.setGroupPermission(subject, key, val, duration, expiry, contexts, modifier, actor);
        return subjectPayload(isUser, res);
    }

    ResponsePayload handleSubjectDeletePermission(HttpExchange exchange, boolean isUser, String subject, byte[] body)
            throws IOException {
        String actor = parseActorHeader(exchange);
        String key;
        Map<String, String> contexts;
        boolean tempOnly;
        if (hasBody(body)) {
            JsonObject obj = parseJsonObjectStrict(body, "key", "contexts", "tempOnly");
            key = getString(obj, "key");
            contexts = parseContextsObject(obj.get("contexts"));
            tempOnly = getBoolean(obj, "tempOnly", false);
        } else {
            Map<String, String> q = parseQueryParams(exchange);
            key = q.remove("key");
            tempOnly = "true".equalsIgnoreCase(q.remove("tempOnly"));
            contexts = parseContextsFromQuery(q);
        }
        MutationResult res = isUser
                ? manager.unsetPermission(subject, key, contexts, tempOnly, actor)
                : manager.unsetGroupPermission(subject, key, contexts, tempOnly, actor);
        if (!res.changed()) {
            throw new ApiException(404, "node_not_found", "permission node does not exist");
        }
        return subjectPayload(isUser, res);
    }

    ResponsePayload handleSubjectSetMeta(HttpExchange exchange, boolean isUser, String subject, String key, byte[] body)
            throws IOException {
        String actor = parseActorHeader(exchange);
        if (!META_KEY_PATTERN.matcher(key == null ? "" : key).matches()) {
            throw new ApiException(400, "invalid_meta_key", "meta key must match ^[a-zA-Z0-9._:-]{1,64}$");
        }
        JsonObject obj = parseJsonObjectStrict(body,
                "value", "priority", "durationSeconds", "expiry", "modifier", "contexts");
        String val = getString(obj, "value");
        int priority = getIntStrict(obj, "priority", 0);
        long duration = getLong(obj, "durationSeconds", 0L);
        long expiry = getLong(obj, "expiry", 0L);
        String modifier = parseTempModifier(getString(obj, "modifier"));
        validateExpiryArgs(duration, expiry, false);
        Map<String, String> contexts = parseContextsObject(obj.get("contexts"));
        MutationResult res = isUser
                ? manager.setMeta(subject, key, val, priority, duration, expiry, contexts, modifier, actor, true)
                : manager.setGroupMeta(subject, key, val, priority, duration, expiry, contexts, modifier, actor);
        return subjectPayload(isUser, res);
    }

    ResponsePayload handleSubjectDeleteMeta(HttpExchange exchange, boolean isUser, String subject, String key, byte[] body)
            throws IOException {
        String actor = parseActorHeader(exchange);
        if (!META_KEY_PATTERN.matcher(key == null ? "" : key).matches()) {
            throw new ApiException(400, "invalid_meta_key", "meta key must match ^[a-zA-Z0-9._:-]{1,64}$");
        }
        Map<String, String> contexts;
        boolean tempOnly;
        if (hasBody(body)) {
            JsonObject obj = parseJsonObjectStrict(body, "contexts", "tempOnly");
            contexts = parseContextsObject(obj.get("contexts"));
            tempOnly = getBoolean(obj, "tempOnly", false);
        } else {
            Map<String, String> q = parseQueryParams(exchange);
            tempOnly = "true".equalsIgnoreCase(q.remove("tempOnly"));
            contexts = parseContextsFromQuery(q);
        }
        MutationResult res = isUser
                ? manager.unsetMeta(subject, key, contexts, tempOnly, actor)
                : manager.unsetGroupMeta(subject, key, contexts, tempOnly, actor);
        if (!res.changed()) {
            throw new ApiException(404, "meta_not_found", "meta key does not exist");
        }
        return subjectPayload(isUser, res);
    }

    ResponsePayload handleSubjectSetAffix(
            HttpExchange exchange, boolean isUser, boolean isPrefix, String subject, byte[] body) throws IOException {
        String actor = parseActorHeader(exchange);
        JsonObject obj = parseJsonObjectStrict(body,
                "priority", "value", "mode", "modifier", "durationSeconds", "expiry", "contexts");
        int priority = getIntStrict(obj, "priority", 0);
        String value = getString(obj, "value");
        String mode = getString(obj, "mode").trim().toLowerCase(Locale.ROOT);
        if (!mode.isEmpty() && !mode.equals("add") && !mode.equals("set")) {
            throw new ApiException(400, "invalid_mode", "mode must be add or set");
        }
        String modifier = parseTempModifier(getString(obj, "modifier"));
        long duration = getLong(obj, "durationSeconds", 0L);
        long expiry = getLong(obj, "expiry", 0L);
        validateExpiryArgs(duration, expiry, false);
        Map<String, String> contexts = parseContextsObject(obj.get("contexts"));
        MutationResult res = isUser
                ? manager.setAffix(subject, isPrefix, priority, value, duration, expiry, contexts, mode, modifier, actor, true)
                : manager.setGroupAffix(subject, isPrefix, priority, value, duration, expiry, contexts, mode, modifier, actor);
        return subjectPayload(isUser, res);
    }

    ResponsePayload handleSubjectDeleteAffix(
            HttpExchange exchange, boolean isUser, boolean isPrefix, String subject, String pathPriority, byte[] body)
            throws IOException {
        String actor = parseActorHeader(exchange);
        Map<String, String> q = parseQueryParams(exchange);
        int priority;
        String value;
        Map<String, String> contexts;
        boolean tempOnly;

        if (hasBody(body)) {
            JsonObject obj = parseJsonObjectStrict(body, "priority", "value", "contexts", "tempOnly");
            if (pathPriority != null && !pathPriority.isBlank()) {
                priority = parseIntOrThrow(pathPriority, "invalid_priority", "priority must be an integer");
            } else if (obj.has("priority") && !obj.get("priority").isJsonNull()) {
                priority = getIntStrict(obj, "priority", 0);
            } else {
                throw new ApiException(400, "invalid_priority", "priority is required");
            }
            value = getString(obj, "value");
            contexts = parseContextsObject(obj.get("contexts"));
            tempOnly = getBoolean(obj, "tempOnly", false);
        } else {
            if (pathPriority != null && !pathPriority.isBlank()) {
                priority = parseIntOrThrow(pathPriority, "invalid_priority", "priority must be an integer");
            } else if (q.containsKey("priority")) {
                priority = parseIntOrThrow(q.get("priority"), "invalid_priority", "priority must be an integer");
            } else {
                throw new ApiException(400, "invalid_priority", "priority is required");
            }
            value = q.getOrDefault("value", "");
            tempOnly = "true".equalsIgnoreCase(q.getOrDefault("tempOnly", ""));
            q.remove("priority");
            q.remove("value");
            q.remove("tempOnly");
            contexts = parseContextsFromQuery(q);
        }

        MutationResult res = isUser
                ? manager.removeAffix(subject, isPrefix, priority, value, contexts, tempOnly, actor)
                : manager.removeGroupAffix(subject, isPrefix, priority, value, contexts, tempOnly, actor);
        if (!res.changed()) {
            throw new ApiException(404,
                    isPrefix ? "prefix_not_found" : "suffix_not_found",
                    (isPrefix ? "prefix" : "suffix") + " priority does not exist");
        }
        return subjectPayload(isUser, res);
    }

    ResponsePayload handleUserTrackAction(HttpExchange exchange, String id, boolean promote, byte[] body)
            throws IOException {
        String actor = parseActorHeader(exchange);
        JsonObject obj = parseJsonObjectStrict(body, "track");
        TrackActionResult res = manager.stepUserTrack(
                id, getString(obj, "track"), promote, actor, promote);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("revision", res.revision());
        payload.put("fromGroup", res.fromGroup());
        payload.put("toGroup", res.toGroup());
        payload.put("user", JsonLocalStorage.toStoredUser(res.user()));
        return jsonPayload(200, res.revision(), payload);
    }

    ResponsePayload handleUserClear(HttpExchange exchange, String id, byte[] body) throws IOException {
        String actor = parseActorHeader(exchange);
        String scope = "all";
        if (hasBody(body)) {
            JsonObject obj = parseJsonObjectStrict(body, "scope");
            String s = getString(obj, "scope").trim().toLowerCase(Locale.ROOT);
            if (!s.isEmpty()) {
                scope = s;
            }
        }
        MutationResult res = manager.clearUser(id, scope, actor, true);
        return jsonPayload(200, res.revision(), userRecordMap(res.revision(), res.user()));
    }

    ResponsePayload handleUserBatch(HttpExchange exchange, String id, byte[] body) throws IOException {
        String actor = parseActorHeader(exchange);
        JsonObject obj = parseJsonObjectStrict(body, "operations");
        JsonArray arr = obj.has("operations") && obj.get("operations").isJsonArray()
                ? obj.getAsJsonArray("operations") : null;
        if (arr == null || arr.isEmpty() || arr.size() > MAX_BATCH_OPERATIONS) {
            throw new ApiException(400, "invalid_batch", "operations must contain 1-32 items");
        }
        List<BatchOp> ops = new ArrayList<>(arr.size());
        for (JsonElement el : arr) {
            if (!el.isJsonObject()) {
                throw new ApiException(400, "invalid_batch", "each batch operation must be an object");
            }
            JsonObject o = el.getAsJsonObject();
            for (String field : o.keySet()) {
                if (!List.of("op", "group", "key", "value", "priority",
                        "durationSeconds", "expiry", "contexts", "setPrimary").contains(field)) {
                    throw new ApiException(400, "invalid_batch", "unknown batch field \"" + field + "\"");
                }
            }
            String op = getString(o, "op").trim().toLowerCase(Locale.ROOT);
            String group = optionalStrictString(o, "group", "invalid_batch");
            String key = optionalStrictString(o, "key", "invalid_batch");
            Object val = null;
            boolean hasValue = o.has("value") && !o.get("value").isJsonNull();
            if (hasValue) {
                JsonElement ve = o.get("value");
                if (!ve.isJsonPrimitive()) {
                    throw new ApiException(400, "invalid_batch", "batch value must be a JSON primitive");
                }
                var prim = ve.getAsJsonPrimitive();
                if (prim.isBoolean()) val = prim.getAsBoolean();
                else if (prim.isString()) val = prim.getAsString();
                else if (prim.isNumber()) val = prim.getAsNumber();
            }
            switch (op) {
                case "parent_add", "parent_set", "parent_accumulate", "parent_replace", "parent_deny" -> {
                    if (hasValue) {
                        throw new ApiException(400, "invalid_batch", op + " does not accept value");
                    }
                }
                case "permission_set" -> {
                    if (hasValue && !(val instanceof Boolean)) {
                        throw new ApiException(400, "invalid_batch", "permission_set value must be a boolean");
                    }
                }
                case "meta_set" -> {
                    if (!hasValue || !(val instanceof String)) {
                        throw new ApiException(400, "invalid_meta_value", "meta_set requires a string value");
                    }
                }
                case "prefix_set", "suffix_set" -> {
                    if (!hasValue || !(val instanceof String)) {
                        throw new ApiException(400, "invalid_affix", op + " requires a string value");
                    }
                }
                default -> {
                }
            }
            Integer priority = optionalStrictInt(o, "priority", "invalid_priority");
            Long duration = optionalStrictLong(o, "durationSeconds", "invalid_expiry");
            Long expiry = optionalStrictLong(o, "expiry", "invalid_expiry");
            Map<String, String> contexts = parseContextsObject(o.get("contexts"));
            Boolean setPrimary = optionalStrictBoolean(o, "setPrimary", "invalid_batch");
            validateExpiryArgs(
                    duration == null ? 0L : duration,
                    expiry == null ? 0L : expiry,
                    "parent_accumulate".equals(op));
            ops.add(new BatchOp(op, group, key, val, priority, duration, expiry, contexts, setPrimary));
        }
        MutationResult res = manager.batchUser(id, ops, actor, true);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("revision", res.revision());
        payload.put("applied", ops.size());
        payload.put("user", JsonLocalStorage.toStoredUser(res.user()));
        return jsonPayload(200, res.revision(), payload);
    }

    ResponsePayload handleUserTrackSet(HttpExchange exchange, String id, String track, byte[] body) throws IOException {
        String actor = parseActorHeader(exchange);
        JsonObject obj = parseJsonObjectStrict(body, "group", "contexts");
        MutationResult res = manager.setUserTrack(
                id, track, getString(obj, "group"), parseContextsObject(obj.get("contexts")), actor, true);
        return jsonPayload(200, res.revision(), userRecordMap(res.revision(), res.user()));
    }

    ResponsePayload handleUserTrackClear(HttpExchange exchange, String id, String track) throws IOException {
        String actor = parseActorHeader(exchange);
        Map<String, String> contexts = parseContextsFromQuery(parseQueryParams(exchange));
        MutationResult res = manager.clearUserTrack(id, track, contexts, actor);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("revision", res.revision());
        payload.put("removed", res.changed());
        payload.put("user", JsonLocalStorage.toStoredUser(res.user()));
        return jsonPayload(200, res.revision(), payload);
    }

    // -------------------------------------------------------------------------
    // Group, Track, Admin & Session Mutations
    // -------------------------------------------------------------------------

    ResponsePayload handleCreateGroup(HttpExchange exchange, byte[] body) throws IOException {
        String actor = parseActorHeader(exchange);
        JsonObject obj = parseJsonObjectStrict(body, "name", "weight", "displayName");
        MutationResult res = manager.createGroup(
                getString(obj, "name"), getIntStrict(obj, "weight", 0), getString(obj, "displayName"), actor);
        return jsonPayload(201, res.revision(), groupRecordMap(res.revision(), res.group()));
    }

    ResponsePayload handlePatchGroup(HttpExchange exchange, String name, byte[] body) throws IOException {
        String actor = parseActorHeader(exchange);
        JsonObject obj = parseJsonObjectStrict(body, "weight", "displayName");
        Integer weight = obj.has("weight") && !obj.get("weight").isJsonNull()
                ? getIntStrict(obj, "weight", 0) : null;
        String displayName = obj.has("displayName") && !obj.get("displayName").isJsonNull()
                ? obj.get("displayName").getAsString() : null;
        if (weight == null && displayName == null) {
            throw new ApiException(400, "invalid_body", "at least one of weight or displayName must be provided");
        }
        MutationResult res = manager.patchGroup(name, weight, displayName, actor);
        return jsonPayload(200, res.revision(), groupRecordMap(res.revision(), res.group()));
    }

    ResponsePayload handleDeleteGroup(HttpExchange exchange, String name) throws IOException {
        String actor = parseActorHeader(exchange);
        MutationResult res = manager.deleteGroup(name, actor);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("revision", res.revision());
        payload.put("deleted", true);
        payload.put("group", name.trim().toLowerCase(Locale.ROOT));
        return jsonPayload(200, res.revision(), payload);
    }

    ResponsePayload handleGroupAddParent(HttpExchange exchange, String name, byte[] body) throws IOException {
        String actor = parseActorHeader(exchange);
        JsonObject obj = parseJsonObjectStrict(body,
                "group", "mode", "modifier", "durationSeconds", "expiry", "contexts");
        ParentMode mode = parseParentMode(
                getString(obj, "mode").trim().toLowerCase(Locale.ROOT),
                getString(obj, "modifier").trim().toLowerCase(Locale.ROOT));
        long duration = getLong(obj, "durationSeconds", 0L);
        long expiry = getLong(obj, "expiry", 0L);
        validateExpiryArgs(duration, expiry, mode == ParentMode.ACCUMULATE);
        MutationResult res = manager.addGroupParent(
                name, getString(obj, "group"), mode, duration, expiry, parseContextsObject(obj.get("contexts")), actor);
        return jsonPayload(200, res.revision(), groupRecordMap(res.revision(), res.group()));
    }

    ResponsePayload handleGroupRemoveParent(HttpExchange exchange, String name, String pathParent, byte[] body)
            throws IOException {
        String actor = parseActorHeader(exchange);
        String parent;
        Map<String, String> contexts;
        boolean tempOnly;
        if (pathParent != null && !pathParent.isBlank()) {
            parent = pathParent;
            Map<String, String> q = parseQueryParams(exchange);
            tempOnly = "true".equalsIgnoreCase(q.remove("tempOnly"));
            contexts = parseContextsFromQuery(q);
        } else if (hasBody(body)) {
            JsonObject obj = parseJsonObjectStrict(body, "group", "tempOnly", "contexts");
            parent = getString(obj, "group");
            tempOnly = getBoolean(obj, "tempOnly", false);
            contexts = parseContextsObject(obj.get("contexts"));
        } else {
            Map<String, String> q = parseQueryParams(exchange);
            parent = q.remove("group");
            tempOnly = "true".equalsIgnoreCase(q.remove("tempOnly"));
            contexts = parseContextsFromQuery(q);
        }
        MutationResult res = manager.removeGroupParent(name, parent, contexts, tempOnly, actor);
        if (!res.changed()) {
            throw new ApiException(404, "parent_not_found", "parent group link does not exist");
        }
        return jsonPayload(200, res.revision(), groupRecordMap(res.revision(), res.group()));
    }

    ResponsePayload handleGroupTrackSet(HttpExchange exchange, String name, String track, byte[] body)
            throws IOException {
        String actor = parseActorHeader(exchange);
        JsonObject obj = parseJsonObjectStrict(body, "group", "contexts");
        MutationResult res = manager.setGroupTrack(
                name, track, getString(obj, "group"), parseContextsObject(obj.get("contexts")), actor);
        return jsonPayload(200, res.revision(), groupRecordMap(res.revision(), res.group()));
    }

    ResponsePayload handleGroupTrackClear(HttpExchange exchange, String name, String track) throws IOException {
        String actor = parseActorHeader(exchange);
        Map<String, String> contexts = parseContextsFromQuery(parseQueryParams(exchange));
        MutationResult res = manager.clearGroupTrack(name, track, contexts, actor);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("revision", res.revision());
        payload.put("removed", res.changed());
        payload.put("group", JsonLocalStorage.toStoredGroup(res.group()));
        return jsonPayload(200, res.revision(), payload);
    }

    ResponsePayload handleCreateTrack(HttpExchange exchange, byte[] body) throws IOException {
        String actor = parseActorHeader(exchange);
        JsonObject obj = parseJsonObjectStrict(body, "name", "groups");
        MutationResult res = manager.createTrack(getString(obj, "name"), getStringList(obj, "groups"), actor);
        return jsonPayload(201, res.revision(), trackRecordMap(res.revision(), res.track()));
    }

    ResponsePayload handlePutTrack(HttpExchange exchange, String name, byte[] body) throws IOException {
        String actor = parseActorHeader(exchange);
        JsonObject obj = parseJsonObjectStrict(body, "groups");
        MutationResult res = manager.putTrack(name, getStringList(obj, "groups"), actor);
        return jsonPayload(200, res.revision(), trackRecordMap(res.revision(), res.track()));
    }

    ResponsePayload handleDeleteTrack(HttpExchange exchange, String name) throws IOException {
        String actor = parseActorHeader(exchange);
        MutationResult res = manager.deleteTrack(name, actor);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("revision", res.revision());
        payload.put("deleted", true);
        payload.put("track", name.trim().toLowerCase(Locale.ROOT));
        return jsonPayload(200, res.revision(), payload);
    }

    ResponsePayload handleLogs(HttpExchange exchange) throws IOException {
        Map<String, String> q = parseQueryParams(exchange);
        int limit = 50;
        String rawLimit = q.getOrDefault("limit", "").trim();
        if (!rawLimit.isEmpty()) {
            int parsed = parseIntOrThrow(rawLimit, "invalid_query", "limit must be a positive integer");
            if (parsed <= 0) {
                throw new ApiException(400, "invalid_query", "limit must be a positive integer");
            }
            limit = Math.min(parsed, 1000);
        }
        List<LogEntry> entries = manager.queryLogs(
                limit,
                q.getOrDefault("targetType", ""),
                q.getOrDefault("target", ""),
                q.getOrDefault("actor", ""));
        long rev = manager.revision();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("revision", rev);
        payload.put("logs", entries);
        return jsonPayload(200, rev, payload);
    }

    ResponsePayload handleReload(HttpExchange exchange) throws IOException {
        String actor = parseActorHeader(exchange);
        MutationResult res = manager.reload(actor);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("revision", res.revision());
        payload.put("reloaded", true);
        return jsonPayload(200, res.revision(), payload);
    }

    ResponsePayload handleBulkUpdate(HttpExchange exchange, byte[] body) throws IOException {
        String actor = parseActorHeader(exchange);
        JsonObject obj = parseJsonObjectStrict(body,
                "scope", "action", "field", "value", "constraints", "dryRun");
        List<BulkConstraintRecord> constraints = new ArrayList<>();
        if (obj.has("constraints") && obj.get("constraints").isJsonArray()) {
            for (JsonElement el : obj.getAsJsonArray("constraints")) {
                if (el.isJsonObject()) {
                    JsonObject co = el.getAsJsonObject();
                    for (String field : co.keySet()) {
                        if (!List.of("field", "operator", "pattern").contains(field)) {
                            throw new ApiException(400, "invalid_body",
                                    "unknown constraint field \"" + field + "\"");
                        }
                    }
                    constraints.add(new BulkConstraintRecord(
                            getString(co, "field"), getString(co, "operator"), getString(co, "pattern")));
                } else {
                    throw new ApiException(400, "invalid_body", "each constraint must be a JSON object");
                }
            }
        }
        BulkUpdateSummaryRecord summary = manager.bulkUpdate(
                getString(obj, "scope"),
                getString(obj, "action"),
                getString(obj, "field"),
                getString(obj, "value"),
                constraints,
                getBoolean(obj, "dryRun", false),
                actor);
        return jsonPayload(200, summary.revision(), summary);
    }

    ResponsePayload handleCreateEditorSession(HttpExchange exchange, byte[] body) throws IOException {
        JsonObject obj = hasBody(body)
                ? parseJsonObjectStrict(body,
                        "actor", "commandAlias", "targetType", "target", "filter", "extraPermissions", "extraContexts")
                : new JsonObject();
        EditorSessionResult created = manager.createEditorSession(
                getString(obj, "actor"),
                getString(obj, "commandAlias"),
                getString(obj, "targetType"),
                getString(obj, "target"),
                getString(obj, "filter"),
                getStringList(obj, "extraPermissions"),
                getStringListMap(obj, "extraContexts"));
        return jsonPayload(201, -1L, created);
    }

    ResponsePayload handleApplyEdits(HttpExchange exchange, byte[] body) throws IOException {
        JsonObject obj = parseJsonObjectStrict(body, "code", "actor");
        String code = getString(obj, "code").trim();
        if (code.isEmpty()) {
            throw new ApiException(400, "invalid_code", "code is required");
        }
        EditorApplyResult summary = manager.applyEditorCode(code, getString(obj, "actor"));
        return jsonPayload(200, summary.revision(), editorApplyMap(summary));
    }

    ResponsePayload handleCreateVerboseSession(HttpExchange exchange, byte[] body) throws IOException {
        JsonObject obj = hasBody(body)
                ? parseJsonObjectStrict(body, "actor", "commandAlias")
                : new JsonObject();
        VerboseSessionResult created = manager.createVerboseSessionStoppingRecording(
                getString(obj, "actor"),
                getString(obj, "commandAlias"));
        return jsonPayload(201, -1L, created);
    }

    ResponsePayload handleCreateTreeSession(HttpExchange exchange, byte[] body) throws IOException {
        JsonObject obj = hasBody(body)
                ? parseJsonObjectStrict(body,
                        "root", "actor", "commandAlias", "extraPermissions", "player", "contexts")
                : new JsonObject();
        TreeSessionResult created = manager.createTreeSession(
                getString(obj, "root"),
                getString(obj, "actor"),
                getString(obj, "commandAlias"),
                getStringList(obj, "extraPermissions"),
                getString(obj, "player"),
                parseContextsObject(obj.get("contexts")));
        return jsonPayload(201, -1L, created);
    }

    private static ResponsePayload subjectPayload(boolean isUser, MutationResult res) {
        return isUser
                ? jsonPayload(200, res.revision(), userRecordMap(res.revision(), res.user()))
                : jsonPayload(200, res.revision(), groupRecordMap(res.revision(), res.group()));
    }
}
