package dev.stonyperms.api;

import dev.stonyperms.core.BatchOp;
import dev.stonyperms.core.BulkConstraintRecord;
import dev.stonyperms.core.BulkUpdateSummaryRecord;
import dev.stonyperms.core.SearchResultRecord;
import dev.stonyperms.core.ChangeEvent;
import dev.stonyperms.core.CheckResult;
import dev.stonyperms.core.Decision;
import dev.stonyperms.core.EditorApplyResult;
import dev.stonyperms.core.EditorSessionResult;
import dev.stonyperms.core.ExportResult;
import dev.stonyperms.core.ImportResult;
import dev.stonyperms.core.TreeSessionResult;
import dev.stonyperms.core.VerboseSessionResult;
import dev.stonyperms.core.GroupMember;
import dev.stonyperms.core.GroupRecord;
import dev.stonyperms.core.GroupRef;
import dev.stonyperms.core.HealthInfo;
import dev.stonyperms.core.LogEntry;
import dev.stonyperms.core.MutationResult;
import dev.stonyperms.core.ParentMode;
import dev.stonyperms.core.Snapshot;
import dev.stonyperms.core.TrackActionResult;
import dev.stonyperms.core.TrackRecord;
import dev.stonyperms.core.UserRecord;
import dev.stonyperms.core.UsersPage;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Public developer API exposed by StonyPerms on Paper (via Bukkit ServicesManager)
 * and Fabric (via StonyPermsFabricMod.api()).
 *
 * <p>All cached read methods are non-blocking and safe to call on the server thread.
 * Authoritative reads and cross-server mutations return {@link CompletableFuture}s
 * executed on the plugin I/O pool.
 */
public interface StonyPermsAPI {

    private static <T> CompletableFuture<T> unsupported(String operation) {
        return CompletableFuture.failedFuture(
                new UnsupportedOperationException(operation + " not implemented by this StonyPermsAPI"));
    }

    private static boolean hasEntries(Map<String, String> contexts) {
        return contexts != null && !contexts.isEmpty();
    }

    private static boolean isDefaultModifier(String modifier) {
        return modifier == null || modifier.isBlank() || "replace".equalsIgnoreCase(modifier.trim());
    }

    private static boolean isDefaultAffixMode(String mode) {
        return mode == null || mode.isBlank() || "add".equalsIgnoreCase(mode.trim());
    }

    // -------------------------------------------------------------------------
    // Cached synchronous reads (non-blocking)
    // -------------------------------------------------------------------------

    Optional<Snapshot> getCachedSnapshot(UUID uuid, Map<String, String> contexts);

    Decision checkCached(UUID uuid, String permission, Map<String, String> contexts);

    String getPrimaryGroup(UUID uuid, Map<String, String> contexts);

    List<GroupRef> getGroups(UUID uuid, Map<String, String> contexts);

    boolean inGroup(UUID uuid, String group, Map<String, String> contexts);

    Optional<String> getPrefix(UUID uuid, Map<String, String> contexts);

    Optional<String> getSuffix(UUID uuid, Map<String, String> contexts);

    Optional<String> getMeta(UUID uuid, String key, Map<String, String> contexts);

    Map<String, String> getAllMeta(UUID uuid, Map<String, String> contexts);

    // -------------------------------------------------------------------------
    // Authoritative asynchronous reads
    // -------------------------------------------------------------------------

    CompletableFuture<Snapshot> fetchSnapshot(UUID uuid, Map<String, String> contexts);

    CompletableFuture<Map<UUID, Snapshot>> fetchSnapshotsBatch(List<UUID> uuids, Map<String, String> contexts);

    CompletableFuture<UsersPage> listUsers(String groupFilter, int offset, int limit);

    CompletableFuture<Optional<UserRecord>> resolveUser(String username);

    CompletableFuture<UserRecord> fetchUserRecord(String idOrName);

    CompletableFuture<List<GroupRecord>> fetchAllGroups();

    CompletableFuture<GroupRecord> fetchGroup(String name);

    CompletableFuture<List<GroupMember>> fetchGroupMembers(String name);

    CompletableFuture<List<TrackRecord>> fetchTracks();

    CompletableFuture<TrackRecord> fetchTrack(String name);

    CompletableFuture<CheckResult> checkAuthoritative(UUID uuid, String permission, Map<String, String> contexts);

    CompletableFuture<HealthInfo> fetchHealth();

    default CompletableFuture<SearchResultRecord> search(String query) {
        return CompletableFuture.failedFuture(new UnsupportedOperationException("search not implemented"));
    }

    // -------------------------------------------------------------------------
    // Cross-server writes & admin (fail closed unless isWriteEnabled() is true)
    // -------------------------------------------------------------------------

    default boolean isStandalone() {
        return false;
    }

    boolean isWriteEnabled();

    String defaultActor();

    default CompletableFuture<MutationResult> renameGroup(
            String oldName, String newName, String actor, String idempotencyKey) {
        return CompletableFuture.failedFuture(new UnsupportedOperationException("renameGroup not implemented"));
    }

    default CompletableFuture<MutationResult> renameTrack(
            String oldName, String newName, String actor, String idempotencyKey) {
        return CompletableFuture.failedFuture(new UnsupportedOperationException("renameTrack not implemented"));
    }

    default CompletableFuture<Void> startVerboseRecording(String actor, String targetFilter, String queryFilter) {
        return CompletableFuture.failedFuture(new UnsupportedOperationException("startVerboseRecording not implemented"));
    }

    default CompletableFuture<Integer> stopVerboseRecording() {
        return CompletableFuture.failedFuture(new UnsupportedOperationException("stopVerboseRecording not implemented"));
    }

    default boolean isVerboseRecording() {
        return false;
    }

    CompletableFuture<MutationResult> ensureUser(
            UUID uuid, String username, String primaryGroup, boolean createOffline, String actor, String idempotencyKey);

    default CompletableFuture<MutationResult> ensureUser(
            UUID uuid, String username, String primaryGroup, boolean createOffline) {
        return ensureUser(uuid, username, primaryGroup, createOffline, defaultActor(), null);
    }

    CompletableFuture<MutationResult> deleteUser(String idOrName, String actor, String idempotencyKey);

    default CompletableFuture<MutationResult> deleteUser(String idOrName) {
        return deleteUser(idOrName, defaultActor(), null);
    }

    CompletableFuture<MutationResult> addParent(
            String idOrName,
            String group,
            ParentMode mode,
            long durationSeconds,
            long expiry,
            Map<String, String> contexts,
            boolean setPrimary,
            String actor,
            String idempotencyKey);

    default CompletableFuture<MutationResult> addParent(
            String idOrName, String group, ParentMode mode, long durationSeconds, Map<String, String> contexts, boolean setPrimary) {
        return addParent(idOrName, group, mode, durationSeconds, 0L, contexts, setPrimary, defaultActor(), null);
    }

    CompletableFuture<MutationResult> removeParent(
            String idOrName, String group, Map<String, String> contexts, String actor, String idempotencyKey);

    default CompletableFuture<MutationResult> removeParent(
            String idOrName, String group, Map<String, String> contexts, boolean tempOnly, String actor, String idempotencyKey) {
        return tempOnly
                ? unsupported("tempOnly removeParent")
                : removeParent(idOrName, group, contexts, actor, idempotencyKey);
    }

    default CompletableFuture<MutationResult> removeParent(String idOrName, String group, Map<String, String> contexts) {
        return removeParent(idOrName, group, contexts, defaultActor(), null);
    }

    CompletableFuture<MutationResult> setPrimaryGroup(
            String idOrName, String group, String actor, String idempotencyKey);

    default CompletableFuture<MutationResult> setPrimaryGroup(String idOrName, String group) {
        return setPrimaryGroup(idOrName, group, defaultActor(), null);
    }

    CompletableFuture<MutationResult> setPermission(
            String idOrName,
            String key,
            boolean value,
            long durationSeconds,
            long expiry,
            Map<String, String> contexts,
            String actor,
            String idempotencyKey);

    default CompletableFuture<MutationResult> setPermission(
            String idOrName,
            String key,
            boolean value,
            long durationSeconds,
            long expiry,
            Map<String, String> contexts,
            String modifier,
            String actor,
            String idempotencyKey) {
        if (!isDefaultModifier(modifier)) {
            return unsupported("setPermission with modifier");
        }
        return setPermission(idOrName, key, value, durationSeconds, expiry, contexts, actor, idempotencyKey);
    }

    default CompletableFuture<MutationResult> unsetPermission(
            String idOrName, String key, Map<String, String> contexts, boolean tempOnly, String actor, String idempotencyKey) {
        return tempOnly
                ? unsupported("tempOnly unsetPermission")
                : unsetPermission(idOrName, key, contexts, actor, idempotencyKey);
    }

    default CompletableFuture<MutationResult> setPermission(
            String idOrName, String key, boolean value, long durationSeconds, Map<String, String> contexts) {
        return setPermission(idOrName, key, value, durationSeconds, 0L, contexts, defaultActor(), null);
    }

    CompletableFuture<MutationResult> unsetPermission(
            String idOrName, String key, Map<String, String> contexts, String actor, String idempotencyKey);

    default CompletableFuture<MutationResult> unsetPermission(String idOrName, String key, Map<String, String> contexts) {
        return unsetPermission(idOrName, key, contexts, defaultActor(), null);
    }

    CompletableFuture<MutationResult> setMeta(
            String idOrName, String key, String value, String actor, String idempotencyKey);

    default CompletableFuture<MutationResult> setMeta(
            String idOrName,
            String key,
            String value,
            long durationSeconds,
            long expiry,
            Map<String, String> contexts,
            String modifier,
            String actor,
            String idempotencyKey) {
        if (durationSeconds != 0L || expiry != 0L || hasEntries(contexts) || !isDefaultModifier(modifier)) {
            return unsupported("setMeta with expiry, contexts, or modifier");
        }
        return setMeta(idOrName, key, value, actor, idempotencyKey);
    }

    default CompletableFuture<MutationResult> unsetMeta(
            String idOrName, String key, Map<String, String> contexts, boolean tempOnly, String actor, String idempotencyKey) {
        if (tempOnly || hasEntries(contexts)) {
            return unsupported("unsetMeta with contexts or tempOnly");
        }
        return unsetMeta(idOrName, key, actor, idempotencyKey);
    }

    default CompletableFuture<MutationResult> setMeta(String idOrName, String key, String value) {
        return setMeta(idOrName, key, value, defaultActor(), null);
    }

    CompletableFuture<MutationResult> unsetMeta(
            String idOrName, String key, String actor, String idempotencyKey);

    default CompletableFuture<MutationResult> unsetMeta(String idOrName, String key) {
        return unsetMeta(idOrName, key, defaultActor(), null);
    }

    CompletableFuture<MutationResult> setPrefix(
            String idOrName,
            int priority,
            String value,
            long durationSeconds,
            long expiry,
            Map<String, String> contexts,
            String actor,
            String idempotencyKey);

    default CompletableFuture<MutationResult> setPrefix(
            String idOrName, int priority, String value, long durationSeconds, Map<String, String> contexts) {
        return setPrefix(idOrName, priority, value, durationSeconds, 0L, contexts, defaultActor(), null);
    }

    CompletableFuture<MutationResult> removePrefix(
            String idOrName, int priority, String actor, String idempotencyKey);

    default CompletableFuture<MutationResult> removePrefix(String idOrName, int priority) {
        return removePrefix(idOrName, priority, defaultActor(), null);
    }

    CompletableFuture<MutationResult> setSuffix(
            String idOrName,
            int priority,
            String value,
            long durationSeconds,
            long expiry,
            Map<String, String> contexts,
            String actor,
            String idempotencyKey);

    default CompletableFuture<MutationResult> setSuffix(
            String idOrName, int priority, String value, long durationSeconds, Map<String, String> contexts) {
        return setSuffix(idOrName, priority, value, durationSeconds, 0L, contexts, defaultActor(), null);
    }

    default CompletableFuture<MutationResult> setPrefix(
            String idOrName,
            int priority,
            String value,
            long durationSeconds,
            long expiry,
            Map<String, String> contexts,
            String mode,
            String modifier,
            String actor,
            String idempotencyKey) {
        if (!isDefaultAffixMode(mode) || !isDefaultModifier(modifier)) {
            return unsupported("setPrefix with mode or modifier");
        }
        return setPrefix(idOrName, priority, value, durationSeconds, expiry, contexts, actor, idempotencyKey);
    }

    default CompletableFuture<MutationResult> removePrefix(
            String idOrName, int priority, String value, Map<String, String> contexts, boolean tempOnly, String actor, String idempotencyKey) {
        if (tempOnly || hasEntries(contexts) || (value != null && !value.isEmpty())) {
            return unsupported("removePrefix with value, contexts, or tempOnly");
        }
        return removePrefix(idOrName, priority, actor, idempotencyKey);
    }

    default CompletableFuture<MutationResult> setSuffix(
            String idOrName,
            int priority,
            String value,
            long durationSeconds,
            long expiry,
            Map<String, String> contexts,
            String mode,
            String modifier,
            String actor,
            String idempotencyKey) {
        if (!isDefaultAffixMode(mode) || !isDefaultModifier(modifier)) {
            return unsupported("setSuffix with mode or modifier");
        }
        return setSuffix(idOrName, priority, value, durationSeconds, expiry, contexts, actor, idempotencyKey);
    }

    CompletableFuture<MutationResult> removeSuffix(
            String idOrName, int priority, String actor, String idempotencyKey);

    default CompletableFuture<MutationResult> removeSuffix(
            String idOrName, int priority, String value, Map<String, String> contexts, boolean tempOnly, String actor, String idempotencyKey) {
        if (tempOnly || hasEntries(contexts) || (value != null && !value.isEmpty())) {
            return unsupported("removeSuffix with value, contexts, or tempOnly");
        }
        return removeSuffix(idOrName, priority, actor, idempotencyKey);
    }

    default CompletableFuture<MutationResult> removeSuffix(String idOrName, int priority) {
        return removeSuffix(idOrName, priority, defaultActor(), null);
    }

    CompletableFuture<TrackActionResult> promote(
            String idOrName, String track, String actor, String idempotencyKey);

    default CompletableFuture<TrackActionResult> promote(String idOrName, String track) {
        return promote(idOrName, track, defaultActor(), null);
    }

    CompletableFuture<TrackActionResult> demote(
            String idOrName, String track, String actor, String idempotencyKey);

    default CompletableFuture<TrackActionResult> demote(String idOrName, String track) {
        return demote(idOrName, track, defaultActor(), null);
    }

    CompletableFuture<MutationResult> clearUser(
            String idOrName, String scope, String actor, String idempotencyKey);

    default CompletableFuture<MutationResult> clearUser(String idOrName, String scope) {
        return clearUser(idOrName, scope, defaultActor(), null);
    }

    CompletableFuture<MutationResult> executeBatch(
            String idOrName, List<BatchOp> operations, String actor, String idempotencyKey);

    default CompletableFuture<MutationResult> executeBatch(String idOrName, List<BatchOp> operations) {
        return executeBatch(idOrName, operations, defaultActor(), null);
    }

    // Group CRUD

    CompletableFuture<MutationResult> createGroup(
            String name, int weight, String displayName, String actor, String idempotencyKey);

    CompletableFuture<MutationResult> patchGroup(
            String name, Integer weight, String displayName, String actor, String idempotencyKey);

    CompletableFuture<MutationResult> deleteGroup(String name, String actor, String idempotencyKey);

    CompletableFuture<MutationResult> setGroupPermission(
            String name,
            String key,
            boolean value,
            long durationSeconds,
            long expiry,
            Map<String, String> contexts,
            String actor,
            String idempotencyKey);

    CompletableFuture<MutationResult> unsetGroupPermission(
            String name, String key, Map<String, String> contexts, String actor, String idempotencyKey);

    CompletableFuture<MutationResult> addGroupParent(
            String name,
            String parentGroup,
            ParentMode mode,
            long durationSeconds,
            long expiry,
            Map<String, String> contexts,
            String actor,
            String idempotencyKey);

    CompletableFuture<MutationResult> removeGroupParent(
            String name, String parentGroup, Map<String, String> contexts, String actor, String idempotencyKey);

    CompletableFuture<MutationResult> setGroupMeta(
            String name, String key, String value, String actor, String idempotencyKey);

    CompletableFuture<MutationResult> unsetGroupMeta(
            String name, String key, String actor, String idempotencyKey);

    CompletableFuture<MutationResult> setGroupPrefix(
            String name,
            int priority,
            String value,
            long durationSeconds,
            long expiry,
            Map<String, String> contexts,
            String actor,
            String idempotencyKey);

    CompletableFuture<MutationResult> removeGroupPrefix(
            String name, int priority, String actor, String idempotencyKey);

    CompletableFuture<MutationResult> setGroupSuffix(
            String name,
            int priority,
            String value,
            long durationSeconds,
            long expiry,
            Map<String, String> contexts,
            String actor,
            String idempotencyKey);

    default CompletableFuture<MutationResult> setGroupPermission(
            String name,
            String key,
            boolean value,
            long durationSeconds,
            long expiry,
            Map<String, String> contexts,
            String modifier,
            String actor,
            String idempotencyKey) {
        if (!isDefaultModifier(modifier)) {
            return unsupported("setGroupPermission with modifier");
        }
        return setGroupPermission(name, key, value, durationSeconds, expiry, contexts, actor, idempotencyKey);
    }

    default CompletableFuture<MutationResult> unsetGroupPermission(
            String name, String key, Map<String, String> contexts, boolean tempOnly, String actor, String idempotencyKey) {
        if (tempOnly) {
            return unsupported("tempOnly unsetGroupPermission");
        }
        return unsetGroupPermission(name, key, contexts, actor, idempotencyKey);
    }

    default CompletableFuture<MutationResult> removeGroupParent(
            String name, String parentGroup, Map<String, String> contexts, boolean tempOnly, String actor, String idempotencyKey) {
        if (tempOnly) {
            return unsupported("tempOnly removeGroupParent");
        }
        return removeGroupParent(name, parentGroup, contexts, actor, idempotencyKey);
    }

    default CompletableFuture<MutationResult> setGroupMeta(
            String name,
            String key,
            String value,
            long durationSeconds,
            long expiry,
            Map<String, String> contexts,
            String modifier,
            String actor,
            String idempotencyKey) {
        if (durationSeconds != 0L || expiry != 0L || hasEntries(contexts) || !isDefaultModifier(modifier)) {
            return unsupported("setGroupMeta with expiry, contexts, or modifier");
        }
        return setGroupMeta(name, key, value, actor, idempotencyKey);
    }

    default CompletableFuture<MutationResult> unsetGroupMeta(
            String name, String key, Map<String, String> contexts, boolean tempOnly, String actor, String idempotencyKey) {
        if (tempOnly || hasEntries(contexts)) {
            return unsupported("unsetGroupMeta with contexts or tempOnly");
        }
        return unsetGroupMeta(name, key, actor, idempotencyKey);
    }

    default CompletableFuture<MutationResult> setGroupPrefix(
            String name,
            int priority,
            String value,
            long durationSeconds,
            long expiry,
            Map<String, String> contexts,
            String mode,
            String modifier,
            String actor,
            String idempotencyKey) {
        if (!isDefaultAffixMode(mode) || !isDefaultModifier(modifier)) {
            return unsupported("setGroupPrefix with mode or modifier");
        }
        return setGroupPrefix(name, priority, value, durationSeconds, expiry, contexts, actor, idempotencyKey);
    }

    default CompletableFuture<MutationResult> removeGroupPrefix(
            String name, int priority, String value, Map<String, String> contexts, boolean tempOnly, String actor, String idempotencyKey) {
        if (tempOnly || hasEntries(contexts) || (value != null && !value.isEmpty())) {
            return unsupported("removeGroupPrefix with value, contexts, or tempOnly");
        }
        return removeGroupPrefix(name, priority, actor, idempotencyKey);
    }

    default CompletableFuture<MutationResult> setGroupSuffix(
            String name,
            int priority,
            String value,
            long durationSeconds,
            long expiry,
            Map<String, String> contexts,
            String mode,
            String modifier,
            String actor,
            String idempotencyKey) {
        if (!isDefaultAffixMode(mode) || !isDefaultModifier(modifier)) {
            return unsupported("setGroupSuffix with mode or modifier");
        }
        return setGroupSuffix(name, priority, value, durationSeconds, expiry, contexts, actor, idempotencyKey);
    }

    CompletableFuture<MutationResult> removeGroupSuffix(
            String name, int priority, String actor, String idempotencyKey);

    default CompletableFuture<MutationResult> removeGroupSuffix(
            String name, int priority, String value, Map<String, String> contexts, boolean tempOnly, String actor, String idempotencyKey) {
        if (tempOnly || hasEntries(contexts) || (value != null && !value.isEmpty())) {
            return unsupported("removeGroupSuffix with value, contexts, or tempOnly");
        }
        return removeGroupSuffix(name, priority, actor, idempotencyKey);
    }

    default CompletableFuture<BulkUpdateSummaryRecord> bulkUpdate(
            String scope,
            String action,
            String field,
            String value,
            List<BulkConstraintRecord> constraints,
            boolean dryRun,
            String actor,
            String idempotencyKey) {
        return CompletableFuture.failedFuture(new UnsupportedOperationException("bulkUpdate not implemented"));
    }

    default CompletableFuture<MutationResult> setUserTrack(
            String idOrName, String track, String group, Map<String, String> contexts, String actor, String idempotencyKey) {
        return CompletableFuture.failedFuture(new UnsupportedOperationException("setUserTrack not implemented"));
    }

    default CompletableFuture<MutationResult> clearUserTrack(
            String idOrName, String track, Map<String, String> contexts, String actor, String idempotencyKey) {
        return CompletableFuture.failedFuture(new UnsupportedOperationException("clearUserTrack not implemented"));
    }

    default CompletableFuture<MutationResult> setGroupTrack(
            String name, String track, String group, Map<String, String> contexts, String actor, String idempotencyKey) {
        return CompletableFuture.failedFuture(new UnsupportedOperationException("setGroupTrack not implemented"));
    }

    default CompletableFuture<MutationResult> clearGroupTrack(
            String name, String track, Map<String, String> contexts, String actor, String idempotencyKey) {
        return CompletableFuture.failedFuture(new UnsupportedOperationException("clearGroupTrack not implemented"));
    }

    // Track CRUD

    CompletableFuture<MutationResult> createTrack(
            String name, List<String> groups, String actor, String idempotencyKey);

    CompletableFuture<MutationResult> putTrack(
            String name, List<String> groups, String actor, String idempotencyKey);

    CompletableFuture<MutationResult> deleteTrack(String name, String actor, String idempotencyKey);

    // Admin

    CompletableFuture<List<LogEntry>> fetchLogs(int limit, String targetType, String target, String actor);

    CompletableFuture<MutationResult> triggerRemoteReload(String actor, String idempotencyKey);

    // Web Suite (StonyPermsWeb)

    CompletableFuture<EditorSessionResult> createEditorSession(
            String actor,
            String commandAlias,
            String targetType,
            String target,
            String filter,
            List<String> extraPermissions,
            Map<String, List<String>> extraContexts);

    CompletableFuture<EditorApplyResult> applyEditorEdits(String code, String actor);

    default CompletableFuture<EditorApplyResult> applyEditorEditFile(String filename, String actor) {
        return CompletableFuture.failedFuture(new UnsupportedOperationException("applyedits file requires standalone mode"));
    }

    CompletableFuture<TreeSessionResult> createTreeSession(
            String root, String actor, String commandAlias, List<String> extraPermissions);

    default CompletableFuture<TreeSessionResult> createTreeSession(
            String root,
            String actor,
            String commandAlias,
            List<String> extraPermissions,
            String targetPlayer,
            Map<String, String> contexts) {
        if ((targetPlayer != null && !targetPlayer.isBlank()) || hasEntries(contexts)) {
            return unsupported("createTreeSession with targetPlayer or contexts");
        }
        return createTreeSession(root, actor, commandAlias, extraPermissions);
    }

    CompletableFuture<VerboseSessionResult> createVerboseSession(String actor, String commandAlias);

    default CompletableFuture<ExportResult> exportToFile(String filename, String actor) {
        return CompletableFuture.failedFuture(new UnsupportedOperationException("export requires standalone mode"));
    }

    default CompletableFuture<ImportResult> importFromFile(
            String filename, String forcedFormat, boolean replace, String actor) {
        return CompletableFuture.failedFuture(new UnsupportedOperationException("import requires standalone mode"));
    }

    // -------------------------------------------------------------------------
    // Reactive event subscriptions
    // -------------------------------------------------------------------------

    AutoCloseable onUserUpdated(BiConsumer<UUID, Snapshot> listener);

    AutoCloseable onChangeEvent(Consumer<ChangeEvent> listener);
}
