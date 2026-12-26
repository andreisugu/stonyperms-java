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
        JsonObject obj = parseJsonObject(body);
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
        ensureWriteUser(id, actor);
        JsonObject obj = parseJsonObject(body);
        String group = getString(obj, "group");
        ParentMode mode = parseParentMode(
                getString(obj, "mode").trim().toLowerCase(Locale.ROOT),
                getString(obj, "modifier").trim().toLowerCase(Locale.ROOT));
        long duration = getLong(obj, "durationSeconds", 0L);
        long expiry = getLong(obj, "expiry", 0L);
        validateExpiryArgs(duration, expiry, mode == ParentMode.ACCUMULATE);
        Map<String, String> contexts = parseContextsObject(obj.get("contexts"));
        boolean setPrimary = getBoolean(obj, "setPrimary", false);
        MutationResult res = manager.setParent(id, group, mode, duration, expiry, contexts, setPrimary, actor);
        return jsonPayload(200, res.revision(), userRecordMap(res.revision(), res.user()));
    }

    ResponsePayload handleUserRemoveParent(HttpExchange exchange, String id, String group) throws IOException {
        String actor = parseActorHeader(exchange);
        Map<String, String> q = parseQueryParams(exchange);
        boolean tempOnly = "true".equalsIgnoreCase(q.remove("tempOnly"));
        Map<String, String> contexts = parseContextsFromQuery(q);
        long revBefore = manager.revision();
        MutationResult res = manager.removeParent(id, group, contexts, tempOnly, actor);
        if (res.revision() == revBefore) {
            throw new ApiException(404, "parent_not_found", "parent group link does not exist");
        }
        return jsonPayload(200, res.revision(), userRecordMap(res.revision(), res.user()));
    }

    ResponsePayload handleUserPrimaryGroup(HttpExchange exchange, String id, byte[] body) throws IOException {
        String actor = parseActorHeader(exchange);
        ensureWriteUser(id, actor);
        JsonObject obj = parseJsonObject(body);
        MutationResult res = manager.setPrimaryGroup(id, getString(obj, "group"), actor);
        return jsonPayload(200, res.revision(), userRecordMap(res.revision(), res.user()));
    }

    ResponsePayload handleSubjectSetPermission(HttpExchange exchange, boolean isUser, String subject, byte[] body)
            throws IOException {
        String actor = parseActorHeader(exchange);
        if (isUser) {
            ensureWriteUser(subject, actor);
        }
        JsonObject obj = parseJsonObject(body);
        String key = getString(obj, "key");
        boolean val = getBoolean(obj, "value", true);
        long duration = getLong(obj, "durationSeconds", 0L);
        long expiry = getLong(obj, "expiry", 0L);
        String modifier = parseTempModifier(getString(obj, "modifier"));
        validateExpiryArgs(duration, expiry, false);
        Map<String, String> contexts = parseContextsObject(obj.get("contexts"));
        MutationResult res = isUser
                ? manager.setPermission(subject, key, val, duration, expiry, contexts, modifier, actor)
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
            JsonObject obj = parseJsonObject(body);
            key = getString(obj, "key");
            contexts = parseContextsObject(obj.get("contexts"));
            tempOnly = getBoolean(obj, "tempOnly", false);
        } else {
            Map<String, String> q = parseQueryParams(exchange);
            key = q.remove("key");
            tempOnly = "true".equalsIgnoreCase(q.remove("tempOnly"));
            contexts = parseContextsFromQuery(q);
        }
        long revBefore = manager.revision();
        MutationResult res = isUser
                ? manager.unsetPermission(subject, key, contexts, tempOnly, actor)
                : manager.unsetGroupPermission(subject, key, contexts, tempOnly, actor);
        if (res.revision() == revBefore) {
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
        if (isUser) {
            ensureWriteUser(subject, actor);
        }
        JsonObject obj = parseJsonObject(body);
        String val = getString(obj, "value");
        long duration = getLong(obj, "durationSeconds", 0L);
        long expiry = getLong(obj, "expiry", 0L);
        String modifier = parseTempModifier(getString(obj, "modifier"));
        validateExpiryArgs(duration, expiry, false);
        Map<String, String> contexts = parseContextsObject(obj.get("contexts"));
        MutationResult res = isUser
                ? manager.setMeta(subject, key, val, duration, expiry, contexts, modifier, actor)
                : manager.setGroupMeta(subject, key, val, duration, expiry, contexts, modifier, actor);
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
            JsonObject obj = parseJsonObject(body);
            contexts = parseContextsObject(obj.get("contexts"));
            tempOnly = getBoolean(obj, "tempOnly", false);
        } else {
            Map<String, String> q = parseQueryParams(exchange);
            tempOnly = "true".equalsIgnoreCase(q.remove("tempOnly"));
            contexts = parseContextsFromQuery(q);
        }
        long revBefore = manager.revision();
        MutationResult res = isUser
                ? manager.unsetMeta(subject, key, contexts, tempOnly, actor)
                : manager.unsetGroupMeta(subject, key, contexts, tempOnly, actor);
        if (res.revision() == revBefore) {
            throw new ApiException(404, "meta_not_found", "meta key does not exist");
        }
        return subjectPayload(isUser, res);
    }

    ResponsePayload handleSubjectSetAffix(
            HttpExchange exchange, boolean isUser, boolean isPrefix, String subject, byte[] body) throws IOException {
        String actor = parseActorHeader(exchange);
        if (isUser) {
            ensureWriteUser(subject, actor);
        }
        JsonObject obj = parseJsonObject(body);
        int priority = getInt(obj, "priority", 0);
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
                ? manager.setAffix(subject, isPrefix, priority, value, duration, expiry, contexts, mode, modifier, actor)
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
            JsonObject obj = parseJsonObject(body);
            if (pathPriority != null && !pathPriority.isBlank()) {
                priority = parseIntOrThrow(pathPriority, "invalid_priority", "priority must be an integer");
            } else if (obj.has("priority") && !obj.get("priority").isJsonNull()) {
                priority = obj.get("priority").getAsInt();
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

        long revBefore = manager.revision();
        MutationResult res = isUser
                ? manager.removeAffix(subject, isPrefix, priority, value, contexts, tempOnly, actor)
                : manager.removeGroupAffix(subject, isPrefix, priority, value, contexts, tempOnly, actor);
        if (res.revision() == revBefore) {
            throw new ApiException(404,
                    isPrefix ? "prefix_not_found" : "suffix_not_found",
                    (isPrefix ? "prefix" : "suffix") + " priority does not exist");
        }
        return subjectPayload(isUser, res);
    }

    ResponsePayload handleUserTrackAction(HttpExchange exchange, String id, boolean promote, byte[] body)
            throws IOException {
        String actor = parseActorHeader(exchange);
        if (promote) {
            ensureWriteUser(id, actor);
        }
        JsonObject obj = parseJsonObject(body);
        TrackActionResult res = manager.stepUserTrack(id, getString(obj, "track"), promote, actor);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("revision", res.revision());
        payload.put("fromGroup", res.fromGroup());
        payload.put("toGroup", res.toGroup());
        payload.put("user", JsonLocalStorage.toStoredUser(res.user()));
        return jsonPayload(200, res.revision(), payload);
    }

    ResponsePayload handleUserClear(HttpExchange exchange, String id, byte[] body) throws IOException {
        String actor = parseActorHeader(exchange);
        ensureWriteUser(id, actor);
        String scope = "all";
        if (hasBody(body)) {
            JsonObject obj = parseJsonObject(body);
            String s = getString(obj, "scope").trim().toLowerCase(Locale.ROOT);
            if (!s.isEmpty()) {
                scope = s;
            }
        }
        MutationResult res = manager.clearUser(id, scope, actor);
        return jsonPayload(200, res.revision(), userRecordMap(res.revision(), res.user()));
    }

    ResponsePayload handleUserBatch(HttpExchange exchange, String id, byte[] body) throws IOException {
        String actor = parseActorHeader(exchange);
        ensureWriteUser(id, actor);
        JsonObject obj = parseJsonObject(body);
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
            String op = getString(o, "op");
            String group = o.has("group") && !o.get("group").isJsonNull() ? o.get("group").getAsString() : null;
            String key = o.has("key") && !o.get("key").isJsonNull() ? o.get("key").getAsString() : null;
            Object val = null;
            if (o.has("value") && !o.get("value").isJsonNull()) {
                JsonElement ve = o.get("value");
                if (ve.isJsonPrimitive()) {
                    var prim = ve.getAsJsonPrimitive();
                    if (prim.isBoolean()) val = prim.getAsBoolean();
                    else if (prim.isString()) val = prim.getAsString();
                    else if (prim.isNumber()) val = prim.getAsNumber();
                }
            }
            Integer priority = o.has("priority") && !o.get("priority").isJsonNull() ? o.get("priority").getAsInt() : null;
            Long duration = o.has("durationSeconds") && !o.get("durationSeconds").isJsonNull()
                    ? o.get("durationSeconds").getAsLong() : null;
            Long expiry = o.has("expiry") && !o.get("expiry").isJsonNull() ? o.get("expiry").getAsLong() : null;
            Map<String, String> contexts = parseContextsObject(o.get("contexts"));
            Boolean setPrimary = o.has("setPrimary") && !o.get("setPrimary").isJsonNull()
                    ? o.get("setPrimary").getAsBoolean() : null;
            ops.add(new BatchOp(op, group, key, val, priority, duration, expiry, contexts, setPrimary));
        }
        MutationResult res = manager.batchUser(id, ops, actor);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("revision", res.revision());
        payload.put("applied", ops.size());
        payload.put("user", JsonLocalStorage.toStoredUser(res.user()));
        return jsonPayload(200, res.revision(), payload);
    }

    ResponsePayload handleUserTrackSet(HttpExchange exchange, String id, String track, byte[] body) throws IOException {
        String actor = parseActorHeader(exchange);
        ensureWriteUser(id, actor);
        JsonObject obj = parseJsonObject(body);
        MutationResult res = manager.setUserTrack(
                id, track, getString(obj, "group"), parseContextsObject(obj.get("contexts")), actor);
        return jsonPayload(200, res.revision(), userRecordMap(res.revision(), res.user()));
    }

    ResponsePayload handleUserTrackClear(HttpExchange exchange, String id, String track) throws IOException {
        String actor = parseActorHeader(exchange);
        Map<String, String> contexts = parseContextsFromQuery(parseQueryParams(exchange));
        long revBefore = manager.revision();
        MutationResult res = manager.clearUserTrack(id, track, contexts, actor);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("revision", res.revision());
        payload.put("removed", res.revision() != revBefore);
        payload.put("user", JsonLocalStorage.toStoredUser(res.user()));
        return jsonPayload(200, res.revision(), payload);
    }

    // -------------------------------------------------------------------------
    // Group, Track, Admin & Session Mutations
    // -------------------------------------------------------------------------

    ResponsePayload handleCreateGroup(HttpExchange exchange, byte[] body) throws IOException {
        String actor = parseActorHeader(exchange);
        JsonObject obj = parseJsonObject(body);
        MutationResult res = manager.createGroup(
                getString(obj, "name"), getInt(obj, "weight", 0), getString(obj, "displayName"), actor);
        return jsonPayload(201, res.revision(), groupRecordMap(res.revision(), res.group()));
    }

    ResponsePayload handlePatchGroup(HttpExchange exchange, String name, byte[] body) throws IOException {
        String actor = parseActorHeader(exchange);
        JsonObject obj = parseJsonObject(body);
        Integer weight = obj.has("weight") && !obj.get("weight").isJsonNull() ? obj.get("weight").getAsInt() : null;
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
        JsonObject obj = parseJsonObject(body);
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
            JsonObject obj = parseJsonObject(body);
            parent = getString(obj, "group");
            tempOnly = getBoolean(obj, "tempOnly", false);
            contexts = parseContextsObject(obj.get("contexts"));
        } else {
            Map<String, String> q = parseQueryParams(exchange);
            parent = q.remove("group");
            tempOnly = "true".equalsIgnoreCase(q.remove("tempOnly"));
            contexts = parseContextsFromQuery(q);
        }
        long revBefore = manager.revision();
        MutationResult res = manager.removeGroupParent(name, parent, contexts, tempOnly, actor);
        if (res.revision() == revBefore) {
            throw new ApiException(404, "parent_not_found", "parent group link does not exist");
        }
        return jsonPayload(200, res.revision(), groupRecordMap(res.revision(), res.group()));
    }

    ResponsePayload handleGroupTrackSet(HttpExchange exchange, String name, String track, byte[] body)
            throws IOException {
        String actor = parseActorHeader(exchange);
        JsonObject obj = parseJsonObject(body);
        MutationResult res = manager.setGroupTrack(
                name, track, getString(obj, "group"), parseContextsObject(obj.get("contexts")), actor);
        return jsonPayload(200, res.revision(), groupRecordMap(res.revision(), res.group()));
    }

    ResponsePayload handleGroupTrackClear(HttpExchange exchange, String name, String track) throws IOException {
        String actor = parseActorHeader(exchange);
        Map<String, String> contexts = parseContextsFromQuery(parseQueryParams(exchange));
        long revBefore = manager.revision();
        MutationResult res = manager.clearGroupTrack(name, track, contexts, actor);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("revision", res.revision());
        payload.put("removed", res.revision() != revBefore);
        payload.put("group", JsonLocalStorage.toStoredGroup(res.group()));
        return jsonPayload(200, res.revision(), payload);
    }

    ResponsePayload handleCreateTrack(HttpExchange exchange, byte[] body) throws IOException {
        String actor = parseActorHeader(exchange);
        JsonObject obj = parseJsonObject(body);
        MutationResult res = manager.createTrack(getString(obj, "name"), getStringList(obj, "groups"), actor);
        return jsonPayload(201, res.revision(), trackRecordMap(res.revision(), res.track()));
    }

    ResponsePayload handlePutTrack(HttpExchange exchange, String name, byte[] body) throws IOException {
        String actor = parseActorHeader(exchange);
        JsonObject obj = parseJsonObject(body);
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
        JsonObject obj = parseJsonObject(body);
        List<BulkConstraintRecord> constraints = new ArrayList<>();
        if (obj.has("constraints") && obj.get("constraints").isJsonArray()) {
            for (JsonElement el : obj.getAsJsonArray("constraints")) {
                if (el.isJsonObject()) {
                    JsonObject co = el.getAsJsonObject();
                    constraints.add(new BulkConstraintRecord(
                            getString(co, "field"), getString(co, "operator"), getString(co, "pattern")));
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
        JsonObject obj = hasBody(body) ? parseJsonObject(body) : new JsonObject();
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
        JsonObject obj = parseJsonObject(body);
        String code = getString(obj, "code").trim();
        if (code.isEmpty()) {
            throw new ApiException(400, "invalid_code", "code is required");
        }
        EditorApplyResult summary = manager.applyEditorCode(code, getString(obj, "actor"));
        return jsonPayload(200, summary.revision(), editorApplyMap(summary));
    }

    ResponsePayload handleCreateVerboseSession(HttpExchange exchange, byte[] body) throws IOException {
        JsonObject obj = hasBody(body) ? parseJsonObject(body) : new JsonObject();
        VerboseSessionResult created = manager.createVerboseSessionStoppingRecording(
                getString(obj, "actor"),
                getString(obj, "commandAlias"));
        return jsonPayload(201, -1L, created);
    }

    ResponsePayload handleCreateTreeSession(HttpExchange exchange, byte[] body) throws IOException {
        JsonObject obj = hasBody(body) ? parseJsonObject(body) : new JsonObject();
        TreeSessionResult created = manager.createTreeSession(
                getString(obj, "root"),
                getString(obj, "actor"),
                getString(obj, "commandAlias"),
                getStringList(obj, "extraPermissions"),
                getString(obj, "player"),
                parseContextsObject(obj.get("contexts")));
        return jsonPayload(201, -1L, created);
    }

    private void ensureWriteUser(String idOrName, String actor) throws IOException {
        String clean = idOrName == null ? "" : idOrName.trim();
        if (clean.isEmpty()) {
            throw new ApiException(400, "invalid_user", "user identifier cannot be empty");
        }
        try {
            UUID parsed = UUID.fromString(clean);
            if (NIL_UUID.equals(parsed)) {
                throw new ApiException(400, "invalid_uuid", "uuid cannot be nil");
            }
            manager.ensureUserIfUuidMissing(parsed, actor);
        } catch (IllegalArgumentException ignored) {
            // Username path: let LocalPermissionManager resolve or throw 404.
        }
    }

    private static ResponsePayload subjectPayload(boolean isUser, MutationResult res) {
        return isUser
                ? jsonPayload(200, res.revision(), userRecordMap(res.revision(), res.user()))
                : jsonPayload(200, res.revision(), groupRecordMap(res.revision(), res.group()));
    }
}
