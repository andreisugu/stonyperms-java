package dev.stonyperms.core.local;

import dev.stonyperms.core.ApiException;
import dev.stonyperms.core.BatchOp;
import dev.stonyperms.core.BulkConstraintRecord;
import dev.stonyperms.core.BulkUpdateSummaryRecord;
import dev.stonyperms.core.ChangeEvent;
import dev.stonyperms.core.CheckResult;
import dev.stonyperms.core.DurationParser;
import dev.stonyperms.core.EditorApplyResult;
import dev.stonyperms.core.EditorSessionResult;
import dev.stonyperms.core.ExportResult;
import dev.stonyperms.core.GroupMember;
import dev.stonyperms.core.GroupRecord;
import dev.stonyperms.core.GroupRef;
import dev.stonyperms.core.HealthInfo;
import dev.stonyperms.core.ImportResult;
import dev.stonyperms.core.LogEntry;
import dev.stonyperms.core.MetaEntry;
import dev.stonyperms.core.MutationResult;
import dev.stonyperms.core.Node;
import dev.stonyperms.core.ParentEntry;
import dev.stonyperms.core.ParentMode;
import dev.stonyperms.core.PriorityMeta;
import dev.stonyperms.core.SearchHitRecord;
import dev.stonyperms.core.SearchResultRecord;
import dev.stonyperms.core.Snapshot;
import dev.stonyperms.core.StonyPermsClient;
import dev.stonyperms.core.TrackActionResult;
import dev.stonyperms.core.TrackRecord;
import dev.stonyperms.core.TreeSessionResult;
import dev.stonyperms.core.UserInfo;
import dev.stonyperms.core.UserRecord;
import dev.stonyperms.core.UserSummary;
import dev.stonyperms.core.UsersPage;
import dev.stonyperms.core.VerboseSessionResult;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Consumer;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/**
 * Thread-safe standalone StonyPerms permission manager coordinating disk persistence,
 * evaluation engine, track progressions, bulk updates, audit logs, expiry cleanup,
 * and portable {@code sp1_} StonyPermsWeb sessions.
 */
public final class LocalPermissionManager implements AutoCloseable {

    public static final int SCHEMA_VERSION = 1;
    public static final int LOCAL_SNAPSHOT_TTL_SECONDS = 3600;
    private static final int MAX_EDITOR_USERS = 500;
    private static final int MAX_KNOWN_PERMISSIONS = 5000;
    private static final int MAX_EDITOR_CONTEXTS = 16;
    private static final long MAX_IMPORT_BYTES = 16L * 1024L * 1024L;
    private static final int MAX_EDITOR_TEXT_LEN = 128;
    private static final int MAX_AFFIX_VALUE_BYTES = 256;
    private static final int MAX_EDITOR_PERM_LEN = 256;
    private static final long WEB_SESSION_TTL_MS = 2L * 3600L * 1000L;
    private static final long APPLY_CODE_TTL_MS = 3600L * 1000L;
    private static final int MAX_WEB_SESSIONS = 128;
    private static final int MAX_APPLY_CODES = 128;
    private static final int MAX_BACKEND_SERVERS = 64;
    private static final int MAX_BACKEND_CONTEXT_KEYS = 64;
    private static final int MAX_BACKEND_PERMISSIONS = 20_000;
    private static final int MAX_BACKEND_CONTEXT_VALUES = 5_000;
    private static final long MAX_BACKEND_CATALOG_AGE_SECONDS = 30L * 60L;
    public static final String SHORT_APPLY_PREFIX = "sp_";

    private static final Pattern ENTITY_NAME_PATTERN = Pattern.compile("^[a-z0-9_+-]{1,64}$");
    private static final Pattern EDITOR_CTX_KEY_PATTERN = Pattern.compile("^[a-z0-9_-]{1,32}$");
    private static final Logger LOG = Logger.getLogger(LocalPermissionManager.class.getName());
    private static final UUID NIL_UUID = new UUID(0L, 0L);
    private static final SecureRandom RANDOM = new SecureRandom();

    private static final List<String> DEFAULT_KNOWN_PERMISSIONS = List.of(
            "*",
            "stonyperms.*",
            "stonyperms.admin",
            "stonyperms.applyedits",
            "stonyperms.bulkupdate",
            "stonyperms.check",
            "stonyperms.creategroup",
            "stonyperms.createtrack",
            "stonyperms.deletegroup",
            "stonyperms.deletetrack",
            "stonyperms.editor",
            "stonyperms.group",
            "stonyperms.info",
            "stonyperms.listgroups",
            "stonyperms.listtracks",
            "stonyperms.log",
            "stonyperms.search",
            "stonyperms.sync",
            "stonyperms.track",
            "stonyperms.tree",
            "stonyperms.use",
            "stonyperms.user",
            "stonyperms.verbose",
            "stonyperms.write");

    private final StandaloneConfig config;
    private final LocalStorage storage;
    private final LocalPermissionEngine engine;
    private final PasteRelayClient pasteRelay = new PasteRelayClient();
    private final CopyOnWriteArrayList<Consumer<ChangeEvent>> eventListeners = new CopyOnWriteArrayList<>();

    private final Object webStateLock = new Object();
    private volatile String webBaseUrlOverride;
    private volatile boolean webLiveSave;
    private volatile String webPluginVersion = "";
    private List<String> webOnlineServers = List.of();
    private List<String> webRuntimePermissions = List.of();
    private final Map<String, SessionEntry<PortableWebCodec.EditorSessionData>> editorSessions = new LinkedHashMap<>();
    private final Map<String, SessionEntry<PortableWebCodec.VerboseSessionData>> verboseSessions = new LinkedHashMap<>();
    private final Map<String, SessionEntry<PortableWebCodec.TreeSessionData>> treeSessions = new LinkedHashMap<>();
    private final Map<String, SessionEntry<PortableWebCodec.EditorSavePayload>> applyCodes = new LinkedHashMap<>();
    private final Map<String, BackendCatalog> backendCatalogs = new LinkedHashMap<>();

    public record BackendCatalog(
            String server, List<String> permissions, Map<String, List<String>> contexts, long updatedAt) {
    }

    public record BackendCatalogSnapshot(List<String> permissions, Map<String, List<String>> contexts) {
    }

    public record EditorSaveResult(EditorApplyResult summary, String applyCode) {
    }

    private record SessionEntry<T>(long createdAtMs, long expiresAtMs, T data) {
    }

    private final ReentrantReadWriteLock rw = new ReentrantReadWriteLock();
    private final Map<UUID, UserRecord> users = new HashMap<>();
    private final Map<String, UUID> nameToUuid = new HashMap<>();
    private final Map<String, GroupRecord> groups = new HashMap<>();
    private final Map<String, TrackRecord> tracks = new HashMap<>();
    private final List<LogEntry> logs = new ArrayList<>();
    private final AtomicLong revision = new AtomicLong(1L);
    private final String generation = randomHex(8);
    private final ScheduledExecutorService cleanupScheduler;

    public LocalPermissionManager(StandaloneConfig config, Consumer<ChangeEvent> eventListener) throws IOException {
        this.config = Objects.requireNonNull(config, "config");
        this.storage = LocalStorageFactory.open(config);
        this.engine = new LocalPermissionEngine();
        this.engine.setPrimaryGroupCalculation(config.primaryGroupCalculation());
        this.engine.setStackConfig(config.stackConfig());
        if (eventListener != null) {
            this.eventListeners.add(eventListener);
        }

        reload("");

        if (config.expiryCleanupSeconds() > 0) {
            this.cleanupScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "stonyperms-local-expiry");
                t.setDaemon(true);
                return t;
            });
            long period = config.expiryCleanupSeconds();
            this.cleanupScheduler.scheduleAtFixedRate(
                    () -> cleanupExpired(Instant.now().getEpochSecond()),
                    period, period, TimeUnit.SECONDS);
        } else {
            this.cleanupScheduler = null;
        }
    }

    public StandaloneConfig config() {
        return config;
    }

    public LocalPermissionEngine engine() {
        return engine;
    }

    public LocalStorage storage() {
        return storage;
    }

    public long revision() {
        return revision.get();
    }

    @FunctionalInterface
    public interface LockedRead<T> {
        T get() throws ApiException, IOException;
    }

    /** Runs a read operation under one consistent read lock (read locks are reentrant). */
    public <T> T underReadLock(LockedRead<T> action) throws ApiException, IOException {
        rw.readLock().lock();
        try {
            return action.get();
        } finally {
            rw.readLock().unlock();
        }
    }

    public String generation() {
        return generation;
    }

    public void addEventListener(Consumer<ChangeEvent> listener) {
        if (listener != null) {
            eventListeners.add(listener);
        }
    }

    public void removeEventListener(Consumer<ChangeEvent> listener) {
        if (listener != null) {
            eventListeners.remove(listener);
        }
    }

    public void setWebRuntimeConfig(String baseUrl, boolean liveSave, String pluginVersion) {
        String cleanBase = baseUrl == null ? "" : baseUrl.trim();
        while (cleanBase.endsWith("/")) {
            cleanBase = cleanBase.substring(0, cleanBase.length() - 1);
        }
        this.webBaseUrlOverride = cleanBase.isEmpty() ? null : cleanBase;
        this.webLiveSave = liveSave;
        this.webPluginVersion = pluginVersion == null ? "" : pluginVersion.trim();
    }

    public String effectiveWebBaseUrl() {
        String override = this.webBaseUrlOverride;
        return (override != null && !override.isBlank()) ? override : config.webBaseUrl();
    }

    public boolean isWebLiveSave() {
        return webLiveSave;
    }

    public void setWebRuntimeHints(List<String> servers, List<String> extraPermissions) {
        synchronized (webStateLock) {
            if (servers != null) {
                this.webOnlineServers = List.copyOf(servers);
            }
            if (extraPermissions != null) {
                this.webRuntimePermissions = List.copyOf(extraPermissions);
            }
        }
    }

    public int[] registerBackendCatalog(String server, List<String> permissions, Map<String, List<String>> contexts) {
        String name = server == null ? "" : server.trim().toLowerCase(Locale.ROOT);
        if (name.isEmpty()) {
            return new int[]{0, 0};
        }
        TreeSet<String> permSet = new TreeSet<>();
        if (permissions != null) {
            for (String raw : permissions) {
                if (raw == null) {
                    continue;
                }
                String perm = raw.trim();
                if (perm.isEmpty() || perm.length() > MAX_EDITOR_PERM_LEN || hasControlChars(perm)) {
                    continue;
                }
                permSet.add(perm);
                if (permSet.size() >= MAX_BACKEND_PERMISSIONS) {
                    break;
                }
            }
        }
        Map<String, List<String>> ctxOut = new LinkedHashMap<>();
        if (contexts != null) {
            for (Map.Entry<String, List<String>> entry : contexts.entrySet()) {
                String key = entry.getKey() == null ? "" : entry.getKey().trim().toLowerCase(Locale.ROOT);
                if (key.isEmpty() || key.length() > 64 || hasControlChars(key)) {
                    continue;
                }
                TreeSet<String> vals = new TreeSet<>();
                if (entry.getValue() != null) {
                    for (String rawVal : entry.getValue()) {
                        if (rawVal == null) {
                            continue;
                        }
                        String v = rawVal.trim();
                        if (v.isEmpty() || v.length() > MAX_EDITOR_TEXT_LEN || hasControlChars(v)) {
                            continue;
                        }
                        vals.add(v);
                        if (vals.size() >= MAX_BACKEND_CONTEXT_VALUES) {
                            break;
                        }
                    }
                }
                if (!vals.isEmpty()) {
                    ctxOut.put(key, List.copyOf(vals));
                    if (ctxOut.size() >= MAX_BACKEND_CONTEXT_KEYS) {
                        break;
                    }
                }
            }
        }
        List<String> sortedPerms = List.copyOf(permSet);
        long now = nowEpoch();
        long cutoff = now - MAX_BACKEND_CATALOG_AGE_SECONDS;
        synchronized (webStateLock) {
            backendCatalogs.entrySet().removeIf(e -> e.getValue().updatedAt() < cutoff);
            if (!backendCatalogs.containsKey(name) && backendCatalogs.size() >= MAX_BACKEND_SERVERS) {
                String oldestKey = null;
                long oldestTs = Long.MAX_VALUE;
                for (Map.Entry<String, BackendCatalog> e : backendCatalogs.entrySet()) {
                    if (e.getValue().updatedAt() < oldestTs) {
                        oldestTs = e.getValue().updatedAt();
                        oldestKey = e.getKey();
                    }
                }
                if (oldestKey != null) {
                    backendCatalogs.remove(oldestKey);
                }
            }
            backendCatalogs.put(name, new BackendCatalog(name, sortedPerms, Map.copyOf(ctxOut), now));
        }
        return new int[]{sortedPerms.size(), ctxOut.size()};
    }

    public BackendCatalogSnapshot backendCatalogSnapshot() {
        long cutoff = nowEpoch() - MAX_BACKEND_CATALOG_AGE_SECONDS;
        TreeSet<String> permSet = new TreeSet<>();
        Map<String, TreeSet<String>> ctxSets = new LinkedHashMap<>();
        synchronized (webStateLock) {
            backendCatalogs.entrySet().removeIf(e -> e.getValue().updatedAt() < cutoff);
            for (BackendCatalog cat : backendCatalogs.values()) {
                permSet.addAll(cat.permissions());
                for (Map.Entry<String, List<String>> entry : cat.contexts().entrySet()) {
                    ctxSets.computeIfAbsent(entry.getKey(), ignored -> new TreeSet<>()).addAll(entry.getValue());
                }
            }
        }
        Map<String, List<String>> contexts = new LinkedHashMap<>(ctxSets.size());
        for (Map.Entry<String, TreeSet<String>> e : ctxSets.entrySet()) {
            contexts.put(e.getKey(), List.copyOf(e.getValue()));
        }
        return new BackendCatalogSnapshot(List.copyOf(permSet), Map.copyOf(contexts));
    }

    /** Returns the count of fresh backend catalogs and unique permission nodes across them. */
    public int[] backendCatalogStats() {
        long cutoff = nowEpoch() - MAX_BACKEND_CATALOG_AGE_SECONDS;
        TreeSet<String> permSet = new TreeSet<>();
        int servers = 0;
        synchronized (webStateLock) {
            backendCatalogs.entrySet().removeIf(e -> e.getValue().updatedAt() < cutoff);
            for (BackendCatalog cat : backendCatalogs.values()) {
                servers++;
                permSet.addAll(cat.permissions());
            }
        }
        return new int[]{servers, permSet.size()};
    }

    /** Returns sorted unique permission node keys stored on groups and users. */
    public List<String> storedPermissionKeys() {
        TreeSet<String> keys = new TreeSet<>();
        rw.readLock().lock();
        try {
            for (GroupRecord g : groups.values()) {
                for (Node n : g.nodes()) {
                    if (!n.key().isEmpty()) {
                        keys.add(n.key());
                    }
                }
            }
            for (UserRecord u : users.values()) {
                for (Node n : u.nodes()) {
                    if (!n.key().isEmpty()) {
                        keys.add(n.key());
                    }
                }
            }
        } finally {
            rw.readLock().unlock();
        }
        return List.copyOf(keys);
    }

    /** Ensures a user exists if the identifier is a valid UUID (matching Gate's write-route semantics). */
    public void ensureUserIfUuidMissing(UUID uuid, String actor) throws IOException {
        if (uuid == null || NIL_UUID.equals(uuid)) {
            return;
        }
        rw.readLock().lock();
        try {
            if (users.containsKey(uuid)) {
                return;
            }
        } finally {
            rw.readLock().unlock();
        }
        resolveOrCreateUser(uuid, "", config.defaultGroup(), false, actor);
    }

    // -------------------------------------------------------------------------
    // Lifecycle & Stats
    // -------------------------------------------------------------------------

    public MutationResult reload(String actor) throws IOException {
        JsonLocalStorage.DataBundle bundle = storage.loadAll();
        long rev;
        rw.writeLock().lock();
        try {
            users.clear();
            nameToUuid.clear();
            groups.clear();
            tracks.clear();
            logs.clear();

            groups.putAll(bundle.groups());
            tracks.putAll(bundle.tracks());
            logs.addAll(bundle.logs());
            users.putAll(bundle.users());
            for (UserRecord u : users.values()) {
                if (!u.username().isEmpty()) {
                    nameToUuid.put(u.username().toLowerCase(Locale.ROOT), u.uuid());
                }
            }
            if (actor != null && !actor.isBlank()) {
                logActionLocked(actor.trim(), "general", "system", "Reloaded permissions from storage");
            }
            rev = revision.incrementAndGet();
        } finally {
            rw.writeLock().unlock();
        }
        notifyEvent(new ChangeEvent(rev, "reload", "", "", "", "", safeActor(actor), nowEpoch()));
        return MutationResult.forReload(rev, false, true);
    }

    public HealthInfo health() {
        rw.readLock().lock();
        try {
            return new HealthInfo("ok", SCHEMA_VERSION, revision.get(), true, false);
        } finally {
            rw.readLock().unlock();
        }
    }

    public int usersCount() {
        rw.readLock().lock();
        try {
            return users.size();
        } finally {
            rw.readLock().unlock();
        }
    }

    public int groupsCount() {
        rw.readLock().lock();
        try {
            return groups.size();
        } finally {
            rw.readLock().unlock();
        }
    }

    public int tracksCount() {
        rw.readLock().lock();
        try {
            return tracks.size();
        } finally {
            rw.readLock().unlock();
        }
    }

    public void cleanupExpired(long nowEpochSeconds) {
        boolean changed = false;
        long rev = 0L;
        rw.writeLock().lock();
        try {
            for (Map.Entry<UUID, UserRecord> e : List.copyOf(users.entrySet())) {
                UserRecord u = e.getValue();
                CleanResult<UserRecord> res = cleanUserExpired(u, nowEpochSeconds);
                if (res.cleaned > 0) {
                    try {
                        storage.saveUser(res.value);
                        users.put(u.uuid(), res.value);
                        changed = true;
                    } catch (IOException ignored) {
                    }
                }
            }
            for (Map.Entry<String, GroupRecord> e : List.copyOf(groups.entrySet())) {
                GroupRecord g = e.getValue();
                CleanResult<GroupRecord> res = cleanGroupExpired(g, nowEpochSeconds);
                if (res.cleaned > 0) {
                    try {
                        storage.saveGroup(res.value);
                        groups.put(g.name(), res.value);
                        changed = true;
                    } catch (IOException ignored) {
                    }
                }
            }
            if (changed) {
                rev = revision.incrementAndGet();
            }
        } finally {
            rw.writeLock().unlock();
        }
        if (changed) {
            notifyEvent(new ChangeEvent(rev, "expiry_cleanup", "", "", "", "", "", nowEpochSeconds));
        }
    }

    // -------------------------------------------------------------------------
    // Reads & Evaluation
    // -------------------------------------------------------------------------

    public Snapshot effectiveSnapshot(UUID uuid, Map<String, String> contexts) {
        if (uuid == null || NIL_UUID.equals(uuid)) {
            throw new IllegalArgumentException("uuid is required");
        }
        Map<String, String> cleanCtx = MetaEntry.normalizeContexts(contexts);
        long now = nowEpoch();
        rw.readLock().lock();
        try {
            long rev = revision.get();
            UserRecord stored = users.get(uuid);
            boolean found = stored != null;
            UserRecord effUser = found
                    ? stored
                    : new UserRecord(uuid, "", config.defaultGroup(), List.of(), List.of(), Map.of(), List.of(), List.of(), List.of());

            List<GroupRecord> resolved = engine.resolveInheritedGroups(effUser, groups, cleanCtx, now);
            String primary = engine.resolvePrimaryGroupAt(effUser, groups, cleanCtx, config.defaultGroup(), now);
            Map<String, String> allMeta = engine.resolveAllMetaAt(effUser, groups, cleanCtx, now);
            String prefix = engine.getPrefixAt(effUser, groups, cleanCtx, now);
            String suffix = engine.getSuffixAt(effUser, groups, cleanCtx, now);

            List<GroupRef> groupRefs = new ArrayList<>(resolved.size());
            for (GroupRecord g : resolved) {
                groupRefs.add(new GroupRef(g.name(), g.effectiveDisplayName(), g.weight()));
            }

            List<Node> effectiveNodes = new ArrayList<>();
            for (Node n : effUser.nodes()) {
                if (!n.isExpired(now) && n.matchesContext(cleanCtx)) {
                    effectiveNodes.add(new Node(n.key(), n.value(), n.contexts(), n.expiry(), "user", 0, true));
                }
            }
            for (GroupRecord g : resolved) {
                for (Node n : g.nodes()) {
                    if (!n.isExpired(now) && n.matchesContext(cleanCtx)) {
                        effectiveNodes.add(new Node(
                                n.key(), n.value(), n.contexts(), n.expiry(),
                                "group:" + g.name(), g.weight(), false));
                    }
                }
            }

            UserInfo info = new UserInfo(
                    uuid.toString(),
                    effUser.username(),
                    primary,
                    !found,
                    allMeta,
                    prefix,
                    suffix);

            return new Snapshot(
                    SCHEMA_VERSION,
                    rev,
                    Instant.ofEpochSecond(now).toString(),
                    LOCAL_SNAPSHOT_TTL_SECONDS,
                    info,
                    groupRefs,
                    effectiveNodes);
        } finally {
            rw.readLock().unlock();
        }
    }

    public Snapshot fetchSnapshotByName(String username, Map<String, String> contexts) throws IOException {
        UserRecord found = resolveUserByName(username)
                .orElseThrow(() -> new ApiException(404, "user_not_found", "user not found"));
        return effectiveSnapshot(found.uuid(), contexts);
    }

    public CheckResult check(UUID uuid, String permission, Map<String, String> contexts) {
        if (uuid == null) {
            throw new IllegalArgumentException("uuid is required");
        }
        Map<String, String> cleanCtx = MetaEntry.normalizeContexts(contexts);
        long now = nowEpoch();
        rw.readLock().lock();
        try {
            long rev = revision.get();
            UserRecord stored = users.get(uuid);
            UserRecord effUser = stored != null
                    ? stored
                    : new UserRecord(uuid, "", config.defaultGroup(), List.of(), List.of(), Map.of(), List.of(), List.of(), List.of());
            LocalPermissionEngine.EngineCheckResult res = engine.evaluateAt(effUser, groups, permission, cleanCtx, now);
            engine.recordCheck(effUser.username(), permission, res.result(), res.source());
            return new CheckResult(res.result().wireName(), res.source(), rev);
        } finally {
            rw.readLock().unlock();
        }
    }

    public void recordResolvedCheck(UUID uuid, String permission, String result, String source) {
        if (!engine.isVerboseRecording()) {
            return;
        }
        String subject = uuid == null ? "" : uuid.toString();
        if (uuid != null) {
            rw.readLock().lock();
            try {
                UserRecord u = users.get(uuid);
                if (u != null && !u.username().isEmpty()) {
                    subject = u.username();
                }
            } finally {
                rw.readLock().unlock();
            }
        }
        dev.stonyperms.core.Tri tri = switch (result == null ? "" : result.toLowerCase(Locale.ROOT)) {
            case "true" -> dev.stonyperms.core.Tri.TRUE;
            case "false" -> dev.stonyperms.core.Tri.FALSE;
            default -> dev.stonyperms.core.Tri.UNDEFINED;
        };
        engine.recordCheck(subject, permission, tri, source);
    }

    public Optional<UserRecord> resolveUserByName(String username) {
        String clean = username == null ? "" : username.trim();
        if (clean.isEmpty()) {
            return Optional.empty();
        }
        UUID directUuid = tryParseUuid(clean);
        rw.readLock().lock();
        try {
            if (directUuid != null) {
                return Optional.ofNullable(users.get(directUuid));
            }
            UUID mapped = nameToUuid.get(clean.toLowerCase(Locale.ROOT));
            return mapped == null ? Optional.empty() : Optional.ofNullable(users.get(mapped));
        } finally {
            rw.readLock().unlock();
        }
    }

    public UserRecord fetchUser(String idOrName) throws ApiException {
        return resolveUserByName(idOrName)
                .orElseThrow(() -> new ApiException(404, "user_not_found", "user not found"));
    }

    public UsersPage listUsers(String groupFilter, int offset, int limit) {
        String cleanGroup = groupFilter == null ? "" : groupFilter.trim().toLowerCase(Locale.ROOT);
        int safeOffset = Math.max(0, offset);
        int safeLimit = limit <= 0 ? 50 : limit;

        rw.readLock().lock();
        try {
            long rev = revision.get();
            long now = nowEpoch();
            List<UserRecord> matched = new ArrayList<>();
            for (UserRecord u : users.values()) {
                if (!cleanGroup.isEmpty() && !userInGroup(u, cleanGroup, now)) {
                    continue;
                }
                matched.add(u);
            }
            matched.sort(Comparator.<UserRecord, String>comparing(u -> u.username().toLowerCase(Locale.ROOT))
                    .thenComparing(u -> u.uuid().toString()));
            int total = matched.size();
            if (safeOffset >= total) {
                return new UsersPage(rev, total, safeLimit, safeOffset, List.of());
            }
            int end = Math.min(total, safeOffset + safeLimit);
            List<UserSummary> page = new ArrayList<>(end - safeOffset);
            for (int i = safeOffset; i < end; i++) {
                UserRecord u = matched.get(i);
                page.add(new UserSummary(u.uuid(), u.username(), u.primaryGroup(), u.parents(), u.nodes().size()));
            }
            return new UsersPage(rev, total, safeLimit, safeOffset, page);
        } finally {
            rw.readLock().unlock();
        }
    }

    public List<GroupRecord> fetchGroups() {
        rw.readLock().lock();
        try {
            List<GroupRecord> list = new ArrayList<>(groups.values());
            list.sort(Comparator.<GroupRecord>comparingInt(GroupRecord::weight).reversed()
                    .thenComparing(GroupRecord::name));
            return list;
        } finally {
            rw.readLock().unlock();
        }
    }

    public GroupRecord fetchGroup(String name) throws ApiException {
        String key = requireEntityKey(name, "group");
        rw.readLock().lock();
        try {
            GroupRecord g = groups.get(key);
            if (g == null) {
                throw new ApiException(404, "group_not_found", "group not found");
            }
            return g;
        } finally {
            rw.readLock().unlock();
        }
    }

    public List<GroupMember> fetchGroupMembers(String name) throws ApiException {
        String key = requireEntityKey(name, "group");
        rw.readLock().lock();
        try {
            if (!groups.containsKey(key)) {
                throw new ApiException(404, "group_not_found", "group not found");
            }
            long now = nowEpoch();
            List<GroupMember> members = new ArrayList<>();
            for (UserRecord u : users.values()) {
                if (u.primaryGroup().equalsIgnoreCase(key)) {
                    members.add(new GroupMember(u.uuid(), u.username(), u.primaryGroup(), true, 0L, Map.of()));
                    continue;
                }
                ParentEntry best = null;
                for (ParentEntry p : u.parents()) {
                    if (!p.group().equalsIgnoreCase(key) || p.isExpired(now)) {
                        continue;
                    }
                    if (best == null || (p.permanent() && !best.permanent())
                            || (!best.permanent() && p.expiry() > best.expiry())) {
                        best = p;
                    }
                }
                if (best != null) {
                    members.add(new GroupMember(
                            u.uuid(), u.username(), u.primaryGroup(),
                            best.permanent(), best.expiry(), best.contexts()));
                }
            }
            members.sort(Comparator.<GroupMember, String>comparing(m -> m.username().toLowerCase(Locale.ROOT))
                    .thenComparing(m -> m.uuid().toString()));
            return members;
        } finally {
            rw.readLock().unlock();
        }
    }

    public List<TrackRecord> fetchTracks() {
        rw.readLock().lock();
        try {
            List<TrackRecord> out = new ArrayList<>(tracks.values());
            out.sort(Comparator.comparing(TrackRecord::name));
            return out;
        } finally {
            rw.readLock().unlock();
        }
    }

    public TrackRecord fetchTrack(String name) throws ApiException {
        String key = requireEntityKey(name, "track");
        rw.readLock().lock();
        try {
            TrackRecord t = tracks.get(key);
            if (t == null) {
                throw new ApiException(404, "track_not_found", "track not found");
            }
            return t;
        } finally {
            rw.readLock().unlock();
        }
    }

    public List<LogEntry> queryLogs(int limit, String targetType, String target, String actor) {
        String tt = targetType == null ? "" : targetType.trim();
        String tg = target == null ? "" : target.trim();
        String ac = actor == null ? "" : actor.trim();

        rw.readLock().lock();
        try {
            List<LogEntry> out = new ArrayList<>();
            for (int i = logs.size() - 1; i >= 0; i--) {
                LogEntry entry = logs.get(i);
                if (!tt.isEmpty() && !entry.targetType().equalsIgnoreCase(tt)) {
                    continue;
                }
                if (!tg.isEmpty() && !entry.target().equalsIgnoreCase(tg)) {
                    continue;
                }
                if (!ac.isEmpty() && !entry.actor().equalsIgnoreCase(ac)) {
                    continue;
                }
                out.add(entry);
                if (limit > 0 && out.size() >= limit) {
                    break;
                }
            }
            return out;
        } finally {
            rw.readLock().unlock();
        }
    }

    // -------------------------------------------------------------------------
    // User Mutations
    // -------------------------------------------------------------------------

    public MutationResult resolveOrCreateUser(
            UUID uuid, String username, String primaryGroup, boolean createOffline, String actor) throws IOException {
        return resolveOrCreateUser(uuid, username, primaryGroup, createOffline, actor, true);
    }

    public MutationResult resolveOrCreateUser(
            UUID uuid, String username, String primaryGroup, boolean createOffline, String actor, boolean audit)
            throws IOException {
        UUID resolvedId = uuid;
        String cleanName = username == null ? "" : username.trim();
        if (resolvedId == null) {
            if (cleanName.isEmpty()) {
                throw new ApiException(400, "invalid_request", "uuid or username is required");
            }
            Optional<UserRecord> existingByName = resolveUserByName(cleanName);
            if (existingByName.isPresent()) {
                resolvedId = existingByName.get().uuid();
            } else if (createOffline) {
                resolvedId = offlinePlayerUuid(cleanName);
            } else {
                throw new ApiException(404, "user_not_found", "user not found");
            }
        }
        String effPrimary = (primaryGroup == null || primaryGroup.isBlank())
                ? config.defaultGroup() : primaryGroup.trim().toLowerCase(Locale.ROOT);

        final UUID finalUuid = resolvedId;
        boolean created = false;
        UserRecord saved;
        long rev;

        rw.writeLock().lock();
        try {
            if (!groups.containsKey(effPrimary)) {
                throw new ApiException(404, "group_not_found", "group not found: " + effPrimary);
            }
            UserRecord existing = users.get(finalUuid);
            if (existing != null) {
                if (cleanName.isEmpty() || existing.username().equals(cleanName)) {
                    return MutationResult.forEnsureUser(revision.get(), false, false, existing);
                }
                UserRecord updated = new UserRecord(
                        existing.uuid(), cleanName, existing.primaryGroup(),
                        existing.parents(), existing.nodes(), existing.meta(),
                        existing.prefixes(), existing.suffixes(), existing.metaEntries());
                storage.saveUser(updated);
                if (!existing.username().isEmpty() && !existing.username().equalsIgnoreCase(cleanName)) {
                    nameToUuid.remove(existing.username().toLowerCase(Locale.ROOT));
                }
                users.put(finalUuid, updated);
                nameToUuid.put(cleanName.toLowerCase(Locale.ROOT), finalUuid);
                rev = revision.incrementAndGet();
                if (audit) {
                    logActionLocked(actor, "user", userLogTarget(updated), "Updated username to " + cleanName);
                }
                saved = updated;
            } else {
                created = true;
                UserRecord createdRec = new UserRecord(
                        finalUuid, cleanName, effPrimary,
                        List.of(), List.of(), Map.of(), List.of(), List.of(), List.of());
                storage.saveUser(createdRec);
                users.put(finalUuid, createdRec);
                if (!cleanName.isEmpty()) {
                    nameToUuid.put(cleanName.toLowerCase(Locale.ROOT), finalUuid);
                }
                rev = revision.incrementAndGet();
                if (audit) {
                    logActionLocked(actor, "user", userLogTarget(createdRec),
                            "Created user (primaryGroup: " + effPrimary + ")");
                }
                saved = createdRec;
            }
        } finally {
            rw.writeLock().unlock();
        }
        notifyUserUpdated(rev, saved, actor);
        return MutationResult.forEnsureUser(rev, false, created, saved);
    }

    public StonyPermsClient.DeleteUserOutcome deleteUser(String idOrName, String actor) throws IOException {
        rw.writeLock().lock();
        UserRecord existing;
        long rev;
        try {
            existing = resolveUserLocked(idOrName);
            storage.deleteUser(existing.uuid());
            if (!existing.username().isEmpty()) {
                nameToUuid.remove(existing.username().toLowerCase(Locale.ROOT));
            }
            users.remove(existing.uuid());
            rev = revision.incrementAndGet();
            logActionLocked(actor, "user", userLogTarget(existing), "Deleted user");
        } finally {
            rw.writeLock().unlock();
        }
        notifyEvent(new ChangeEvent(
                rev, "user_deleted", existing.uuid().toString(), existing.username(), "", "", safeActor(actor), nowEpoch()));
        return new StonyPermsClient.DeleteUserOutcome(
                MutationResult.forDelete(rev, false, true), existing.uuid());
    }

    public MutationResult setParent(
            String idOrName,
            String groupName,
            ParentMode mode,
            long durationSeconds,
            long expiry,
            Map<String, String> contexts,
            boolean setPrimary,
            String actor) throws IOException {
        return setParent(idOrName, groupName, mode, durationSeconds, expiry, contexts, setPrimary, actor, false);
    }

    public MutationResult setParent(
            String idOrName,
            String groupName,
            ParentMode mode,
            long durationSeconds,
            long expiry,
            Map<String, String> contexts,
            boolean setPrimary,
            String actor,
            boolean createIfMissingUuid) throws IOException {
        String cleanGroup = requireEntityKey(groupName, "group");
        ParentMode effectiveMode = mode == null ? ParentMode.ADD : mode;
        Map<String, String> cleanCtx = MetaEntry.normalizeContexts(contexts);
        long now = nowEpoch();
        long effExpiry = resolveExpiry(durationSeconds, expiry, now);
        String tempMod = modeToModifier(effectiveMode);

        return mutateUser(idOrName, actor, createIfMissingUuid, (u, out) -> {
            if (!groups.containsKey(cleanGroup)) {
                throw new ApiException(404, "group_not_found", "group not found: " + cleanGroup);
            }
            List<ParentEntry> base = baseParentsForMode(u.parents(), effectiveMode, cleanCtx);
            List<ParentEntry> updatedParents = addParentWithModifier(
                    base, new ParentEntry(cleanGroup, effExpiry, cleanCtx), tempMod, now);
            String primary = (setPrimary || (effectiveMode == ParentMode.SET && cleanCtx.isEmpty()))
                    ? cleanGroup
                    : u.primaryGroup();
            out.next = new UserRecord(
                    u.uuid(), u.username(), primary, updatedParents, u.nodes(),
                    u.meta(), u.prefixes(), u.suffixes(), u.metaEntries());
            out.audit = "Added parent '" + cleanGroup + "'";
        });
    }

    public MutationResult removeParent(
            String idOrName, String groupName, Map<String, String> contexts, boolean tempOnly, String actor)
            throws IOException {
        String cleanGroup = requireEntityKey(groupName, "group");
        Map<String, String> cleanCtx = MetaEntry.normalizeContexts(contexts);
        return mutateUser(idOrName, actor, (u, out) -> {
            RemoveListResult<ParentEntry> res = removeParentList(u.parents(), cleanGroup, cleanCtx, tempOnly);
            if (!res.removed) {
                out.changed = false;
                return;
            }
            out.next = new UserRecord(
                    u.uuid(), u.username(), u.primaryGroup(), res.list, u.nodes(),
                    u.meta(), u.prefixes(), u.suffixes(), u.metaEntries());
            out.audit = (tempOnly ? "Removed temporary parent '" : "Removed parent '") + cleanGroup + "'";
        });
    }

    public MutationResult setPrimaryGroup(String idOrName, String groupName, String actor) throws IOException {
        return setPrimaryGroup(idOrName, groupName, actor, false);
    }

    public MutationResult setPrimaryGroup(
            String idOrName, String groupName, String actor, boolean createIfMissingUuid) throws IOException {
        String cleanGroup = requireEntityKey(groupName, "group");
        long now = nowEpoch();
        return mutateUser(idOrName, actor, createIfMissingUuid, (u, out) -> {
            if (!groups.containsKey(cleanGroup)) {
                throw new ApiException(404, "group_not_found", "group not found: " + cleanGroup);
            }
            boolean hasGlobalParent = false;
            for (ParentEntry p : u.parents()) {
                if (p.group().equalsIgnoreCase(cleanGroup) && p.contexts().isEmpty() && !p.isExpired(now)) {
                    hasGlobalParent = true;
                    break;
                }
            }
            List<ParentEntry> parents = u.parents();
            if (!hasGlobalParent) {
                parents = new ArrayList<>(parents);
                parents.add(new ParentEntry(cleanGroup, 0L, Map.of()));
            }
            if (u.primaryGroup().equalsIgnoreCase(cleanGroup) && hasGlobalParent) {
                out.changed = false;
                return;
            }
            out.next = new UserRecord(
                    u.uuid(), u.username(), cleanGroup, parents, u.nodes(),
                    u.meta(), u.prefixes(), u.suffixes(), u.metaEntries());
            out.audit = "Set primary group to '" + cleanGroup + "'";
        });
    }

    public MutationResult setPermission(
            String idOrName,
            String key,
            boolean value,
            long durationSeconds,
            long expiry,
            Map<String, String> contexts,
            String modifier,
            String actor) throws IOException {
        return setPermission(idOrName, key, value, durationSeconds, expiry, contexts, modifier, actor, false);
    }

    public MutationResult setPermission(
            String idOrName,
            String key,
            boolean value,
            long durationSeconds,
            long expiry,
            Map<String, String> contexts,
            String modifier,
            String actor,
            boolean createIfMissingUuid) throws IOException {
        String normKey = normalizePermKey(key);
        Map<String, String> cleanCtx = MetaEntry.normalizeContexts(contexts);
        long now = nowEpoch();
        long effExpiry = resolveExpiry(durationSeconds, expiry, now);
        String cleanMod = normalizeModifier(modifier);

        return mutateUser(idOrName, actor, createIfMissingUuid, (u, out) -> {
            List<Node> nextNodes = addNodeWithModifier(
                    u.nodes(), new Node(normKey, value, cleanCtx, effExpiry, "user", 0, true), cleanMod, now);
            out.next = new UserRecord(
                    u.uuid(), u.username(), u.primaryGroup(), u.parents(), nextNodes,
                    u.meta(), u.prefixes(), u.suffixes(), u.metaEntries());
            out.audit = "Set permission '" + normKey + "' = " + value;
        });
    }

    public MutationResult unsetPermission(
            String idOrName, String key, Map<String, String> contexts, boolean tempOnly, String actor)
            throws IOException {
        String normKey = normalizePermKey(key);
        Map<String, String> cleanCtx = MetaEntry.normalizeContexts(contexts);
        return mutateUser(idOrName, actor, (u, out) -> {
            RemoveListResult<Node> res = removeNodeList(u.nodes(), normKey, cleanCtx, tempOnly);
            if (!res.removed) {
                out.changed = false;
                return;
            }
            out.next = new UserRecord(
                    u.uuid(), u.username(), u.primaryGroup(), u.parents(), res.list,
                    u.meta(), u.prefixes(), u.suffixes(), u.metaEntries());
            out.audit = (tempOnly ? "Unset temporary permission '" : "Unset permission '") + normKey + "'";
        });
    }

    public MutationResult setMeta(
            String idOrName,
            String key,
            String value,
            long durationSeconds,
            long expiry,
            Map<String, String> contexts,
            String modifier,
            String actor) throws IOException {
        return setMeta(idOrName, key, value, 0, durationSeconds, expiry, contexts, modifier, actor, false);
    }

    public MutationResult setMeta(
            String idOrName,
            String key,
            String value,
            int priority,
            long durationSeconds,
            long expiry,
            Map<String, String> contexts,
            String modifier,
            String actor,
            boolean createIfMissingUuid) throws IOException {
        String cleanKey = requireNonBlank(key, "meta key");
        String cleanVal = value == null ? "" : value;
        Map<String, String> cleanCtx = MetaEntry.normalizeContexts(contexts);
        long now = nowEpoch();
        long effExpiry = resolveExpiry(durationSeconds, expiry, now);
        String cleanMod = normalizeModifier(modifier);

        return mutateUser(idOrName, actor, createIfMissingUuid, (u, out) -> {
            MetaMutationResult mm = setMetaEntryList(
                    u.meta(), u.metaEntries(),
                    new MetaEntry(cleanKey, cleanVal, priority, effExpiry, cleanCtx), cleanMod, now);
            out.next = new UserRecord(
                    u.uuid(), u.username(), u.primaryGroup(), u.parents(), u.nodes(),
                    mm.meta, u.prefixes(), u.suffixes(), mm.entries);
            out.audit = "Set meta '" + cleanKey + "'";
        });
    }

    public MutationResult unsetMeta(
            String idOrName, String key, Map<String, String> contexts, boolean tempOnly, String actor)
            throws IOException {
        String cleanKey = requireNonBlank(key, "meta key");
        Map<String, String> cleanCtx = MetaEntry.normalizeContexts(contexts);
        return mutateUser(idOrName, actor, (u, out) -> {
            MetaMutationResult mm = unsetMetaEntryList(u.meta(), u.metaEntries(), cleanKey, cleanCtx, tempOnly);
            if (!mm.changed) {
                out.changed = false;
                return;
            }
            out.next = new UserRecord(
                    u.uuid(), u.username(), u.primaryGroup(), u.parents(), u.nodes(),
                    mm.meta, u.prefixes(), u.suffixes(), mm.entries);
            out.audit = (tempOnly ? "Unset temporary meta '" : "Unset meta '") + cleanKey + "'";
        });
    }

    public MutationResult setAffix(
            String idOrName,
            boolean isPrefix,
            int priority,
            String value,
            long durationSeconds,
            long expiry,
            Map<String, String> contexts,
            String mode,
            String modifier,
            String actor) throws IOException {
        return setAffix(idOrName, isPrefix, priority, value, durationSeconds, expiry, contexts, mode, modifier, actor, false);
    }

    public MutationResult setAffix(
            String idOrName,
            boolean isPrefix,
            int priority,
            String value,
            long durationSeconds,
            long expiry,
            Map<String, String> contexts,
            String mode,
            String modifier,
            String actor,
            boolean createIfMissingUuid) throws IOException {
        String cleanVal = value == null ? "" : value;
        Map<String, String> cleanCtx = MetaEntry.normalizeContexts(contexts);
        long now = nowEpoch();
        long effExpiry = resolveExpiry(durationSeconds, expiry, now);
        String cleanMod = normalizeModifier(modifier);
        boolean replaceInCtx = "set".equalsIgnoreCase(mode);
        PriorityMeta pm = new PriorityMeta(priority, cleanVal, effExpiry, cleanCtx);

        return mutateUser(idOrName, actor, createIfMissingUuid, (u, out) -> {
            List<PriorityMeta> src = isPrefix ? u.prefixes() : u.suffixes();
            List<PriorityMeta> next = replaceInCtx
                    ? setAffixInContextList(src, pm)
                    : addAffixWithModifierList(src, pm, cleanMod, now);
            out.next = new UserRecord(
                    u.uuid(), u.username(), u.primaryGroup(), u.parents(), u.nodes(), u.meta(),
                    isPrefix ? next : u.prefixes(),
                    isPrefix ? u.suffixes() : next,
                    u.metaEntries());
            out.audit = "Set " + (isPrefix ? "prefix" : "suffix") + " (priority " + priority + ")";
        });
    }

    public MutationResult removeAffix(
            String idOrName,
            boolean isPrefix,
            int priority,
            String value,
            Map<String, String> contexts,
            boolean tempOnly,
            String actor) throws IOException {
        Map<String, String> cleanCtx = MetaEntry.normalizeContexts(contexts);
        String valFilter = value == null ? "" : value;
        return mutateUser(idOrName, actor, (u, out) -> {
            List<PriorityMeta> src = isPrefix ? u.prefixes() : u.suffixes();
            RemoveListResult<PriorityMeta> res = removeAffixList(src, priority, valFilter, cleanCtx, tempOnly);
            if (!res.removed) {
                out.changed = false;
                return;
            }
            out.next = new UserRecord(
                    u.uuid(), u.username(), u.primaryGroup(), u.parents(), u.nodes(), u.meta(),
                    isPrefix ? res.list : u.prefixes(),
                    isPrefix ? u.suffixes() : res.list,
                    u.metaEntries());
            out.audit = (tempOnly ? "Removed temporary " : "Removed ") + (isPrefix ? "prefix" : "suffix")
                    + " (priority " + priority + ")";
        });
    }

    public TrackActionResult stepUserTrack(String idOrName, String trackName, boolean promote, String actor)
            throws IOException {
        return stepUserTrack(idOrName, trackName, promote, actor, false);
    }

    public TrackActionResult stepUserTrack(
            String idOrName, String trackName, boolean promote, String actor, boolean createIfMissingUuid)
            throws IOException {
        String trackKey = requireEntityKey(trackName, "track");
        UserRecord saved;
        String fromGroup = "";
        String nextGroup;
        long rev;

        rw.writeLock().lock();
        try {
            TrackRecord track = tracks.get(trackKey);
            if (track == null) {
                throw new ApiException(404, "track_not_found", "track not found: " + trackName);
            }
            if (track.groups().isEmpty()) {
                throw new ApiException(400, "track_empty", "track contains no groups: " + trackName);
            }
            long now = nowEpoch();
            UserRecord u = resolveUserLockedForWrite(idOrName, createIfMissingUuid);
            for (String g : track.groups()) {
                if (u.primaryGroup().equalsIgnoreCase(g)) {
                    fromGroup = g;
                    continue;
                }
                for (ParentEntry p : u.parents()) {
                    // Only unexpired, global/active-context parents count as the current rung.
                    if (p.group().equalsIgnoreCase(g) && !p.isExpired(now) && p.matchesContext(Map.of())) {
                        fromGroup = g;
                        break;
                    }
                }
            }
            if (promote) {
                int idx = trackIndexOf(track.groups(), fromGroup);
                if (idx < 0) {
                    nextGroup = track.groups().getFirst();
                } else if (idx + 1 < track.groups().size()) {
                    nextGroup = track.groups().get(idx + 1);
                } else {
                    throw new ApiException(409, "track_top", "user is already at the highest group on track");
                }
            } else {
                if (fromGroup.isEmpty()) {
                    throw new ApiException(400, "not_on_track", "user is not on track");
                }
                int idx = trackIndexOf(track.groups(), fromGroup);
                if (idx <= 0) {
                    throw new ApiException(409, "track_bottom", "user is already at the lowest group on track");
                }
                nextGroup = track.groups().get(idx - 1);
            }

            List<ParentEntry> parents = u.parents();
            long preservedExpiry = 0L;
            if (!fromGroup.isEmpty()) {
                boolean hasPermanent = false;
                for (ParentEntry p : parents) {
                    if (p.contexts().isEmpty() && !p.isExpired(now) && p.group().equalsIgnoreCase(fromGroup)) {
                        if (p.expiry() <= 0L) {
                            hasPermanent = true;
                            break;
                        }
                        if (p.expiry() > preservedExpiry) {
                            preservedExpiry = p.expiry();
                        }
                    }
                }
                if (hasPermanent) {
                    preservedExpiry = 0L;
                }
                parents = removeParentList(parents, fromGroup, Map.of(), false).list;
            }
            parents = addParentWithModifier(
                    parents, new ParentEntry(nextGroup, preservedExpiry, Map.of()), "replace", now);
            UserRecord updated = new UserRecord(
                    u.uuid(), u.username(), nextGroup, parents, u.nodes(),
                    u.meta(), u.prefixes(), u.suffixes(), u.metaEntries());
            storage.saveUser(updated);
            users.put(updated.uuid(), updated);
            rev = revision.incrementAndGet();
            String verb = promote ? "Promoted" : "Demoted";
            logActionLocked(actor, "user", userLogTarget(updated),
                    verb + " along track '" + trackKey + "' (" + fromGroup + " -> " + nextGroup + ")");
            saved = updated;
        } finally {
            rw.writeLock().unlock();
        }
        notifyUserUpdated(rev, saved, actor);
        return new TrackActionResult(rev, fromGroup, nextGroup, saved);
    }

    public MutationResult clearUser(String idOrName, String scope, String actor) throws IOException {
        return clearUser(idOrName, scope, actor, false);
    }

    public MutationResult clearUser(
            String idOrName, String scope, String actor, boolean createIfMissingUuid) throws IOException {
        String cleanScope = (scope == null || scope.isBlank()) ? "all" : scope.trim().toLowerCase(Locale.ROOT);
        if (!cleanScope.equals("all") && !cleanScope.equals("permissions")
                && !cleanScope.equals("parents") && !cleanScope.equals("meta")) {
            throw new ApiException(400, "invalid_scope", "Invalid clear scope '" + scope + "'");
        }
        return mutateUser(idOrName, actor, createIfMissingUuid, (u, out) -> {
            List<Node> nodes = (cleanScope.equals("all") || cleanScope.equals("permissions")) ? List.of() : u.nodes();
            List<ParentEntry> parents = (cleanScope.equals("all") || cleanScope.equals("parents")) ? List.of() : u.parents();
            String primary = (cleanScope.equals("all") || cleanScope.equals("parents"))
                    ? config.defaultGroup() : u.primaryGroup();
            Map<String, String> meta = (cleanScope.equals("all") || cleanScope.equals("meta")) ? Map.of() : u.meta();
            List<MetaEntry> entries = (cleanScope.equals("all") || cleanScope.equals("meta")) ? List.of() : u.metaEntries();
            List<PriorityMeta> prefixes = (cleanScope.equals("all") || cleanScope.equals("meta")) ? List.of() : u.prefixes();
            List<PriorityMeta> suffixes = (cleanScope.equals("all") || cleanScope.equals("meta")) ? List.of() : u.suffixes();
            out.next = new UserRecord(u.uuid(), u.username(), primary, parents, nodes, meta, prefixes, suffixes, entries);
            out.audit = "Cleared user (" + cleanScope + ")";
        });
    }

    public MutationResult batchUser(String idOrName, List<BatchOp> operations, String actor) throws IOException {
        return batchUser(idOrName, operations, actor, false);
    }

    public MutationResult batchUser(
            String idOrName, List<BatchOp> operations, String actor, boolean createIfMissingUuid) throws IOException {
        if (operations == null || operations.isEmpty()) {
            throw new ApiException(400, "invalid_batch", "operations must contain at least one item");
        }
        long now = nowEpoch();
        return mutateUser(idOrName, actor, createIfMissingUuid, (u, out) -> {
            String primary = u.primaryGroup();
            List<ParentEntry> parents = new ArrayList<>(u.parents());
            List<Node> nodes = new ArrayList<>(u.nodes());
            Map<String, String> meta = new LinkedHashMap<>(u.meta());
            List<MetaEntry> metaEntries = new ArrayList<>(u.metaEntries());
            List<PriorityMeta> prefixes = new ArrayList<>(u.prefixes());
            List<PriorityMeta> suffixes = new ArrayList<>(u.suffixes());

            for (BatchOp op : operations) {
                Map<String, String> ctx = MetaEntry.normalizeContexts(op.contexts());
                long exp = resolveExpiry(op.durationSeconds() == null ? 0L : op.durationSeconds(),
                        op.expiry() == null ? 0L : op.expiry(), now);
                String name = op.op().trim().toLowerCase(Locale.ROOT);
                switch (name) {
                    case "parent_add", "parent_accumulate", "parent_replace", "parent_deny", "parent_set" -> {
                        if (op.value() != null) {
                            throw new ApiException(400, "invalid_batch", name + " does not accept value");
                        }
                        String g = requireEntityKey(op.group(), "group");
                        if (!groups.containsKey(g)) {
                            throw new ApiException(404, "group_not_found", "group not found: " + g);
                        }
                        if ("parent_set".equals(name)) {
                            parents = new ArrayList<>(baseParentsForMode(parents, ParentMode.SET, ctx));
                            parents.add(new ParentEntry(g, exp, ctx));
                            if (ctx.isEmpty()) {
                                primary = g;
                            }
                        } else {
                            String mod = switch (name) {
                                case "parent_accumulate" -> "accumulate";
                                case "parent_deny" -> "deny";
                                default -> "replace";
                            };
                            parents = new ArrayList<>(addParentWithModifier(parents, new ParentEntry(g, exp, ctx), mod, now));
                            if (Boolean.TRUE.equals(op.setPrimary())) {
                                primary = g;
                            }
                        }
                    }
                    case "parent_remove" -> {
                        String g = requireEntityKey(op.group(), "group");
                        RemoveListResult<ParentEntry> removed = removeParentList(parents, g, ctx, false);
                        parents = new ArrayList<>(removed.list);
                        if (removed.removed && primary.equalsIgnoreCase(g)) {
                            primary = config.defaultGroup();
                        }
                    }
                    case "primary_group_set" -> {
                        String g = requireEntityKey(op.group(), "group");
                        if (!groups.containsKey(g)) {
                            throw new ApiException(404, "group_not_found", "group not found: " + g);
                        }
                        boolean hasGlobalParent = false;
                        for (ParentEntry p : parents) {
                            if (p.group().equalsIgnoreCase(g) && p.contexts().isEmpty() && !p.isExpired(now)) {
                                hasGlobalParent = true;
                                break;
                            }
                        }
                        if (!hasGlobalParent) {
                            parents.add(new ParentEntry(g, 0L, Map.of()));
                        }
                        primary = g;
                    }
                    case "permission_set" -> {
                        String permKey = normalizePermKey(op.key());
                        boolean val;
                        if (op.value() == null) {
                            val = true;
                        } else if (op.value() instanceof Boolean b) {
                            val = b;
                        } else {
                            throw new ApiException(400, "invalid_batch", "permission_set value must be a boolean");
                        }
                        nodes = new ArrayList<>(addNodeWithModifier(
                                nodes, new Node(permKey, val, ctx, exp, "user", 0, true), "replace", now));
                    }
                    case "permission_unset" -> {
                        String permKey = normalizePermKey(op.key());
                        nodes = new ArrayList<>(removeNodeList(nodes, permKey, ctx, false).list);
                    }
                    case "meta_set" -> {
                        String mk = requireNonBlank(op.key(), "meta key");
                        if (!(op.value() instanceof String mv)) {
                            throw new ApiException(400, "invalid_meta_value", "meta_set requires a string value");
                        }
                        MetaMutationResult mm = setMetaEntryList(meta, metaEntries, new MetaEntry(mk, mv, 0, exp, ctx), "replace", now);
                        meta = new LinkedHashMap<>(mm.meta);
                        metaEntries = new ArrayList<>(mm.entries);
                    }
                    case "meta_unset" -> {
                        String mk = requireNonBlank(op.key(), "meta key");
                        MetaMutationResult mm = unsetMetaEntryList(meta, metaEntries, mk, ctx, false);
                        meta = new LinkedHashMap<>(mm.meta);
                        metaEntries = new ArrayList<>(mm.entries);
                    }
                    case "prefix_set" -> {
                        if (op.priority() == null) {
                            throw new ApiException(400, "invalid_priority", "prefix_set requires priority");
                        }
                        if (!(op.value() instanceof String pv)) {
                            throw new ApiException(400, "invalid_affix", "prefix_set requires a string value");
                        }
                        prefixes = new ArrayList<>(addAffixWithModifierList(
                                prefixes, new PriorityMeta(op.priority(), pv, exp, ctx), "replace", now));
                    }
                    case "prefix_remove" -> {
                        if (op.priority() == null) {
                            throw new ApiException(400, "invalid_priority", "prefix_remove requires priority");
                        }
                        prefixes = new ArrayList<>(removeAffixList(prefixes, op.priority(), "", ctx, false).list);
                    }
                    case "suffix_set" -> {
                        if (op.priority() == null) {
                            throw new ApiException(400, "invalid_priority", "suffix_set requires priority");
                        }
                        if (!(op.value() instanceof String sv)) {
                            throw new ApiException(400, "invalid_affix", "suffix_set requires a string value");
                        }
                        suffixes = new ArrayList<>(addAffixWithModifierList(
                                suffixes, new PriorityMeta(op.priority(), sv, exp, ctx), "replace", now));
                    }
                    case "suffix_remove" -> {
                        if (op.priority() == null) {
                            throw new ApiException(400, "invalid_priority", "suffix_remove requires priority");
                        }
                        suffixes = new ArrayList<>(removeAffixList(suffixes, op.priority(), "", ctx, false).list);
                    }
                    default -> throw new ApiException(400, "invalid_batch_op", "Unsupported batch op: " + op.op());
                }
            }
            out.next = new UserRecord(u.uuid(), u.username(), primary, parents, nodes, meta, prefixes, suffixes, metaEntries);
            out.audit = "Executed batch (" + operations.size() + " ops)";
        });
    }

    public MutationResult setUserTrack(
            String idOrName, String trackName, String targetGroup, Map<String, String> contexts, String actor)
            throws IOException {
        return setUserTrack(idOrName, trackName, targetGroup, contexts, actor, false);
    }

    public MutationResult setUserTrack(
            String idOrName,
            String trackName,
            String targetGroup,
            Map<String, String> contexts,
            String actor,
            boolean createIfMissingUuid) throws IOException {
        String trackKey = requireEntityKey(trackName, "track");
        String cleanTarget = requireEntityKey(targetGroup, "group");
        Map<String, String> cleanCtx = MetaEntry.normalizeContexts(contexts);
        String defGroup = config.defaultGroup();

        return mutateUser(idOrName, actor, createIfMissingUuid, (u, out) -> {
            TrackRecord track = tracks.get(trackKey);
            if (track == null) {
                throw new ApiException(404, "track_not_found", "track not found");
            }
            if (trackIndexOf(track.groups(), cleanTarget) < 0) {
                throw new ApiException(400, "group_not_in_track",
                        "group '" + cleanTarget + "' is not part of track '" + trackKey + "'");
            }
            if (!groups.containsKey(cleanTarget)) {
                throw new ApiException(404, "group_not_found", "group not found");
            }
            Set<String> trackSet = trackGroupSet(track);
            List<ParentEntry> kept = new ArrayList<>();
            for (ParentEntry p : u.parents()) {
                if (trackSet.contains(p.group().toLowerCase(Locale.ROOT))
                        && MetaEntry.sameContexts(p.contexts(), cleanCtx)) {
                    continue;
                }
                kept.add(p);
            }
            List<ParentEntry> nextParents = addParentWithModifier(
                    kept, new ParentEntry(cleanTarget, 0L, cleanCtx), "replace", nowEpoch());
            String primary = u.primaryGroup();
            if (cleanCtx.isEmpty() && (primary.isEmpty() || primary.equals("default")
                    || primary.equalsIgnoreCase(defGroup)
                    || trackSet.contains(primary.toLowerCase(Locale.ROOT)))) {
                primary = cleanTarget;
            }
            out.next = new UserRecord(
                    u.uuid(), u.username(), primary, nextParents, u.nodes(),
                    u.meta(), u.prefixes(), u.suffixes(), u.metaEntries());
            out.audit = "Set track '" + trackKey + "' group to '" + cleanTarget + "'";
        });
    }

    public MutationResult clearUserTrack(
            String idOrName, String trackName, Map<String, String> contexts, String actor) throws IOException {
        String trackKey = requireEntityKey(trackName, "track");
        Map<String, String> cleanCtx = MetaEntry.normalizeContexts(contexts);
        String defGroup = config.defaultGroup();

        return mutateUser(idOrName, actor, (u, out) -> {
            TrackRecord track = tracks.get(trackKey);
            if (track == null) {
                throw new ApiException(404, "track_not_found", "track not found");
            }
            Set<String> trackSet = trackGroupSet(track);
            boolean removed = false;
            List<ParentEntry> kept = new ArrayList<>();
            for (ParentEntry p : u.parents()) {
                if (trackSet.contains(p.group().toLowerCase(Locale.ROOT))
                        && MetaEntry.sameContexts(p.contexts(), cleanCtx)) {
                    removed = true;
                    continue;
                }
                kept.add(p);
            }
            String primary = u.primaryGroup();
            if (cleanCtx.isEmpty() && trackSet.contains(primary.toLowerCase(Locale.ROOT))) {
                primary = defGroup;
                removed = true;
            }
            if (!removed) {
                out.changed = false;
                return;
            }
            out.next = new UserRecord(
                    u.uuid(), u.username(), primary, kept, u.nodes(),
                    u.meta(), u.prefixes(), u.suffixes(), u.metaEntries());
            out.audit = "Cleared track '" + trackKey + "'";
        });
    }

    // -------------------------------------------------------------------------
    // Group Mutations
    // -------------------------------------------------------------------------

    public MutationResult createGroup(String name, int weight, String displayName, String actor) throws IOException {
        String key = validateEntityName(name, "group");
        long rev;
        GroupRecord created;
        rw.writeLock().lock();
        try {
            if (groups.containsKey(key)) {
                throw new ApiException(409, "group_exists", "group already exists");
            }
            created = new GroupRecord(
                    key, displayName == null ? "" : displayName, weight,
                    List.of(), List.of(), Map.of(), List.of(), List.of(), List.of());
            storage.saveGroup(created);
            groups.put(key, created);
            rev = revision.incrementAndGet();
            logActionLocked(actor, "group", key, "Created group " + key + " (weight: " + weight + ")");
        } finally {
            rw.writeLock().unlock();
        }
        notifyEvent(new ChangeEvent(rev, "group_updated", "", "", key, "", safeActor(actor), nowEpoch()));
        return MutationResult.forGroup(rev, false, true, created);
    }

    public MutationResult patchGroup(String name, Integer weight, String displayName, String actor) throws IOException {
        if (weight == null && displayName == null) {
            throw new ApiException(400, "invalid_request", "At least one of weight or displayName is required");
        }
        String key = requireEntityKey(name, "group");
        return mutateGroup(key, actor, (g, out) -> {
            int nextW = weight != null ? weight : g.weight();
            String nextD = displayName != null ? displayName : g.displayName();
            if (nextW == g.weight() && Objects.equals(nextD, g.displayName())) {
                out.changed = false;
                return;
            }
            out.next = new GroupRecord(
                    g.name(), nextD, nextW, g.parents(), g.nodes(),
                    g.meta(), g.prefixes(), g.suffixes(), g.metaEntries());
            out.audit = "Updated group " + key + " (weight=" + nextW + ")";
        });
    }

    public MutationResult deleteGroup(String name, String actor) throws IOException {
        String key = requireEntityKey(name, "group");
        if (key.equals("default") || key.equals(config.defaultGroup())) {
            throw new ApiException(400, "cannot_delete_default", "cannot delete the default group");
        }
        long rev;
        boolean cascaded;
        rw.writeLock().lock();
        try {
            if (!groups.containsKey(key)) {
                throw new ApiException(404, "group_not_found", "group not found");
            }
            String fallbackPrimary = config.defaultGroup();
            Map<UUID, UserRecord> updatedUsers = new LinkedHashMap<>();
            for (UserRecord u : users.values()) {
                boolean parentMatch = hasParentRef(u.parents(), key);
                boolean primaryMatch = u.primaryGroup().equalsIgnoreCase(key);
                if (!parentMatch && !primaryMatch) {
                    continue;
                }
                updatedUsers.put(u.uuid(), new UserRecord(
                        u.uuid(),
                        u.username(),
                        primaryMatch ? fallbackPrimary : u.primaryGroup(),
                        parentMatch ? removeParentRefs(u.parents(), key) : u.parents(),
                        u.nodes(),
                        u.meta(),
                        u.prefixes(),
                        u.suffixes(),
                        u.metaEntries()));
            }
            Map<String, GroupRecord> updatedGroups = new LinkedHashMap<>();
            for (GroupRecord g : groups.values()) {
                if (g.name().equalsIgnoreCase(key) || !hasParentRef(g.parents(), key)) {
                    continue;
                }
                updatedGroups.put(g.name(), new GroupRecord(
                        g.name(), g.displayName(), g.weight(),
                        removeParentRefs(g.parents(), key),
                        g.nodes(), g.meta(), g.prefixes(), g.suffixes(), g.metaEntries()));
            }
            Map<String, TrackRecord> updatedTracks = new LinkedHashMap<>();
            for (TrackRecord t : tracks.values()) {
                if (!hasTrackGroupRef(t.groups(), key)) {
                    continue;
                }
                List<String> kept = new ArrayList<>(t.groups().size());
                for (String g : t.groups()) {
                    if (!g.equalsIgnoreCase(key)) {
                        kept.add(g);
                    }
                }
                updatedTracks.put(t.name(), new TrackRecord(t.name(), kept));
            }

            LocalStorage.Batch batch = new LocalStorage.Batch();
            for (GroupRecord g : updatedGroups.values()) {
                batch.saveGroup(g);
            }
            for (UserRecord u : updatedUsers.values()) {
                batch.saveUser(u);
            }
            for (TrackRecord t : updatedTracks.values()) {
                batch.saveTrack(t);
            }
            batch.deleteGroup(key);
            storage.applyBatch(batch);

            groups.remove(key);
            groups.putAll(updatedGroups);
            users.putAll(updatedUsers);
            tracks.putAll(updatedTracks);
            rebuildNameToUuidLocked();
            rev = revision.incrementAndGet();
            logActionLocked(actor, "group", key, "Deleted group " + key);
            cascaded = !updatedGroups.isEmpty() || !updatedUsers.isEmpty() || !updatedTracks.isEmpty();
        } finally {
            rw.writeLock().unlock();
        }
        long ts = nowEpoch();
        notifyEvent(new ChangeEvent(rev, "group_deleted", "", "", key, "", safeActor(actor), ts));
        if (cascaded) {
            notifyEvent(new ChangeEvent(rev, "reload", "", "", "", "", safeActor(actor), ts));
        }
        return MutationResult.forDelete(rev, false, true);
    }

    public MutationResult renameGroup(String oldName, String newName, String actor) throws IOException {
        String cleanOld = oldName == null ? "" : oldName.trim().toLowerCase(Locale.ROOT);
        String cleanNew = validateEntityName(newName, "group");
        if (cleanOld.isEmpty()) {
            throw new ApiException(400, "invalid_request", "group name cannot be empty");
        }
        if (cleanOld.equals("default") || cleanOld.equals(config.defaultGroup())) {
            throw new ApiException(400, "cannot_rename_default", "cannot rename the default group");
        }

        GroupRecord renamed;
        boolean cascaded;
        long rev;
        rw.writeLock().lock();
        try {
            GroupRecord existing = groups.get(cleanOld);
            if (existing == null) {
                throw new ApiException(404, "group_not_found", "group not found");
            }
            if (cleanOld.equals(cleanNew)) {
                return MutationResult.forGroup(revision.get(), false, false, existing);
            }
            if (groups.containsKey(cleanNew)) {
                throw new ApiException(409, "group_exists", "group already exists");
            }

            renamed = new GroupRecord(
                    cleanNew,
                    existing.displayName(),
                    existing.weight(),
                    rewriteParentRefs(existing.parents(), cleanOld, cleanNew),
                    retargetGroupNodes(existing.nodes(), cleanNew),
                    existing.meta(),
                    existing.prefixes(),
                    existing.suffixes(),
                    existing.metaEntries());

            Map<String, GroupRecord> updatedGroups = new LinkedHashMap<>();
            for (GroupRecord g : groups.values()) {
                if (g.name().equals(cleanOld) || !hasParentRef(g.parents(), cleanOld)) {
                    continue;
                }
                updatedGroups.put(g.name(), new GroupRecord(
                        g.name(), g.displayName(), g.weight(),
                        rewriteParentRefs(g.parents(), cleanOld, cleanNew),
                        g.nodes(), g.meta(), g.prefixes(), g.suffixes(), g.metaEntries()));
            }

            Map<String, TrackRecord> updatedTracks = new LinkedHashMap<>();
            for (TrackRecord t : tracks.values()) {
                if (!hasTrackGroupRef(t.groups(), cleanOld)) {
                    continue;
                }
                List<String> nextGrps = new ArrayList<>(t.groups().size());
                for (String tg : t.groups()) {
                    nextGrps.add(tg.equalsIgnoreCase(cleanOld) ? cleanNew : tg);
                }
                updatedTracks.put(t.name(), new TrackRecord(t.name(), nextGrps));
            }

            Map<UUID, UserRecord> updatedUsers = new LinkedHashMap<>();
            for (UserRecord u : users.values()) {
                boolean primaryMatch = u.primaryGroup().equalsIgnoreCase(cleanOld);
                boolean parentMatch = hasParentRef(u.parents(), cleanOld);
                if (!primaryMatch && !parentMatch) {
                    continue;
                }
                updatedUsers.put(u.uuid(), new UserRecord(
                        u.uuid(),
                        u.username(),
                        primaryMatch ? cleanNew : u.primaryGroup(),
                        parentMatch ? rewriteParentRefs(u.parents(), cleanOld, cleanNew) : u.parents(),
                        u.nodes(), u.meta(), u.prefixes(), u.suffixes(), u.metaEntries()));
            }

            LocalStorage.Batch batch = new LocalStorage.Batch();
            batch.saveGroup(renamed);
            for (GroupRecord gCopy : updatedGroups.values()) {
                batch.saveGroup(gCopy);
            }
            for (TrackRecord tCopy : updatedTracks.values()) {
                batch.saveTrack(tCopy);
            }
            for (UserRecord uCopy : updatedUsers.values()) {
                batch.saveUser(uCopy);
            }
            batch.deleteGroup(cleanOld);
            storage.applyBatch(batch);

            groups.remove(cleanOld);
            groups.put(cleanNew, renamed);
            groups.putAll(updatedGroups);
            tracks.putAll(updatedTracks);
            users.putAll(updatedUsers);
            rebuildNameToUuidLocked();

            rev = revision.incrementAndGet();
            logActionLocked(actor, "group", cleanNew, "Renamed group '" + cleanOld + "' to '" + cleanNew + "'");
            cascaded = !updatedTracks.isEmpty() || !updatedUsers.isEmpty();
        } finally {
            rw.writeLock().unlock();
        }
        long ts = nowEpoch();
        notifyEvent(new ChangeEvent(rev, "group_deleted", "", "", cleanOld, "", safeActor(actor), ts));
        notifyEvent(new ChangeEvent(rev, "group_updated", "", "", cleanNew, "", safeActor(actor), ts));
        if (cascaded) {
            notifyEvent(new ChangeEvent(rev, "reload", "", "", "", "", safeActor(actor), ts));
        }
        return MutationResult.forGroup(rev, false, false, renamed);
    }

    public MutationResult setGroupPermission(
            String name,
            String key,
            boolean value,
            long durationSeconds,
            long expiry,
            Map<String, String> contexts,
            String modifier,
            String actor) throws IOException {
        String cleanGroup = requireEntityKey(name, "group");
        String normKey = normalizePermKey(key);
        Map<String, String> cleanCtx = MetaEntry.normalizeContexts(contexts);
        long now = nowEpoch();
        long effExpiry = resolveExpiry(durationSeconds, expiry, now);
        String cleanMod = normalizeModifier(modifier);

        return mutateGroup(cleanGroup, actor, (g, out) -> {
            List<Node> nextNodes = addNodeWithModifier(
                    g.nodes(),
                    new Node(normKey, value, cleanCtx, effExpiry, "group:" + cleanGroup, g.weight(), false),
                    cleanMod, now);
            out.next = new GroupRecord(
                    g.name(), g.displayName(), g.weight(), g.parents(), nextNodes,
                    g.meta(), g.prefixes(), g.suffixes(), g.metaEntries());
            out.audit = "Set permission '" + normKey + "' = " + value;
        });
    }

    public MutationResult unsetGroupPermission(
            String name, String key, Map<String, String> contexts, boolean tempOnly, String actor)
            throws IOException {
        String cleanGroup = requireEntityKey(name, "group");
        String normKey = normalizePermKey(key);
        Map<String, String> cleanCtx = MetaEntry.normalizeContexts(contexts);

        return mutateGroup(cleanGroup, actor, (g, out) -> {
            RemoveListResult<Node> res = removeNodeList(g.nodes(), normKey, cleanCtx, tempOnly);
            if (!res.removed) {
                out.changed = false;
                return;
            }
            out.next = new GroupRecord(
                    g.name(), g.displayName(), g.weight(), g.parents(), res.list,
                    g.meta(), g.prefixes(), g.suffixes(), g.metaEntries());
            out.audit = (tempOnly ? "Unset temporary permission '" : "Unset permission '") + normKey + "'";
        });
    }

    public MutationResult addGroupParent(
            String name,
            String parentGroup,
            ParentMode mode,
            long durationSeconds,
            long expiry,
            Map<String, String> contexts,
            String actor) throws IOException {
        String cleanGroup = requireEntityKey(name, "group");
        String cleanParent = requireEntityKey(parentGroup, "parent group");
        if (cleanGroup.equals(cleanParent)) {
            throw new ApiException(400, "invalid_parent", "group cannot inherit from itself");
        }
        ParentMode effectiveMode = mode == null ? ParentMode.ADD : mode;
        Map<String, String> cleanCtx = MetaEntry.normalizeContexts(contexts);
        long now = nowEpoch();
        long effExpiry = resolveExpiry(durationSeconds, expiry, now);
        String tempMod = modeToModifier(effectiveMode);

        return mutateGroup(cleanGroup, actor, (g, out) -> {
            if (!groups.containsKey(cleanParent)) {
                throw new ApiException(404, "group_not_found", "parent group not found: " + cleanParent);
            }
            if (wouldCreateParentCycle(cleanGroup, cleanParent)) {
                throw new ApiException(400, "invalid_parent",
                        "group inheritance cycle: '" + cleanGroup + "' cannot inherit from '" + cleanParent + "'");
            }
            List<ParentEntry> base = baseParentsForMode(g.parents(), effectiveMode, cleanCtx);
            List<ParentEntry> nextParents = addParentWithModifier(
                    base, new ParentEntry(cleanParent, effExpiry, cleanCtx), tempMod, now);
            out.next = new GroupRecord(
                    g.name(), g.displayName(), g.weight(), nextParents, g.nodes(),
                    g.meta(), g.prefixes(), g.suffixes(), g.metaEntries());
            out.audit = "Added parent '" + cleanParent + "'";
        });
    }

    public MutationResult removeGroupParent(
            String name, String parentGroup, Map<String, String> contexts, boolean tempOnly, String actor)
            throws IOException {
        String cleanGroup = requireEntityKey(name, "group");
        String cleanParent = requireEntityKey(parentGroup, "parent group");
        Map<String, String> cleanCtx = MetaEntry.normalizeContexts(contexts);

        return mutateGroup(cleanGroup, actor, (g, out) -> {
            RemoveListResult<ParentEntry> res = removeParentList(g.parents(), cleanParent, cleanCtx, tempOnly);
            if (!res.removed) {
                out.changed = false;
                return;
            }
            out.next = new GroupRecord(
                    g.name(), g.displayName(), g.weight(), res.list, g.nodes(),
                    g.meta(), g.prefixes(), g.suffixes(), g.metaEntries());
            out.audit = (tempOnly ? "Removed temporary parent '" : "Removed parent '") + cleanParent + "'";
        });
    }

    public MutationResult setGroupMeta(
            String name,
            String key,
            String value,
            long durationSeconds,
            long expiry,
            Map<String, String> contexts,
            String modifier,
            String actor) throws IOException {
        return setGroupMeta(name, key, value, 0, durationSeconds, expiry, contexts, modifier, actor);
    }

    public MutationResult setGroupMeta(
            String name,
            String key,
            String value,
            int priority,
            long durationSeconds,
            long expiry,
            Map<String, String> contexts,
            String modifier,
            String actor) throws IOException {
        String cleanGroup = requireEntityKey(name, "group");
        String cleanKey = requireNonBlank(key, "meta key");
        String cleanVal = value == null ? "" : value;
        Map<String, String> cleanCtx = MetaEntry.normalizeContexts(contexts);
        long now = nowEpoch();
        long effExpiry = resolveExpiry(durationSeconds, expiry, now);
        String cleanMod = normalizeModifier(modifier);

        return mutateGroup(cleanGroup, actor, (g, out) -> {
            MetaMutationResult mm = setMetaEntryList(
                    g.meta(), g.metaEntries(),
                    new MetaEntry(cleanKey, cleanVal, priority, effExpiry, cleanCtx), cleanMod, now);
            out.next = new GroupRecord(
                    g.name(), g.displayName(), g.weight(), g.parents(), g.nodes(),
                    mm.meta, g.prefixes(), g.suffixes(), mm.entries);
            out.audit = "Set meta '" + cleanKey + "'";
        });
    }

    public MutationResult unsetGroupMeta(
            String name, String key, Map<String, String> contexts, boolean tempOnly, String actor)
            throws IOException {
        String cleanGroup = requireEntityKey(name, "group");
        String cleanKey = requireNonBlank(key, "meta key");
        Map<String, String> cleanCtx = MetaEntry.normalizeContexts(contexts);

        return mutateGroup(cleanGroup, actor, (g, out) -> {
            MetaMutationResult mm = unsetMetaEntryList(g.meta(), g.metaEntries(), cleanKey, cleanCtx, tempOnly);
            if (!mm.changed) {
                out.changed = false;
                return;
            }
            out.next = new GroupRecord(
                    g.name(), g.displayName(), g.weight(), g.parents(), g.nodes(),
                    mm.meta, g.prefixes(), g.suffixes(), mm.entries);
            out.audit = (tempOnly ? "Unset temporary meta '" : "Unset meta '") + cleanKey + "'";
        });
    }

    public MutationResult setGroupAffix(
            String name,
            boolean isPrefix,
            int priority,
            String value,
            long durationSeconds,
            long expiry,
            Map<String, String> contexts,
            String mode,
            String modifier,
            String actor) throws IOException {
        String cleanGroup = requireEntityKey(name, "group");
        String cleanVal = value == null ? "" : value;
        Map<String, String> cleanCtx = MetaEntry.normalizeContexts(contexts);
        long now = nowEpoch();
        long effExpiry = resolveExpiry(durationSeconds, expiry, now);
        String cleanMod = normalizeModifier(modifier);
        boolean replaceInCtx = "set".equalsIgnoreCase(mode);
        PriorityMeta pm = new PriorityMeta(priority, cleanVal, effExpiry, cleanCtx);

        return mutateGroup(cleanGroup, actor, (g, out) -> {
            List<PriorityMeta> src = isPrefix ? g.prefixes() : g.suffixes();
            List<PriorityMeta> next = replaceInCtx
                    ? setAffixInContextList(src, pm)
                    : addAffixWithModifierList(src, pm, cleanMod, now);
            out.next = new GroupRecord(
                    g.name(), g.displayName(), g.weight(), g.parents(), g.nodes(), g.meta(),
                    isPrefix ? next : g.prefixes(),
                    isPrefix ? g.suffixes() : next,
                    g.metaEntries());
            out.audit = "Set " + (isPrefix ? "prefix" : "suffix") + " (priority " + priority + ")";
        });
    }

    public MutationResult removeGroupAffix(
            String name,
            boolean isPrefix,
            int priority,
            String value,
            Map<String, String> contexts,
            boolean tempOnly,
            String actor) throws IOException {
        String cleanGroup = requireEntityKey(name, "group");
        Map<String, String> cleanCtx = MetaEntry.normalizeContexts(contexts);
        String valFilter = value == null ? "" : value;

        return mutateGroup(cleanGroup, actor, (g, out) -> {
            List<PriorityMeta> src = isPrefix ? g.prefixes() : g.suffixes();
            RemoveListResult<PriorityMeta> res = removeAffixList(src, priority, valFilter, cleanCtx, tempOnly);
            if (!res.removed) {
                out.changed = false;
                return;
            }
            out.next = new GroupRecord(
                    g.name(), g.displayName(), g.weight(), g.parents(), g.nodes(), g.meta(),
                    isPrefix ? res.list : g.prefixes(),
                    isPrefix ? g.suffixes() : res.list,
                    g.metaEntries());
            out.audit = (tempOnly ? "Removed temporary " : "Removed ") + (isPrefix ? "prefix" : "suffix")
                    + " (priority " + priority + ")";
        });
    }

    public MutationResult setGroupTrack(
            String name, String trackName, String targetGroup, Map<String, String> contexts, String actor)
            throws IOException {
        String cleanGroup = requireEntityKey(name, "group");
        String trackKey = requireEntityKey(trackName, "track");
        String cleanTarget = requireEntityKey(targetGroup, "target group");
        if (cleanGroup.equals(cleanTarget)) {
            throw new ApiException(400, "invalid_parent", "group cannot inherit from itself");
        }
        Map<String, String> cleanCtx = MetaEntry.normalizeContexts(contexts);

        return mutateGroup(cleanGroup, actor, (g, out) -> {
            TrackRecord track = tracks.get(trackKey);
            if (track == null) {
                throw new ApiException(404, "track_not_found", "track not found");
            }
            if (trackIndexOf(track.groups(), cleanTarget) < 0) {
                throw new ApiException(400, "group_not_in_track",
                        "group '" + cleanTarget + "' is not part of track '" + trackKey + "'");
            }
            if (!groups.containsKey(cleanTarget)) {
                throw new ApiException(404, "group_not_found", "group not found");
            }
            if (wouldCreateParentCycle(cleanGroup, cleanTarget)) {
                throw new ApiException(400, "invalid_parent",
                        "group inheritance cycle: '" + cleanGroup + "' cannot inherit from '" + cleanTarget + "'");
            }
            Set<String> trackSet = trackGroupSet(track);
            List<ParentEntry> kept = new ArrayList<>();
            for (ParentEntry p : g.parents()) {
                if (trackSet.contains(p.group().toLowerCase(Locale.ROOT))
                        && MetaEntry.sameContexts(p.contexts(), cleanCtx)) {
                    continue;
                }
                kept.add(p);
            }
            List<ParentEntry> nextParents = addParentWithModifier(
                    kept, new ParentEntry(cleanTarget, 0L, cleanCtx), "replace", nowEpoch());
            out.next = new GroupRecord(
                    g.name(), g.displayName(), g.weight(), nextParents, g.nodes(),
                    g.meta(), g.prefixes(), g.suffixes(), g.metaEntries());
            out.audit = "Set track '" + trackKey + "' parent to '" + cleanTarget + "'";
        });
    }

    public MutationResult clearGroupTrack(
            String name, String trackName, Map<String, String> contexts, String actor) throws IOException {
        String cleanGroup = requireEntityKey(name, "group");
        String trackKey = requireEntityKey(trackName, "track");
        Map<String, String> cleanCtx = MetaEntry.normalizeContexts(contexts);

        return mutateGroup(cleanGroup, actor, (g, out) -> {
            TrackRecord track = tracks.get(trackKey);
            if (track == null) {
                throw new ApiException(404, "track_not_found", "track not found");
            }
            Set<String> trackSet = trackGroupSet(track);
            boolean removed = false;
            List<ParentEntry> kept = new ArrayList<>();
            for (ParentEntry p : g.parents()) {
                if (trackSet.contains(p.group().toLowerCase(Locale.ROOT))
                        && MetaEntry.sameContexts(p.contexts(), cleanCtx)) {
                    removed = true;
                    continue;
                }
                kept.add(p);
            }
            if (!removed) {
                out.changed = false;
                return;
            }
            out.next = new GroupRecord(
                    g.name(), g.displayName(), g.weight(), kept, g.nodes(),
                    g.meta(), g.prefixes(), g.suffixes(), g.metaEntries());
            out.audit = "Cleared track '" + trackKey + "'";
        });
    }

    // -------------------------------------------------------------------------
    // Track Mutations
    // -------------------------------------------------------------------------

    public MutationResult createTrack(String name, List<String> trackGroups, String actor) throws IOException {
        String key = validateEntityName(name, "track");
        TrackRecord created;
        long rev;
        rw.writeLock().lock();
        try {
            if (tracks.containsKey(key)) {
                throw new ApiException(409, "track_exists", "track already exists");
            }
            List<String> validated = validateTrackGroupsLocked(trackGroups);
            created = new TrackRecord(key, validated);
            storage.saveTrack(created);
            tracks.put(key, created);
            rev = revision.incrementAndGet();
            logActionLocked(actor, "track", key, "Created track " + key);
        } finally {
            rw.writeLock().unlock();
        }
        notifyEvent(new ChangeEvent(rev, "track_updated", "", "", "", key, safeActor(actor), nowEpoch()));
        return MutationResult.forTrack(rev, false, true, created);
    }

    public MutationResult putTrack(String name, List<String> trackGroups, String actor) throws IOException {
        String key = requireEntityKey(name, "track");
        TrackRecord updated;
        long rev;
        rw.writeLock().lock();
        try {
            if (!tracks.containsKey(key)) {
                throw new ApiException(404, "track_not_found", "track not found");
            }
            List<String> validated = validateTrackGroupsLocked(trackGroups);
            updated = new TrackRecord(key, validated);
            storage.saveTrack(updated);
            tracks.put(key, updated);
            rev = revision.incrementAndGet();
            logActionLocked(actor, "track", key, "Updated track groups (" + validated.size() + ")");
        } finally {
            rw.writeLock().unlock();
        }
        notifyEvent(new ChangeEvent(rev, "track_updated", "", "", "", key, safeActor(actor), nowEpoch()));
        return MutationResult.forTrack(rev, false, false, updated);
    }

    public MutationResult deleteTrack(String name, String actor) throws IOException {
        String key = requireEntityKey(name, "track");
        long rev;
        rw.writeLock().lock();
        try {
            if (!tracks.containsKey(key)) {
                throw new ApiException(404, "track_not_found", "track not found");
            }
            storage.deleteTrack(key);
            tracks.remove(key);
            rev = revision.incrementAndGet();
            logActionLocked(actor, "track", key, "Deleted track " + key);
        } finally {
            rw.writeLock().unlock();
        }
        notifyEvent(new ChangeEvent(rev, "track_deleted", "", "", "", key, safeActor(actor), nowEpoch()));
        return MutationResult.forDelete(rev, false, true);
    }

    public MutationResult renameTrack(String oldName, String newName, String actor) throws IOException {
        String cleanOld = oldName == null ? "" : oldName.trim().toLowerCase(Locale.ROOT);
        String cleanNew = validateEntityName(newName, "track");
        if (cleanOld.isEmpty()) {
            throw new ApiException(400, "invalid_request", "track name cannot be empty");
        }
        TrackRecord renamed;
        long rev;
        rw.writeLock().lock();
        try {
            TrackRecord existing = tracks.get(cleanOld);
            if (existing == null) {
                throw new ApiException(404, "track_not_found", "track not found");
            }
            if (cleanOld.equals(cleanNew)) {
                return MutationResult.forTrack(revision.get(), false, false, existing);
            }
            if (tracks.containsKey(cleanNew)) {
                throw new ApiException(409, "track_exists", "track already exists");
            }
            renamed = new TrackRecord(cleanNew, existing.groups());
            storage.saveTrack(renamed);
            try {
                storage.deleteTrack(cleanOld);
            } catch (IOException delErr) {
                try {
                    storage.deleteTrack(cleanNew);
                } catch (IOException ignored) {
                }
                throw delErr;
            }
            tracks.remove(cleanOld);
            tracks.put(cleanNew, renamed);
            rev = revision.incrementAndGet();
            logActionLocked(actor, "track", cleanNew, "Renamed track '" + cleanOld + "' to '" + cleanNew + "'");
        } finally {
            rw.writeLock().unlock();
        }
        long ts = nowEpoch();
        notifyEvent(new ChangeEvent(rev, "track_deleted", "", "", "", cleanOld, safeActor(actor), ts));
        notifyEvent(new ChangeEvent(rev, "track_updated", "", "", "", cleanNew, safeActor(actor), ts));
        return MutationResult.forTrack(rev, false, false, renamed);
    }

    // -------------------------------------------------------------------------
    // Search & Bulk Update
    // -------------------------------------------------------------------------

    public SearchResultRecord search(String query) {
        String clean = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        if (clean.isEmpty()) {
            return new SearchResultRecord(revision.get(), "", List.of(), List.of());
        }
        boolean isGroupQuery = false;
        String targetGroup = "";
        if (clean.startsWith("group.")) {
            isGroupQuery = true;
            targetGroup = clean.substring("group.".length());
        } else if (clean.startsWith("parent:")) {
            isGroupQuery = true;
            targetGroup = clean.substring("parent:".length());
        }

        List<SearchHitRecord> groupHits = new ArrayList<>();
        List<SearchHitRecord> userHits = new ArrayList<>();
        long rev;
        rw.readLock().lock();
        try {
            rev = revision.get();
            long now = nowEpoch();
            for (GroupRecord g : groups.values()) {
                if (isGroupQuery) {
                    for (ParentEntry p : g.parents()) {
                        if (!p.isExpired(now) && p.group().equalsIgnoreCase(targetGroup)) {
                            groupHits.add(new SearchHitRecord(
                                    "group", g.name(), "", "group." + p.group(), true, p.expiry(), p.contexts()));
                        }
                    }
                    continue;
                }
                for (Node n : g.nodes()) {
                    if (!n.isExpired(now) && nodeKeyMatchesQuery(n.key(), clean)) {
                        groupHits.add(new SearchHitRecord(
                                "group", g.name(), "", n.key(), n.value(), n.expiry(), n.contexts()));
                    }
                }
            }
            for (UserRecord u : users.values()) {
                String label = u.username().isEmpty() ? u.uuid().toString() : u.username();
                if (isGroupQuery) {
                    if (u.primaryGroup().equalsIgnoreCase(targetGroup)) {
                        userHits.add(new SearchHitRecord(
                                "user", label, u.uuid().toString(),
                                "group." + targetGroup + " (primary)", true, 0L, Map.of()));
                    }
                    for (ParentEntry p : u.parents()) {
                        if (!p.isExpired(now) && p.group().equalsIgnoreCase(targetGroup)) {
                            userHits.add(new SearchHitRecord(
                                    "user", label, u.uuid().toString(),
                                    "group." + p.group(), true, p.expiry(), p.contexts()));
                        }
                    }
                    continue;
                }
                for (Node n : u.nodes()) {
                    if (!n.isExpired(now) && nodeKeyMatchesQuery(n.key(), clean)) {
                        userHits.add(new SearchHitRecord(
                                "user", label, u.uuid().toString(), n.key(), n.value(), n.expiry(), n.contexts()));
                    }
                }
            }
        } finally {
            rw.readLock().unlock();
        }
        Comparator<SearchHitRecord> hitCmp = Comparator.comparing(SearchHitRecord::target)
                .thenComparing(SearchHitRecord::nodeKey);
        groupHits.sort(hitCmp);
        userHits.sort(hitCmp);
        return new SearchResultRecord(rev, clean, groupHits, userHits);
    }

    public BulkUpdateSummaryRecord bulkUpdate(
            String scope,
            String action,
            String field,
            String value,
            List<BulkConstraintRecord> constraints,
            boolean dryRun,
            String actor) throws IOException {
        String cleanScope = (scope == null || scope.isBlank()) ? "all" : scope.trim().toLowerCase(Locale.ROOT);
        if (!cleanScope.equals("all") && !cleanScope.equals("users") && !cleanScope.equals("groups")) {
            throw new ApiException(400, "invalid_bulk_scope", "invalid bulkupdate scope: " + scope);
        }
        String cleanAction = action == null ? "" : action.trim().toLowerCase(Locale.ROOT);
        if (!cleanAction.equals("update") && !cleanAction.equals("delete")) {
            throw new ApiException(400, "invalid_bulk_action", "invalid bulkupdate action: " + action);
        }
        String cleanField = field == null ? "" : field.trim().toLowerCase(Locale.ROOT);
        String cleanVal = value == null ? "" : value.trim();
        if (cleanAction.equals("update")) {
            if (!cleanField.equals("permission") && !cleanField.equals("server") && !cleanField.equals("world")) {
                throw new ApiException(400, "invalid_bulk_field", "invalid bulkupdate field: " + field);
            }
            if (cleanField.equals("permission")) {
                cleanVal = normalizePermKey(cleanVal);
            }
            if (cleanVal.isEmpty()) {
                throw new ApiException(400, "invalid_bulk_value", "bulkupdate value cannot be empty for update action");
            }
        }

        List<BulkConstraintRecord> cleanConstraints = new ArrayList<>();
        if (constraints != null) {
            for (BulkConstraintRecord c : constraints) {
                String cf = c.field() == null ? "" : c.field().trim().toLowerCase(Locale.ROOT);
                String cop = c.operator() == null ? "" : c.operator().trim();
                if (!cf.equals("permission") && !cf.equals("value") && !cf.equals("server") && !cf.equals("world")) {
                    throw new ApiException(400, "invalid_constraint", "invalid constraint field: " + c.field());
                }
                if (!cop.equals("==") && !cop.equals("!=") && !cop.equals("~~") && !cop.equals("!~")) {
                    throw new ApiException(400, "invalid_constraint", "invalid constraint operator: " + c.operator());
                }
                String pat = c.pattern() == null ? "" : c.pattern().trim();
                if (cf.equals("permission") || cf.equals("value")) {
                    pat = pat.toLowerCase(Locale.ROOT);
                }
                cleanConstraints.add(new BulkConstraintRecord(cf, cop, pat));
            }
        }

        int groupsChanged = 0;
        int usersChanged = 0;
        int nodesAffected = 0;
        long rev;

        rw.writeLock().lock();
        try {
            rev = revision.get();
            List<GroupRecord> nextGroups = new ArrayList<>();
            List<UserRecord> nextUsers = new ArrayList<>();

            if (cleanScope.equals("all") || cleanScope.equals("groups")) {
                for (GroupRecord g : groups.values()) {
                    BulkSliceResult br = applyBulkToNodes(g.nodes(), cleanAction, cleanField, cleanVal, cleanConstraints);
                    if (br.changed) {
                        groupsChanged++;
                        nodesAffected += br.affected;
                        if (!dryRun) {
                            nextGroups.add(new GroupRecord(
                                    g.name(), g.displayName(), g.weight(), g.parents(), br.nodes,
                                    g.meta(), g.prefixes(), g.suffixes(), g.metaEntries()));
                        }
                    }
                }
            }
            if (cleanScope.equals("all") || cleanScope.equals("users")) {
                for (UserRecord u : users.values()) {
                    BulkSliceResult br = applyBulkToNodes(u.nodes(), cleanAction, cleanField, cleanVal, cleanConstraints);
                    if (br.changed) {
                        usersChanged++;
                        nodesAffected += br.affected;
                        if (!dryRun) {
                            nextUsers.add(new UserRecord(
                                    u.uuid(), u.username(), u.primaryGroup(), u.parents(), br.nodes,
                                    u.meta(), u.prefixes(), u.suffixes(), u.metaEntries()));
                        }
                    }
                }
            }

            if (dryRun || (nextGroups.isEmpty() && nextUsers.isEmpty())) {
                return new BulkUpdateSummaryRecord(dryRun, groupsChanged, usersChanged, nodesAffected, rev);
            }
            LocalStorage.Batch batch = new LocalStorage.Batch();
            for (GroupRecord g : nextGroups) {
                batch.saveGroup(g);
            }
            for (UserRecord u : nextUsers) {
                batch.saveUser(u);
            }
            storage.applyBatch(batch);
            for (GroupRecord g : nextGroups) {
                groups.put(g.name(), g);
            }
            for (UserRecord u : nextUsers) {
                users.put(u.uuid(), u);
            }
            rev = revision.incrementAndGet();
            logActionLocked(actor, "general", "bulkupdate",
                    String.format("BulkUpdate %s %s (%d nodes across %d groups, %d users)",
                            cleanScope, cleanAction, nodesAffected, groupsChanged, usersChanged));
        } finally {
            rw.writeLock().unlock();
        }
        notifyEvent(new ChangeEvent(rev, "reload", "", "", "", "", safeActor(actor), nowEpoch()));
        return new BulkUpdateSummaryRecord(false, groupsChanged, usersChanged, nodesAffected, rev);
    }

    // -------------------------------------------------------------------------
    // Portable StonyPermsWeb Editor / Tree / Verbose Sessions & Apply
    // -------------------------------------------------------------------------

    public EditorSessionResult createEditorSession(
            String actor,
            String commandAlias,
            String targetType,
            String target,
            String filter,
            List<String> extraPermissions,
            Map<String, List<String>> extraContexts) throws IOException {
        long nowMs = System.currentTimeMillis();
        long expiresAt = nowMs + WEB_SESSION_TTL_MS;
        String token = randomBase64Token(16);
        String cleanType = (targetType == null || targetType.isBlank()) ? "all" : targetType.trim().toLowerCase(Locale.ROOT);
        String cleanTarget = target == null ? "" : target.trim();
        String effActor = safeActor(actor).isEmpty() ? "Console" : actor.trim();
        String effAlias = (commandAlias == null || commandAlias.isBlank()) ? "sp" : commandAlias.trim();
        String effFilter = filter == null ? "" : filter.trim();

        List<JsonLocalStorage.StoredGroup> storedGroups;
        List<JsonLocalStorage.StoredTrack> storedTracks;
        List<JsonLocalStorage.StoredUser> storedUsers;
        List<GroupRecord> allGroups;
        List<UserRecord> includedUsers = new ArrayList<>();
        long rev;
        rw.readLock().lock();
        try {
            rev = revision.get();
            allGroups = fetchGroups();
            storedGroups = allGroups.stream().map(JsonLocalStorage::toStoredGroup).toList();
            List<TrackRecord> allTracks = fetchTracks();
            storedTracks = allTracks.stream().map(JsonLocalStorage::toStoredTrack).toList();
            UsersPage page = listUsers("", 0, MAX_EDITOR_USERS);
            storedUsers = new ArrayList<>(page.users().size() + 1);
            Set<UUID> seen = new HashSet<>(page.users().size());
            for (UserSummary us : page.users()) {
                UserRecord full = users.get(us.uuid());
                if (full != null) {
                    storedUsers.add(JsonLocalStorage.toStoredUser(full));
                    includedUsers.add(full);
                    seen.add(full.uuid());
                }
            }
            if ("user".equals(cleanType) && !cleanTarget.isEmpty()) {
                Optional<UserRecord> targetOpt = resolveUserByName(cleanTarget);
                if (targetOpt.isPresent()) {
                    UserRecord tu = targetOpt.get();
                    if (seen.add(tu.uuid())) {
                        storedUsers.add(JsonLocalStorage.toStoredUser(tu));
                        includedUsers.add(tu);
                    }
                    cleanTarget = tu.uuid().toString();
                }
            }
        } finally {
            rw.readLock().unlock();
        }

        List<String> runtimeServers;
        List<String> runtimePerms;
        synchronized (webStateLock) {
            runtimeServers = webOnlineServers;
            runtimePerms = webRuntimePermissions;
        }
        BackendCatalogSnapshot catalog = backendCatalogSnapshot();

        TreeSet<String> knownPerms = new TreeSet<>(DEFAULT_KNOWN_PERMISSIONS);
        for (GroupRecord g : allGroups) {
            for (Node n : g.nodes()) {
                if (!n.key().isEmpty()) {
                    knownPerms.add(n.key());
                }
            }
        }
        for (UserRecord u : includedUsers) {
            for (Node n : u.nodes()) {
                if (!n.key().isEmpty()) {
                    knownPerms.add(n.key());
                }
            }
        }
        addBoundedPerms(knownPerms, runtimePerms);
        addBoundedPerms(knownPerms, extraPermissions);
        addBoundedPerms(knownPerms, catalog.permissions());
        List<String> knownPermsList = knownPerms.size() > MAX_KNOWN_PERMISSIONS
                ? List.copyOf(new ArrayList<>(knownPerms).subList(0, MAX_KNOWN_PERMISSIONS))
                : List.copyOf(knownPerms);

        Map<String, TreeSet<String>> ctxSets = new LinkedHashMap<>();
        collectContextsFromEntities(ctxSets, allGroups, includedUsers, runtimeServers, extraContexts, catalog.contexts());
        Map<String, List<String>> potentialContexts = new LinkedHashMap<>(ctxSets.size());
        for (Map.Entry<String, TreeSet<String>> e : ctxSets.entrySet()) {
            if (!e.getValue().isEmpty()) {
                potentialContexts.put(e.getKey(), List.copyOf(e.getValue()));
            }
        }

        String targetQuery = "";
        if (!cleanTarget.isEmpty()) {
            if ("group".equals(cleanType)) {
                targetQuery = "group:" + cleanTarget.toLowerCase(Locale.ROOT);
            } else if ("user".equals(cleanType)) {
                targetQuery = "user:" + cleanTarget;
            } else if ("track".equals(cleanType)) {
                targetQuery = "track:" + cleanTarget.toLowerCase(Locale.ROOT);
            }
        }

        if (webLiveSave) {
            PortableWebCodec.EditorSessionMetadata meta = new PortableWebCodec.EditorSessionMetadata();
            meta.commandAlias = effAlias;
            meta.actor = effActor;
            meta.targetType = cleanType;
            meta.target = cleanTarget.isEmpty() ? null : cleanTarget;
            meta.filter = effFilter.isEmpty() ? null : effFilter;
            meta.time = nowMs;
            meta.expiresAt = expiresAt;
            meta.defaultGroup = config.defaultGroup();
            meta.revision = rev;
            meta.liveSave = true;
            meta.pluginVersion = webPluginVersion.isEmpty() ? null : webPluginVersion;

            PortableWebCodec.EditorSessionData session = new PortableWebCodec.EditorSessionData();
            session.token = token;
            session.metadata = meta;
            session.groups = storedGroups;
            session.tracks = storedTracks;
            session.users = storedUsers;
            session.knownPermissions = knownPermsList;
            session.potentialContexts = potentialContexts.isEmpty() ? null : potentialContexts;

            synchronized (webStateLock) {
                pruneSessionMapLocked(editorSessions, nowMs, MAX_WEB_SESSIONS);
                editorSessions.put(token, new SessionEntry<>(nowMs, expiresAt, session));
            }
            String path = "/editor?session=" + token;
            if (!targetQuery.isEmpty()) {
                path += "&target=" + PortableWebCodec.urlEscapeSimple(targetQuery);
            }
            String url = PortableWebCodec.joinWebPath(effectiveWebBaseUrl(), path);
            return new EditorSessionResult(token, url, "", expiresAt, true);
        }

        if (!config.webPasteUrl().isEmpty()) {
            PortableWebCodec.EditorSessionMetadata meta = new PortableWebCodec.EditorSessionMetadata();
            meta.commandAlias = effAlias;
            meta.actor = effActor;
            meta.targetType = cleanType;
            meta.target = cleanTarget.isEmpty() ? null : cleanTarget;
            meta.filter = effFilter.isEmpty() ? null : effFilter;
            meta.time = nowMs;
            meta.expiresAt = expiresAt;
            meta.defaultGroup = config.defaultGroup();
            meta.revision = rev;
            meta.liveSave = false;
            meta.pluginVersion = webPluginVersion.isEmpty() ? null : webPluginVersion;

            PortableWebCodec.EditorSessionData session = new PortableWebCodec.EditorSessionData();
            session.token = token;
            session.metadata = meta;
            session.groups = storedGroups;
            session.tracks = storedTracks;
            session.users = storedUsers;
            session.knownPermissions = knownPermsList;
            session.potentialContexts = potentialContexts.isEmpty() ? null : potentialContexts;

            String route = targetQuery.isEmpty()
                    ? "editor"
                    : "editor?target=" + PortableWebCodec.urlEscapeSimple(targetQuery);
            Optional<String> pasteUrl = tryUploadPasteUrl(route, PasteE2E.PURPOSE_EDITOR_SESSION, session);
            if (pasteUrl.isPresent()) {
                return new EditorSessionResult(token, pasteUrl.get(), "", expiresAt, false);
            }
        }

        PortableWebCodec.EditorSavePayload payload = new PortableWebCodec.EditorSavePayload();
        payload.groups = storedGroups;
        payload.tracks = storedTracks;
        payload.users = storedUsers;
        payload.baseRevision = rev;
        payload.actor = effActor;

        String code = encodePortableOrThrow(payload, "Editor");
        String suffix = targetQuery.isEmpty()
                ? "/editor#data=" + code
                : "/editor?target=" + PortableWebCodec.urlEscapeSimple(targetQuery) + "#data=" + code;
        String url = PortableWebCodec.joinWebPath(effectiveWebBaseUrl(), suffix);
        return new EditorSessionResult(token, url, "", expiresAt, false);
    }

    public Optional<PortableWebCodec.EditorSessionData> getEditorSession(String token) {
        return getSessionEntry(editorSessions, token);
    }

    public EditorSaveResult saveEditorSession(String token, PortableWebCodec.EditorSavePayload payload)
            throws IOException {
        PortableWebCodec.EditorSessionData session = getEditorSession(token)
                .orElseThrow(() -> new ApiException(404, "session_not_found", "editor session does not exist or has expired"));
        String actor = (payload != null && payload.actor != null && !payload.actor.isBlank())
                ? payload.actor.trim()
                : (session.metadata != null ? session.metadata.actor : "web-editor");
        EditorApplyResult summary = applyEditorPayload(actor, payload);
        String shortCode = createShortApplyCode(payload);
        return new EditorSaveResult(summary, shortCode);
    }

    public String createShortApplyCode(PortableWebCodec.EditorSavePayload payload) {
        String code = SHORT_APPLY_PREFIX + randomBase64Token(9);
        long nowMs = System.currentTimeMillis();
        synchronized (webStateLock) {
            pruneSessionMapLocked(applyCodes, nowMs, MAX_APPLY_CODES);
            applyCodes.put(code, new SessionEntry<>(nowMs, nowMs + APPLY_CODE_TTL_MS, payload));
        }
        return code;
    }

    public static String readEditorEditFile(Path baseDir, String rawName) throws IOException {
        String name = rawName == null ? "" : rawName.trim();
        if (name.isEmpty() || ".".equals(name) || "..".equals(name)
                || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0
                || name.indexOf('\0') >= 0 || hasControlChars(name)) {
            throw new ApiException(400, "invalid_code", "invalid .spedit file name");
        }
        if (!name.toLowerCase(Locale.ROOT).endsWith(".spedit")) {
            name = name + ".spedit";
        }
        if (baseDir == null) {
            throw new ApiException(400, "invalid_code", "could not read " + name);
        }
        Path importsDir = baseDir.resolve("imports");
        if (!Files.isDirectory(importsDir)) {
            throw new ApiException(400, "invalid_code", "could not read " + name);
        }
        Path realImportsDir = importsDir.toRealPath();
        Path path = realImportsDir.resolve(name).normalize();
        if (!realImportsDir.equals(path.getParent())) {
            throw new ApiException(400, "invalid_code", "invalid .spedit file name");
        }
        if (Files.isSymbolicLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new ApiException(400, "invalid_code", "could not read " + name);
        }
        Path realPath;
        try {
            realPath = path.toRealPath();
        } catch (IOException error) {
            throw new ApiException(400, "invalid_code", "could not read " + name);
        }
        if (!realPath.startsWith(realImportsDir)) {
            throw new ApiException(400, "invalid_code", "the .spedit file escapes the imports directory");
        }
        long maxFileBytes = 2L * PortableWebCodec.MAX_PORTABLE_CODE_BYTES;
        if (Files.size(realPath) > maxFileBytes) {
            throw new ApiException(400, "payload_too_large", name + " is too large");
        }
        String code = Files.readString(realPath, StandardCharsets.UTF_8).trim();
        if (code.isEmpty()) {
            throw new ApiException(400, "invalid_apply_code", "the .spedit file is empty");
        }
        return code;
    }

    public EditorApplyResult applyEditorFile(String rawName, String actor) throws IOException {
        String code = readEditorEditFile(config.storageDir(), rawName);
        return applyEditorCode(code, actor);
    }

    public EditorApplyResult applyEditorCode(String rawCode, String actor) throws IOException {
        String code = rawCode == null ? "" : rawCode.trim();
        if (code.startsWith(PortableWebCodec.PORTABLE_PREFIX) || code.startsWith(PortableWebCodec.DELTA_PREFIX)) {
            PortableWebCodec.EditorSavePayload payload = PortableWebCodec.decodeEditorPayload(code);
            String effActor = (actor == null || actor.isBlank()) ? payload.actor : actor.trim();
            return applyEditorPayload(effActor, payload);
        }
        if (code.startsWith(PasteE2E.APPLY_CODE_PREFIX)) {
            PasteE2E.ParsedPasteCode parsed = PasteE2E.parseApplyCode(code)
                    .orElseThrow(() -> new ApiException(400, "invalid_code", "invalid applyedits p1_ code"));
            String pasteUrl = config.webPasteUrl();
            if (pasteUrl == null || pasteUrl.isEmpty()) {
                throw new ApiException(400, "paste_relay_disabled",
                        "web_paste_url is disabled; cannot fetch p1_ applyedits code");
            }
            byte[] jsonBytes;
            try {
                jsonBytes = pasteRelay.download(
                        pasteUrl,
                        parsed.id(),
                        parsed.key(),
                        PasteE2E.PURPOSE_EDITOR_APPLY,
                        PasteE2E.MAX_APPLY_JSON_BYTES);
            } catch (IllegalArgumentException error) {
                throw new ApiException(400, "invalid_apply_code", error.getMessage());
            }
            PortableWebCodec.EditorSavePayload payload;
            try {
                payload = JsonLocalStorage.COMPACT_GSON.fromJson(
                        new String(jsonBytes, StandardCharsets.UTF_8),
                        PortableWebCodec.EditorSavePayload.class);
                if (payload == null) {
                    throw new ApiException(400, "invalid_apply_code", "empty JSON payload");
                }
            } catch (ApiException error) {
                throw error;
            } catch (RuntimeException error) {
                throw new ApiException(400, "invalid_apply_code", "invalid JSON payload");
            }
            String effActor = (actor == null || actor.isBlank()) ? payload.actor : actor.trim();
            EditorApplyResult summary = applyEditorPayload(effActor, payload);
            pasteRelay.deleteApplyPasteBestEffort(pasteUrl, parsed.id());
            return summary;
        }
        if (code.startsWith(SHORT_APPLY_PREFIX)) {
            long nowMs = System.currentTimeMillis();
            PortableWebCodec.EditorSavePayload payload;
            synchronized (webStateLock) {
                SessionEntry<PortableWebCodec.EditorSavePayload> entry = applyCodes.remove(code);
                if (entry == null || nowMs > entry.expiresAtMs()) {
                    throw new ApiException(400, "invalid_code", "invalid or expired applyedits code");
                }
                payload = entry.data();
            }
            String effActor = (actor == null || actor.isBlank()) ? payload.actor : actor.trim();
            return applyEditorPayload(effActor, payload);
        }
        throw new ApiException(400, "invalid_code", "invalid or expired applyedits code");
    }

    public EditorApplyResult applyEditorPayload(String actor, PortableWebCodec.EditorSavePayload payload)
            throws IOException {
        if (payload == null) {
            throw new ApiException(400, "invalid_apply_code", "editor payload is required");
        }
        String effActor = (actor == null || actor.isBlank()) ? "web-editor" : actor.trim();

        Set<String> delGroupSet = new LinkedHashSet<>();
        if (payload.deletedGroups != null) {
            for (String rawName : payload.deletedGroups) {
                if (rawName == null || rawName.isBlank()) {
                    continue;
                }
                String name = rawName.trim().toLowerCase(Locale.ROOT);
                if ("default".equals(name) || name.equals(config.defaultGroup())) {
                    throw new ApiException(400, "cannot_delete_default", "cannot delete the default group");
                }
                validateEntityName(name, "deleted group");
                delGroupSet.add(name);
            }
        }

        Set<String> delTrackSet = new LinkedHashSet<>();
        if (payload.deletedTracks != null) {
            for (String rawName : payload.deletedTracks) {
                if (rawName == null || rawName.isBlank()) {
                    continue;
                }
                String name = validateEntityName(rawName, "deleted track");
                delTrackSet.add(name);
            }
        }

        Set<UUID> delUserSet = new LinkedHashSet<>();
        if (payload.deletedUsers != null) {
            for (String rawId : payload.deletedUsers) {
                UUID id = tryParseUuid(rawId);
                if (id != null && !NIL_UUID.equals(id)) {
                    delUserSet.add(id);
                }
            }
        }

        List<GroupRecord> cleanGroups = new ArrayList<>();
        Set<String> upsertedGroupNames = new HashSet<>();
        if (payload.groups != null) {
            for (JsonLocalStorage.StoredGroup sg : payload.groups) {
                GroupRecord g = sanitizeEditorGroup(sg);
                if (!delGroupSet.contains(g.name())) {
                    cleanGroups.add(g);
                    upsertedGroupNames.add(g.name());
                }
            }
        }

        List<UserRecord> cleanUsers = new ArrayList<>();
        if (payload.users != null) {
            for (JsonLocalStorage.StoredUser su : payload.users) {
                UserRecord u = sanitizeEditorUser(su);
                if (!delUserSet.contains(u.uuid())) {
                    cleanUsers.add(u);
                }
            }
        }

        int groupsUpdated = 0;
        int groupsDeleted = 0;
        int tracksUpdated = 0;
        int tracksDeleted = 0;
        int usersUpdated = 0;
        int usersDeleted = 0;
        long rev;

        rw.writeLock().lock();
        try {
            Set<String> finalGroupSet = new HashSet<>(groups.keySet());
            finalGroupSet.removeAll(delGroupSet);
            finalGroupSet.addAll(upsertedGroupNames);

            List<TrackRecord> cleanTracks = new ArrayList<>();
            if (payload.tracks != null) {
                for (JsonLocalStorage.StoredTrack st : payload.tracks) {
                    TrackRecord t = sanitizeEditorTrack(st, finalGroupSet);
                    if (!delTrackSet.contains(t.name())) {
                        cleanTracks.add(t);
                    }
                }
            }

            Map<String, GroupRecord> nextGroups = new LinkedHashMap<>(groups);
            Map<String, TrackRecord> nextTracks = new LinkedHashMap<>(tracks);
            Map<UUID, UserRecord> nextUsers = new LinkedHashMap<>(users);
            LocalStorage.Batch batch = new LocalStorage.Batch();

            for (GroupRecord g : cleanGroups) {
                GroupRecord existing = nextGroups.get(g.name());
                if (existing != null && editorEqual(JsonLocalStorage.toStoredGroup(existing), JsonLocalStorage.toStoredGroup(g))) {
                    continue;
                }
                batch.saveGroup(g);
                nextGroups.put(g.name(), g);
                groupsUpdated++;
            }
            for (String delName : delGroupSet) {
                if (!nextGroups.containsKey(delName)) {
                    continue;
                }
                batch.deleteGroup(delName);
                nextGroups.remove(delName);
                groupsDeleted++;
            }

            for (TrackRecord t : cleanTracks) {
                TrackRecord existing = nextTracks.get(t.name());
                if (existing != null && editorEqual(JsonLocalStorage.toStoredTrack(existing), JsonLocalStorage.toStoredTrack(t))) {
                    continue;
                }
                batch.saveTrack(t);
                nextTracks.put(t.name(), t);
                tracksUpdated++;
            }
            for (String delName : delTrackSet) {
                if (!nextTracks.containsKey(delName)) {
                    continue;
                }
                batch.deleteTrack(delName);
                nextTracks.remove(delName);
                tracksDeleted++;
            }

            for (UserRecord u : cleanUsers) {
                UserRecord existing = nextUsers.get(u.uuid());
                if (existing != null && editorEqual(JsonLocalStorage.toStoredUser(existing), JsonLocalStorage.toStoredUser(u))) {
                    continue;
                }
                batch.saveUser(u);
                nextUsers.put(u.uuid(), u);
                usersUpdated++;
            }
            for (UUID delId : delUserSet) {
                if (!nextUsers.containsKey(delId)) {
                    continue;
                }
                batch.deleteUser(delId);
                nextUsers.remove(delId);
                usersDeleted++;
            }

            if (groupsDeleted > 0) {
                String fallbackPrimary = config.defaultGroup();
                for (String delName : delGroupSet) {
                    for (Map.Entry<String, GroupRecord> entry : new ArrayList<>(nextGroups.entrySet())) {
                        GroupRecord g = entry.getValue();
                        if (!hasParentRef(g.parents(), delName)) {
                            continue;
                        }
                        GroupRecord cleaned = new GroupRecord(
                                g.name(), g.displayName(), g.weight(),
                                removeParentRefs(g.parents(), delName),
                                g.nodes(), g.meta(), g.prefixes(), g.suffixes(), g.metaEntries());
                        batch.saveGroup(cleaned);
                        nextGroups.put(cleaned.name(), cleaned);
                    }
                    for (Map.Entry<String, TrackRecord> entry : new ArrayList<>(nextTracks.entrySet())) {
                        TrackRecord t = entry.getValue();
                        if (!hasTrackGroupRef(t.groups(), delName)) {
                            continue;
                        }
                        List<String> kept = new ArrayList<>(t.groups().size());
                        for (String gn : t.groups()) {
                            if (!gn.equalsIgnoreCase(delName)) {
                                kept.add(gn);
                            }
                        }
                        TrackRecord cleaned = new TrackRecord(t.name(), kept);
                        batch.saveTrack(cleaned);
                        nextTracks.put(cleaned.name(), cleaned);
                    }
                    for (Map.Entry<UUID, UserRecord> entry : new ArrayList<>(nextUsers.entrySet())) {
                        UserRecord u = entry.getValue();
                        boolean parentMatch = hasParentRef(u.parents(), delName);
                        boolean primaryMatch = u.primaryGroup().equalsIgnoreCase(delName);
                        if (!parentMatch && !primaryMatch) {
                            continue;
                        }
                        UserRecord cleaned = new UserRecord(
                                u.uuid(), u.username(),
                                primaryMatch ? fallbackPrimary : u.primaryGroup(),
                                parentMatch ? removeParentRefs(u.parents(), delName) : u.parents(),
                                u.nodes(), u.meta(), u.prefixes(), u.suffixes(), u.metaEntries());
                        batch.saveUser(cleaned);
                        nextUsers.put(cleaned.uuid(), cleaned);
                    }
                }
            }

            validateNoInheritanceCycles(nextGroups);

            int totalChanges = groupsUpdated + groupsDeleted + tracksUpdated + tracksDeleted + usersUpdated + usersDeleted;
            if (totalChanges == 0) {
                return new EditorApplyResult(true, revision.get(), 0, 0, 0, 0, 0, 0);
            }
            storage.applyBatch(batch);
            groups.clear();
            groups.putAll(nextGroups);
            tracks.clear();
            tracks.putAll(nextTracks);
            users.clear();
            users.putAll(nextUsers);
            rebuildNameToUuidLocked();

            rev = revision.incrementAndGet();
            logActionLocked(effActor, "general", "web-editor", String.format(
                    "Applied web edits (%d groups updated, %d groups deleted, %d tracks updated, %d tracks deleted, %d users updated, %d users deleted)",
                    groupsUpdated, groupsDeleted, tracksUpdated, tracksDeleted, usersUpdated, usersDeleted));
        } finally {
            rw.writeLock().unlock();
        }
        notifyEvent(new ChangeEvent(rev, "reload", "", "", "", "", effActor, nowEpoch()));
        return new EditorApplyResult(
                true, rev, groupsUpdated, groupsDeleted, tracksUpdated, tracksDeleted, usersUpdated, usersDeleted);
    }

    public TreeSessionResult createTreeSession(
            String root, String actor, String commandAlias, List<String> extraPermissions) throws IOException {
        return createTreeSession(root, actor, commandAlias, extraPermissions, null, null);
    }

    public TreeSessionResult createTreeSession(
            String root,
            String actor,
            String commandAlias,
            List<String> extraPermissions,
            String targetPlayer,
            Map<String, String> contexts) throws IOException {
        long nowMs = System.currentTimeMillis();
        long expiresAt = nowMs + WEB_SESSION_TTL_MS;
        String token = randomBase64Token(16);
        String normalizedRoot = root == null ? "." : root.trim();
        while (normalizedRoot.startsWith(".")) {
            normalizedRoot = normalizedRoot.substring(1);
        }
        if (normalizedRoot.isEmpty()) {
            normalizedRoot = ".";
        }

        UserRecord targetUser = null;
        String targetUsername = null;
        String targetUuid = null;
        if (targetPlayer != null && !targetPlayer.isBlank()) {
            String cleanTarget = targetPlayer.trim();
            Optional<UserRecord> found;
            try {
                UUID parsed = UUID.fromString(cleanTarget);
                rw.readLock().lock();
                try {
                    found = Optional.ofNullable(users.get(parsed));
                } finally {
                    rw.readLock().unlock();
                }
            } catch (IllegalArgumentException ignored) {
                found = resolveUserByName(cleanTarget);
            }
            if (found.isEmpty()) {
                throw new ApiException(404, "user_not_found", "user \"" + cleanTarget + "\" not found");
            }
            targetUser = found.get();
            targetUuid = targetUser.uuid().toString();
            targetUsername = targetUser.username().isEmpty() ? targetUuid : targetUser.username();
        }

        TreeSet<String> allPerms = new TreeSet<>(DEFAULT_KNOWN_PERMISSIONS);
        Map<String, GroupRecord> groupsSnap;
        rw.readLock().lock();
        try {
            groupsSnap = new HashMap<>(groups);
            for (GroupRecord g : groups.values()) {
                for (Node n : g.nodes()) {
                    if (!n.key().isEmpty()) {
                        allPerms.add(n.key());
                    }
                }
            }
            for (UserRecord u : users.values()) {
                for (Node n : u.nodes()) {
                    if (!n.key().isEmpty()) {
                        allPerms.add(n.key());
                    }
                }
            }
        } finally {
            rw.readLock().unlock();
        }
        List<String> runtimePerms;
        synchronized (webStateLock) {
            runtimePerms = webRuntimePermissions;
        }
        BackendCatalogSnapshot catalog = backendCatalogSnapshot();
        addBoundedPerms(allPerms, runtimePerms);
        addBoundedPerms(allPerms, extraPermissions);
        addBoundedPerms(allPerms, catalog.permissions());

        List<String> filtered = new ArrayList<>();
        String prefixLower = normalizedRoot.toLowerCase(Locale.ROOT);
        while (prefixLower.endsWith(".")) {
            prefixLower = prefixLower.substring(0, prefixLower.length() - 1);
        }
        for (String p : allPerms) {
            if (".".equals(normalizedRoot) || prefixLower.isEmpty()) {
                filtered.add(p);
            } else {
                String pl = p.toLowerCase(Locale.ROOT);
                if (pl.equals(prefixLower) || pl.startsWith(prefixLower + ".")) {
                    filtered.add(p);
                }
            }
            if (filtered.size() >= MAX_KNOWN_PERMISSIONS) {
                break;
            }
        }

        Map<String, String> evalResults = null;
        if (targetUser != null) {
            Map<String, String> effCtx = contexts == null ? Map.of() : contexts;
            long nowSec = nowEpoch();
            evalResults = new LinkedHashMap<>(filtered.size());
            for (String p : filtered) {
                LocalPermissionEngine.EngineCheckResult res = engine.evaluateAt(targetUser, groupsSnap, p, effCtx, nowSec);
                evalResults.put(p, res.result().wireName());
            }
        }

        PortableWebCodec.TreeSessionMetadata meta = new PortableWebCodec.TreeSessionMetadata();
        meta.uploadedBy = (actor == null || actor.isBlank()) ? "Console" : actor.trim();
        meta.commandAlias = (commandAlias == null || commandAlias.isBlank()) ? "sp" : commandAlias.trim();
        meta.time = nowMs;
        meta.root = normalizedRoot;
        meta.count = filtered.size();
        meta.expiresAt = expiresAt;
        meta.targetUsername = targetUsername;
        meta.targetUuid = targetUuid;

        PortableWebCodec.TreeSessionData session = new PortableWebCodec.TreeSessionData();
        session.token = token;
        session.metadata = meta;
        session.permissions = filtered;
        session.results = evalResults;

        if (webLiveSave) {
            synchronized (webStateLock) {
                pruneSessionMapLocked(treeSessions, nowMs, MAX_WEB_SESSIONS);
                treeSessions.put(token, new SessionEntry<>(nowMs, expiresAt, session));
            }
            String url = PortableWebCodec.joinWebPath(effectiveWebBaseUrl(), "/tree?session=" + token);
            return new TreeSessionResult(token, url, expiresAt, filtered.size());
        }

        Optional<String> pasteUrl = tryUploadPasteUrl("tree", PasteE2E.PURPOSE_TREE_SESSION, session);
        if (pasteUrl.isPresent()) {
            return new TreeSessionResult(token, pasteUrl.get(), expiresAt, filtered.size());
        }

        String code = encodePortableOrThrow(session, "Tree");
        String url = PortableWebCodec.joinWebPath(effectiveWebBaseUrl(), "/tree#data=" + code);
        return new TreeSessionResult(token, url, expiresAt, filtered.size());
    }

    public Optional<PortableWebCodec.TreeSessionData> getTreeSession(String token) {
        return getSessionEntry(treeSessions, token);
    }

    // -------------------------------------------------------------------------
    // Export / Import (StonyPerms native bundle + LuckPerms auto-import)
    // -------------------------------------------------------------------------

    private static final class NativeExportBundle {
        int schemaVersion;
        long exportedAt;
        String exportedBy;
        List<JsonLocalStorage.StoredGroup> groups;
        List<JsonLocalStorage.StoredTrack> tracks;
        List<JsonLocalStorage.StoredUser> users;
    }

    private record ResolvedExportPath(Path path, boolean gzip) {
    }

    private Path exportsDir() {
        return config.storageDir().resolve("exports");
    }

    private ResolvedExportPath resolveSafeExportPath(String rawName, boolean forWrite)
            throws ApiException, IOException {
        String clean = rawName == null ? "" : rawName.trim();
        if (clean.isEmpty() || clean.contains("..") || clean.contains("/") || clean.contains("\\")
                || clean.indexOf('\0') >= 0 || hasControlChars(clean)) {
            throw new ApiException(400, "invalid_request",
                    "filename must be a simple name without path separators or '..'");
        }
        Path dir = exportsDir();
        Path realDir;
        if (forWrite) {
            Files.createDirectories(dir);
            realDir = dir.toRealPath();
        } else {
            if (!Files.isDirectory(dir)) {
                throw new ApiException(404, "not_found", "export file \"" + clean + "\" not found in " + dir);
            }
            realDir = dir.toRealPath();
        }
        String lower = clean.toLowerCase(Locale.ROOT);
        if (forWrite) {
            boolean gz = lower.endsWith(".gz");
            if (!gz && !lower.endsWith(".json")) {
                clean = clean + ".json";
            }
            Path candidate = realDir.resolve(clean).normalize();
            if (!realDir.equals(candidate.getParent())) {
                throw new ApiException(400, "invalid_request", "filename escapes the exports directory");
            }
            if (Files.isSymbolicLink(candidate)) {
                throw new ApiException(400, "invalid_request", "symlinks are not permitted in the exports directory");
            }
            if (Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) {
                Path real;
                try {
                    real = candidate.toRealPath(LinkOption.NOFOLLOW_LINKS);
                } catch (IOException error) {
                    throw new ApiException(400, "invalid_request", "export path is invalid or unreadable");
                }
                if (!real.startsWith(realDir)) {
                    throw new ApiException(400, "invalid_request", "export path escapes the exports directory");
                }
            }
            return new ResolvedExportPath(candidate, gz);
        }
        List<String> candidates = new ArrayList<>();
        candidates.add(clean);
        if (!lower.endsWith(".json") && !lower.endsWith(".json.gz")) {
            candidates.add(clean + ".json");
            candidates.add(clean + ".json.gz");
        }
        for (String cand : candidates) {
            Path p = realDir.resolve(cand).normalize();
            if (!realDir.equals(p.getParent())) {
                continue;
            }
            if (Files.isSymbolicLink(p)) {
                throw new ApiException(400, "invalid_request", "symlinks are not permitted in the exports directory");
            }
            if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
                Path real;
                try {
                    real = p.toRealPath(LinkOption.NOFOLLOW_LINKS);
                } catch (IOException error) {
                    throw new ApiException(400, "invalid_request", "export path is invalid or unreadable");
                }
                if (!real.startsWith(realDir)) {
                    throw new ApiException(400, "invalid_request", "export path escapes the exports directory");
                }
                return new ResolvedExportPath(real, cand.toLowerCase(Locale.ROOT).endsWith(".gz"));
            }
        }
        throw new ApiException(404, "not_found", "export file \"" + clean + "\" not found in " + dir);
    }

    public ExportResult exportToFile(String filename, String actor) throws IOException {
        String effActor = (actor == null || actor.isBlank()) ? "Console" : actor.trim();
        NativeExportBundle bundle = new NativeExportBundle();
        bundle.schemaVersion = SCHEMA_VERSION;
        bundle.exportedAt = nowEpoch();
        bundle.exportedBy = effActor;

        rw.readLock().lock();
        try {
            bundle.groups = groups.values().stream()
                    .sorted(Comparator.comparing(GroupRecord::name))
                    .map(JsonLocalStorage::toStoredGroup)
                    .toList();
            bundle.tracks = tracks.values().stream()
                    .sorted(Comparator.comparing(TrackRecord::name))
                    .map(JsonLocalStorage::toStoredTrack)
                    .toList();
            bundle.users = users.values().stream()
                    .sorted(Comparator.comparing(u -> u.uuid().toString()))
                    .map(JsonLocalStorage::toStoredUser)
                    .toList();
        } finally {
            rw.readLock().unlock();
        }

        ResolvedExportPath resolved = resolveSafeExportPath(filename, true);
        Files.createDirectories(resolved.path().getParent());
        byte[] rawJson = JsonLocalStorage.PRETTY_GSON.toJson(bundle).getBytes(StandardCharsets.UTF_8);
        byte[] payload;
        if (resolved.gzip()) {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            try (GZIPOutputStream gz = new GZIPOutputStream(baos)) {
                gz.write(rawJson);
            }
            payload = baos.toByteArray();
        } else {
            payload = rawJson;
        }
        Path tmp = resolved.path().resolveSibling(resolved.path().getFileName() + ".tmp");
        Files.write(tmp, payload);
        try {
            Files.move(tmp, resolved.path(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException ignored) {
            Files.move(tmp, resolved.path(), StandardCopyOption.REPLACE_EXISTING);
        }

        String fileLabel = resolved.path().getFileName().toString();
        rw.writeLock().lock();
        try {
            logActionLocked(effActor, "general", fileLabel,
                    String.format("Exported %d groups, %d tracks, %d users",
                            bundle.groups.size(), bundle.tracks.size(), bundle.users.size()));
        } finally {
            rw.writeLock().unlock();
        }
        return new ExportResult(fileLabel, bundle.groups.size(), bundle.tracks.size(), bundle.users.size());
    }

    public ImportResult importFromFile(String filename, String forcedFormat, boolean replace, String actor) throws IOException {
        String effActor = (actor == null || actor.isBlank()) ? "Console" : actor.trim();
        ResolvedExportPath resolved = resolveSafeExportPath(filename, false);
        byte[] data;
        try (InputStream rawIn = Files.newInputStream(resolved.path())) {
            if (resolved.gzip()) {
                try (GZIPInputStream gz = new GZIPInputStream(rawIn)) {
                    data = readBoundedImportStream(gz, MAX_IMPORT_BYTES);
                }
            } else {
                data = readBoundedImportStream(rawIn, MAX_IMPORT_BYTES);
            }
        }

        String format = "stonyperms";
        List<GroupRecord> importGroups;
        List<TrackRecord> importTracks;
        List<UserRecord> importUsers;

        boolean useLuckPerms = "luckperms".equalsIgnoreCase(forcedFormat)
                || ((forcedFormat == null || forcedFormat.isBlank()) && LuckPermsImporter.isLuckPermsExport(data));
        if (useLuckPerms) {
            LuckPermsImporter.ExportBundle converted = LuckPermsImporter.convert(data, config.defaultGroup());
            format = "luckperms";
            importGroups = converted.groups();
            importTracks = converted.tracks();
            importUsers = converted.users();
        } else {
            NativeExportBundle parsed;
            try {
                parsed = JsonLocalStorage.COMPACT_GSON.fromJson(
                        new String(data, StandardCharsets.UTF_8), NativeExportBundle.class);
            } catch (RuntimeException error) {
                throw new ApiException(400, "invalid_bundle", "invalid export file JSON: " + error.getMessage());
            }
            if (parsed == null) {
                throw new ApiException(400, "invalid_bundle", "export file is empty");
            }
            if (parsed.schemaVersion != SCHEMA_VERSION) {
                throw new ApiException(400, "invalid_bundle",
                        "unsupported export schemaVersion " + parsed.schemaVersion
                                + " (this adapter reads " + SCHEMA_VERSION + ")");
            }
            importGroups = new ArrayList<>();
            if (parsed.groups != null) {
                for (JsonLocalStorage.StoredGroup sg : parsed.groups) {
                    if (sg != null && sg.name != null && !sg.name.isBlank()) {
                        importGroups.add(sanitizeEditorGroup(sg));
                    }
                }
            }
            importTracks = new ArrayList<>();
            if (parsed.tracks != null) {
                for (JsonLocalStorage.StoredTrack st : parsed.tracks) {
                    if (st != null && st.name != null && !st.name.isBlank()) {
                        importTracks.add(JsonLocalStorage.fromStoredTrack(st));
                    }
                }
            }
            importUsers = new ArrayList<>();
            if (parsed.users != null) {
                for (JsonLocalStorage.StoredUser su : parsed.users) {
                    if (su != null && su.uuid != null && !su.uuid.isBlank()) {
                        UserRecord sanitized = sanitizeEditorUser(su);
                        if (!NIL_UUID.equals(sanitized.uuid())) {
                            importUsers.add(sanitized);
                        }
                    }
                }
            }
        }

        List<GroupRecord> sanitizedGroups = new ArrayList<>(importGroups.size());
        for (GroupRecord g : importGroups) {
            sanitizedGroups.add(sanitizeEditorGroup(JsonLocalStorage.toStoredGroup(g)));
        }
        List<UserRecord> sanitizedUsers = new ArrayList<>(importUsers.size());
        for (UserRecord u : importUsers) {
            if (u.uuid() == null || NIL_UUID.equals(u.uuid())) continue;
            sanitizedUsers.add(sanitizeEditorUser(JsonLocalStorage.toStoredUser(u)));
        }

        int importedGroups = 0;
        int importedTracks = 0;
        int importedUsers = 0;
        long rev;
        String fileLabel = resolved.path().getFileName().toString();
        String configuredDefault = config.defaultGroup();

        rw.writeLock().lock();
        try {
            Map<String, GroupRecord> nextGroups = new LinkedHashMap<>(groups);
            Map<String, TrackRecord> nextTracks = new LinkedHashMap<>(tracks);
            Map<UUID, UserRecord> nextUsers = new LinkedHashMap<>(users);
            LocalStorage.Batch batch = new LocalStorage.Batch();

            if (replace) {
                Set<String> keepGroups = new HashSet<>();
                keepGroups.add(configuredDefault);
                for (GroupRecord g : sanitizedGroups) {
                    keepGroups.add(g.name());
                }
                for (String existing : new ArrayList<>(nextGroups.keySet())) {
                    if (!keepGroups.contains(existing)) {
                        batch.deleteGroup(existing);
                        nextGroups.remove(existing);
                    }
                }

                Set<String> keepTracks = new HashSet<>();
                for (TrackRecord t : importTracks) {
                    keepTracks.add(t.name().trim().toLowerCase(Locale.ROOT));
                }
                for (String existing : new ArrayList<>(nextTracks.keySet())) {
                    if (!keepTracks.contains(existing)) {
                        batch.deleteTrack(existing);
                        nextTracks.remove(existing);
                    }
                }

                Set<UUID> keepUsers = new HashSet<>();
                for (UserRecord u : sanitizedUsers) {
                    keepUsers.add(u.uuid());
                }
                for (UUID existing : new ArrayList<>(nextUsers.keySet())) {
                    if (!keepUsers.contains(existing)) {
                        batch.deleteUser(existing);
                        nextUsers.remove(existing);
                    }
                }
            }

            for (GroupRecord g : sanitizedGroups) {
                batch.saveGroup(g);
                nextGroups.put(g.name(), g);
                importedGroups++;
            }
            if (!nextGroups.containsKey(configuredDefault)) {
                GroupRecord def = new GroupRecord(configuredDefault, "", 0, List.of(), List.of(), Map.of(), List.of(), List.of(), List.of());
                batch.saveGroup(def);
                nextGroups.put(configuredDefault, def);
            }

            Set<String> validGroupSet = new HashSet<>(nextGroups.keySet());
            for (TrackRecord t : importTracks) {
                TrackRecord normalized = sanitizeEditorTrack(JsonLocalStorage.toStoredTrack(t), validGroupSet);
                batch.saveTrack(normalized);
                nextTracks.put(normalized.name(), normalized);
                importedTracks++;
            }

            for (UserRecord u : sanitizedUsers) {
                batch.saveUser(u);
                nextUsers.put(u.uuid(), u);
                importedUsers++;
            }

            validateNoInheritanceCycles(nextGroups);
            storage.applyBatch(batch);

            groups.clear();
            groups.putAll(nextGroups);
            tracks.clear();
            tracks.putAll(nextTracks);
            users.clear();
            users.putAll(nextUsers);
            rebuildNameToUuidLocked();

            rev = revision.incrementAndGet();
            logActionLocked(effActor, "general", fileLabel,
                    String.format("Imported %d groups, %d tracks, %d users (format=%s, replace=%s)",
                            importedGroups, importedTracks, importedUsers, format, replace));
        } finally {
            rw.writeLock().unlock();
        }

        notifyEvent(new ChangeEvent(rev, "reload", "", "", "", "", effActor, nowEpoch()));
        return new ImportResult(fileLabel, format, importedGroups, importedTracks, importedUsers, replace, rev);
    }

    public VerboseSessionResult createVerboseSession(String actor, String commandAlias) throws IOException {
        LocalPermissionEngine.VerboseRecording rec = engine.snapshotVerboseRecording();
        return createVerboseSessionFromRecording(rec, actor, commandAlias);
    }

    public VerboseSessionResult createVerboseSessionStoppingRecording(String actor, String commandAlias) throws IOException {
        LocalPermissionEngine.VerboseRecording rec = engine.stopVerboseRecording();
        return createVerboseSessionFromRecording(rec, actor, commandAlias);
    }

    private VerboseSessionResult createVerboseSessionFromRecording(
            LocalPermissionEngine.VerboseRecording rec, String actor, String commandAlias) throws IOException {
        long nowMs = System.currentTimeMillis();
        long expiresAt = nowMs + WEB_SESSION_TTL_MS;
        String token = randomBase64Token(16);

        String effActor = (actor == null || actor.isBlank()) ? rec.actor() : actor.trim();
        if (effActor == null || effActor.isBlank()) {
            effActor = "Console";
        }
        String alias = (commandAlias == null || commandAlias.isBlank()) ? "sp" : commandAlias.trim();
        String filterDesc = "any";
        if (!rec.targetFilter().isEmpty() && !rec.queryFilter().isEmpty()) {
            filterDesc = rec.targetFilter() + " " + rec.queryFilter();
        } else if (!rec.queryFilter().isEmpty()) {
            filterDesc = rec.queryFilter();
        } else if (!rec.targetFilter().isEmpty()) {
            filterDesc = rec.targetFilter();
        }

        long startMs = rec.startTime() == 0 ? nowMs : rec.startTime();
        long endMs = Math.max(startMs, rec.endTime());

        PortableWebCodec.VerboseSessionMetadata meta = new PortableWebCodec.VerboseSessionMetadata();
        meta.uploadedBy = effActor;
        meta.commandAlias = alias;
        meta.startTime = startMs;
        meta.endTime = endMs;
        meta.durationMs = endMs - startMs;
        meta.totalCount = rec.totalCount();
        meta.shownCount = rec.entries().size();
        meta.filter = filterDesc;
        meta.truncated = rec.truncated();
        meta.expiresAt = expiresAt;

        PortableWebCodec.VerboseSessionData session = new PortableWebCodec.VerboseSessionData();
        session.token = token;
        session.metadata = meta;
        session.entries = rec.entries();

        if (webLiveSave) {
            synchronized (webStateLock) {
                pruneSessionMapLocked(verboseSessions, nowMs, MAX_WEB_SESSIONS);
                verboseSessions.put(token, new SessionEntry<>(nowMs, expiresAt, session));
            }
            String url = PortableWebCodec.joinWebPath(effectiveWebBaseUrl(), "/verbose?session=" + token);
            return new VerboseSessionResult(token, url, expiresAt, rec.entries().size());
        }

        Optional<String> pasteUrl = tryUploadPasteUrl("verbose", PasteE2E.PURPOSE_VERBOSE_SESSION, session);
        if (pasteUrl.isPresent()) {
            return new VerboseSessionResult(token, pasteUrl.get(), expiresAt, rec.entries().size());
        }

        String code = encodePortableOrThrow(session, "Verbose");
        String url = PortableWebCodec.joinWebPath(effectiveWebBaseUrl(), "/verbose#data=" + code);
        return new VerboseSessionResult(token, url, expiresAt, rec.entries().size());
    }

    private String encodePortableOrThrow(Object payload, String sessionLabel) throws IOException {
        byte[] jsonBytes = JsonLocalStorage.COMPACT_GSON.toJson(payload).getBytes(StandardCharsets.UTF_8);
        if (jsonBytes.length > PortableWebCodec.MAX_PORTABLE_CODE_BYTES) {
            String relayHint = (config.webPasteUrl() == null || config.webPasteUrl().isEmpty())
                    ? "web_paste_url is disabled"
                    : "the paste relay at " + config.webPasteUrl() + " is unavailable";
            throw new ApiException(
                    413,
                    "portable_payload_too_large",
                    sessionLabel + " snapshot is " + jsonBytes.length + " bytes, which exceeds the "
                            + PortableWebCodec.MAX_PORTABLE_CODE_BYTES + " byte offline URL limit because "
                            + relayHint + ". Check web_paste_url, narrow the output with a filter, "
                            + "or enable a Gate/Velocity hub for live-save web sessions.");
        }
        return PortableWebCodec.encodeObject(payload);
    }

    private Optional<String> tryUploadPasteUrl(String route, byte purpose, Object payload) {
        String pasteUrl = config.webPasteUrl();
        if (pasteUrl == null || pasteUrl.isEmpty()) {
            return Optional.empty();
        }
        try {
            byte[] jsonBytes = JsonLocalStorage.COMPACT_GSON.toJson(payload).getBytes(StandardCharsets.UTF_8);
            PasteRelayClient.UploadedPaste uploaded = pasteRelay.upload(pasteUrl, purpose, jsonBytes);
            return Optional.of(PasteE2E.buildBrowserUrl(
                    effectiveWebBaseUrl(), route, uploaded.id(), uploaded.keyBase64Url(), pasteUrl));
        } catch (Exception error) {
            LOG.warning("Failed to upload encrypted SP1E paste for /" + route + " to " + pasteUrl
                    + " (" + error.getClass().getSimpleName() + ": " + error.getMessage()
                    + "); falling back to inline #data= link.");
            return Optional.empty();
        }
    }

    public Optional<PortableWebCodec.VerboseSessionData> getVerboseSession(String token) {
        return getSessionEntry(verboseSessions, token);
    }

    private <T> Optional<T> getSessionEntry(Map<String, SessionEntry<T>> map, String token) {
        String clean = token == null ? "" : token.trim();
        if (clean.isEmpty()) {
            return Optional.empty();
        }
        long nowMs = System.currentTimeMillis();
        synchronized (webStateLock) {
            SessionEntry<T> entry = map.get(clean);
            if (entry == null) {
                return Optional.empty();
            }
            if (nowMs > entry.expiresAtMs()) {
                map.remove(clean);
                return Optional.empty();
            }
            return Optional.of(entry.data());
        }
    }

    private static <T> void pruneSessionMapLocked(Map<String, SessionEntry<T>> map, long nowMs, int maxEntries) {
        map.entrySet().removeIf(e -> nowMs > e.getValue().expiresAtMs());
        while (map.size() >= maxEntries) {
            String oldestKey = null;
            long oldestCreated = Long.MAX_VALUE;
            for (Map.Entry<String, SessionEntry<T>> e : map.entrySet()) {
                if (e.getValue().createdAtMs() < oldestCreated) {
                    oldestCreated = e.getValue().createdAtMs();
                    oldestKey = e.getKey();
                }
            }
            if (oldestKey == null) {
                break;
            }
            map.remove(oldestKey);
        }
    }

    private static void addBoundedPerms(TreeSet<String> target, List<String> extras) {
        if (extras == null) {
            return;
        }
        for (String p : extras) {
            if (p != null) {
                String t = p.trim();
                if (!t.isEmpty() && t.length() <= MAX_EDITOR_PERM_LEN && !hasControlChars(t)) {
                    target.add(t);
                }
            }
        }
    }

    private static void collectContextsFromEntities(
            Map<String, TreeSet<String>> out,
            List<GroupRecord> groups,
            List<UserRecord> users,
            List<String> runtimeServers,
            Map<String, List<String>> extraContexts,
            Map<String, List<String>> catalogContexts) {
        if (runtimeServers != null) {
            for (String s : runtimeServers) {
                addContextSuggestion(out, "server", s);
            }
        }
        for (GroupRecord g : groups) {
            for (Node n : g.nodes()) addContextMapSuggestions(out, n.contexts());
            for (ParentEntry p : g.parents()) addContextMapSuggestions(out, p.contexts());
            for (PriorityMeta pm : g.prefixes()) addContextMapSuggestions(out, pm.contexts());
            for (PriorityMeta pm : g.suffixes()) addContextMapSuggestions(out, pm.contexts());
            for (MetaEntry me : g.metaEntries()) addContextMapSuggestions(out, me.contexts());
        }
        for (UserRecord u : users) {
            for (Node n : u.nodes()) addContextMapSuggestions(out, n.contexts());
            for (ParentEntry p : u.parents()) addContextMapSuggestions(out, p.contexts());
            for (PriorityMeta pm : u.prefixes()) addContextMapSuggestions(out, pm.contexts());
            for (PriorityMeta pm : u.suffixes()) addContextMapSuggestions(out, pm.contexts());
            for (MetaEntry me : u.metaEntries()) addContextMapSuggestions(out, me.contexts());
        }
        addContextListMapSuggestions(out, extraContexts);
        addContextListMapSuggestions(out, catalogContexts);
    }

    private static void addContextMapSuggestions(Map<String, TreeSet<String>> out, Map<String, String> ctx) {
        if (ctx == null) return;
        for (Map.Entry<String, String> e : ctx.entrySet()) {
            addContextSuggestion(out, e.getKey(), e.getValue());
        }
    }

    private static void addContextListMapSuggestions(Map<String, TreeSet<String>> out, Map<String, List<String>> ctx) {
        if (ctx == null) return;
        for (Map.Entry<String, List<String>> e : ctx.entrySet()) {
            if (e.getValue() != null) {
                for (String v : e.getValue()) {
                    addContextSuggestion(out, e.getKey(), v);
                }
            }
        }
    }

    private static void addContextSuggestion(Map<String, TreeSet<String>> out, String rawKey, String rawVal) {
        if (rawKey == null || rawVal == null) return;
        String k = rawKey.trim().toLowerCase(Locale.ROOT);
        String v = rawVal.trim();
        if (k.isEmpty() || v.isEmpty() || !EDITOR_CTX_KEY_PATTERN.matcher(k).matches()
                || v.length() > MAX_EDITOR_TEXT_LEN || hasControlChars(v)) {
            return;
        }
        out.computeIfAbsent(k, ignored -> new TreeSet<>()).add(v);
    }

    // -------------------------------------------------------------------------
    // Static Temporary Modifier & Mutation Primitives (shared with conformance tests)
    // -------------------------------------------------------------------------

    public static long resolveExpiryWithModifier(
            long existingExpiry, long newExpiry, boolean isExpired, String mod, long nowEpochSeconds)
            throws ApiException {
        String cleanMod = normalizeModifier(mod);
        if (existingExpiry <= 0) {
            if ("deny".equals(cleanMod)) {
                throw new ApiException(409, "temp_entry_exists", "matching temporary entry already exists");
            }
            return 0L;
        }
        return switch (cleanMod) {
            case "deny" -> {
                if (!isExpired) {
                    throw new ApiException(409, "temp_entry_exists", "matching temporary entry already exists");
                }
                yield newExpiry;
            }
            case "accumulate" -> {
                if (isExpired || existingExpiry <= nowEpochSeconds) {
                    yield newExpiry;
                }
                if (newExpiry <= nowEpochSeconds) {
                    yield existingExpiry;
                }
                long addedSeconds = newExpiry - nowEpochSeconds;
                yield existingExpiry + addedSeconds;
            }
            default -> (!isExpired && newExpiry > 0 && existingExpiry > newExpiry) ? existingExpiry : newExpiry;
        };
    }

    public static List<Node> addNodeWithModifier(
            List<Node> existingList, Node rawNode, String mod, long nowEpochSeconds) throws ApiException {
        Map<String, String> normCtx = MetaEntry.normalizeContexts(rawNode.contexts());
        Node node = new Node(rawNode.key(), rawNode.value(), normCtx, rawNode.expiry(),
                rawNode.source(), rawNode.weight(), rawNode.user());
        List<Node> list = new ArrayList<>(existingList);
        if (node.expiry() <= 0) {
            for (int i = 0; i < list.size(); i++) {
                Node existing = list.get(i);
                if (existing.key().equals(node.key()) && MetaEntry.sameContexts(existing.contexts(), node.contexts())) {
                    list.set(i, node);
                    return list;
                }
            }
            list.add(node);
            return list;
        }
        String cleanMod = normalizeModifier(mod);
        for (int i = 0; i < list.size(); i++) {
            Node existing = list.get(i);
            if (existing.key().equals(node.key()) && MetaEntry.sameContexts(existing.contexts(), node.contexts())) {
                boolean expired = existing.isExpired(nowEpochSeconds);
                if (existing.expiry() <= 0 && !expired && "deny".equals(cleanMod)) {
                    throw new ApiException(409, "temp_entry_exists", "matching temporary entry already exists");
                }
                long exp = resolveExpiryWithModifier(existing.expiry(), node.expiry(), expired, cleanMod, nowEpochSeconds);
                list.set(i, new Node(node.key(), node.value(), normCtx, exp, node.source(), node.weight(), node.user()));
                return list;
            }
        }
        list.add(node);
        return list;
    }

    private static List<ParentEntry> baseParentsForMode(
            List<ParentEntry> existingParents, ParentMode effectiveMode, Map<String, String> cleanCtx) {
        if (effectiveMode != ParentMode.SET) {
            return existingParents;
        }
        if (cleanCtx == null || cleanCtx.isEmpty()) {
            return new ArrayList<>();
        }
        List<ParentEntry> kept = new ArrayList<>();
        for (ParentEntry existing : existingParents) {
            if (!MetaEntry.sameContexts(existing.contexts(), cleanCtx)) {
                kept.add(existing);
            }
        }
        return kept;
    }

    public static List<ParentEntry> addParentWithModifier(
            List<ParentEntry> existingList, ParentEntry rawInh, String mod, long nowEpochSeconds) throws ApiException {
        Map<String, String> normCtx = MetaEntry.normalizeContexts(rawInh.contexts());
        ParentEntry inh = new ParentEntry(rawInh.group(), rawInh.expiry(), normCtx);
        List<ParentEntry> list = new ArrayList<>(existingList);
        if (inh.expiry() <= 0) {
            for (int i = 0; i < list.size(); i++) {
                ParentEntry existing = list.get(i);
                if (existing.group().equals(inh.group()) && MetaEntry.sameContexts(existing.contexts(), inh.contexts())) {
                    list.set(i, inh);
                    return list;
                }
            }
            list.add(inh);
            return list;
        }
        String cleanMod = normalizeModifier(mod);
        for (int i = 0; i < list.size(); i++) {
            ParentEntry existing = list.get(i);
            if (existing.group().equals(inh.group()) && MetaEntry.sameContexts(existing.contexts(), inh.contexts())) {
                boolean expired = existing.isExpired(nowEpochSeconds);
                if (existing.expiry() <= 0 && !expired && "deny".equals(cleanMod)) {
                    throw new ApiException(409, "temp_entry_exists", "matching temporary entry already exists");
                }
                long exp = resolveExpiryWithModifier(existing.expiry(), inh.expiry(), expired, cleanMod, nowEpochSeconds);
                list.set(i, new ParentEntry(inh.group(), exp, normCtx));
                return list;
            }
        }
        list.add(inh);
        return list;
    }

    public static List<PriorityMeta> addAffixWithModifierList(
            List<PriorityMeta> existingList, PriorityMeta rawPm, String mod, long nowEpochSeconds) throws ApiException {
        Map<String, String> normCtx = MetaEntry.normalizeContexts(rawPm.contexts());
        PriorityMeta pm = new PriorityMeta(rawPm.priority(), rawPm.value(), rawPm.expiry(), normCtx);
        List<PriorityMeta> list = new ArrayList<>(existingList);
        String cleanMod = normalizeModifier(mod);
        for (int i = 0; i < list.size(); i++) {
            PriorityMeta existing = list.get(i);
            if (existing.priority() == pm.priority() && MetaEntry.sameContexts(existing.contexts(), pm.contexts())) {
                if (pm.expiry() <= 0) {
                    list.set(i, pm);
                    return list;
                }
                boolean expired = existing.isExpired(nowEpochSeconds);
                if (existing.expiry() <= 0 && !expired && "deny".equals(cleanMod)) {
                    throw new ApiException(409, "temp_entry_exists", "matching temporary entry already exists");
                }
                long exp = resolveExpiryWithModifier(existing.expiry(), pm.expiry(), expired, cleanMod, nowEpochSeconds);
                list.set(i, new PriorityMeta(pm.priority(), pm.value(), exp, normCtx));
                return list;
            }
        }
        list.add(pm);
        return list;
    }

    public static MetaMutationResult setMetaEntryList(
            Map<String, String> rawMeta,
            List<MetaEntry> rawEntries,
            MetaEntry rawEntry,
            String mod,
            long nowEpochSeconds) throws ApiException {
        Map<String, String> meta = new LinkedHashMap<>(rawMeta == null ? Map.of() : rawMeta);
        List<MetaEntry> entries = new ArrayList<>(rawEntries == null ? List.of() : rawEntries);
        Map<String, String> normCtx = MetaEntry.normalizeContexts(rawEntry.contexts());
        MetaEntry entry = new MetaEntry(rawEntry.key(), rawEntry.value(), rawEntry.priority(), rawEntry.expiry(), normCtx);
        String entryKey = entry.key();
        String cleanMod = normalizeModifier(mod);

        if (entry.expiry() <= 0 && entry.contexts().isEmpty()) {
            meta.keySet().removeIf(k -> k.equalsIgnoreCase(entryKey));
            meta.put(entryKey, entry.value());
            List<MetaEntry> deduped = new ArrayList<>(entries.size() + 1);
            boolean replaced = false;
            for (MetaEntry existing : entries) {
                if (existing.key().equalsIgnoreCase(entryKey) && existing.contexts().isEmpty()) {
                    if (!replaced) {
                        deduped.add(entry);
                        replaced = true;
                    }
                    continue;
                }
                deduped.add(existing);
            }
            if (!replaced) {
                deduped.add(entry);
            }
            return new MetaMutationResult(meta, deduped, true, entry);
        }

        List<MetaEntry> deduped = new ArrayList<>(entries.size() + 1);
        boolean matched = false;
        for (MetaEntry existing : entries) {
            if (existing.key().equalsIgnoreCase(entryKey)
                    && MetaEntry.sameContexts(existing.contexts(), entry.contexts())) {
                if (!matched) {
                    MetaEntry nextEntry = entry;
                    if (entry.expiry() > 0) {
                        boolean expired = existing.isExpired(nowEpochSeconds);
                        if (existing.expiry() <= 0 && !expired && "deny".equals(cleanMod)) {
                            throw new ApiException(409, "temp_entry_exists", "matching temporary entry already exists");
                        }
                        long exp = resolveExpiryWithModifier(
                                existing.expiry(), entry.expiry(), expired, cleanMod, nowEpochSeconds);
                        nextEntry = new MetaEntry(entryKey, entry.value(), entry.priority(), exp, normCtx);
                        if (entry.contexts().isEmpty()) {
                            meta.keySet().removeIf(k -> k.equalsIgnoreCase(entryKey));
                            if (exp <= 0) {
                                meta.put(entryKey, entry.value());
                            }
                        }
                    }
                    entry = nextEntry;
                    deduped.add(nextEntry);
                    matched = true;
                }
                continue;
            }
            deduped.add(existing);
        }
        if (!matched) {
            deduped.add(entry);
        }
        return new MetaMutationResult(meta, deduped, true, entry);
    }

    public record MetaMutationResult(
            Map<String, String> meta, List<MetaEntry> entries, boolean changed, MetaEntry stored) {
    }

    // -------------------------------------------------------------------------
    // Internal Helpers
    // -------------------------------------------------------------------------

    @FunctionalInterface
    private interface UserMutator {
        void mutate(UserRecord existing, MutableOutcome<UserRecord> out) throws ApiException;
    }

    @FunctionalInterface
    private interface GroupMutator {
        void mutate(GroupRecord existing, MutableOutcome<GroupRecord> out) throws ApiException;
    }

    private static final class MutableOutcome<T> {
        T next;
        String audit;
        boolean changed = true;
    }

    private boolean wouldCreateParentCycle(String childGroup, String newParentGroup) {
        String child = childGroup.trim().toLowerCase(Locale.ROOT);
        String start = newParentGroup.trim().toLowerCase(Locale.ROOT);
        if (child.equals(start)) {
            return true;
        }
        Set<String> visited = new HashSet<>();
        ArrayDeque<String> stack = new ArrayDeque<>();
        stack.push(start);
        while (!stack.isEmpty()) {
            String current = stack.pop();
            if (current.equals(child)) {
                return true;
            }
            if (!visited.add(current)) {
                continue;
            }
            GroupRecord group = groups.get(current);
            if (group == null) {
                continue;
            }
            for (ParentEntry parent : group.parents()) {
                String next = parent.group().trim().toLowerCase(Locale.ROOT);
                if (next.equals(child)) {
                    return true;
                }
                if (!visited.contains(next)) {
                    stack.push(next);
                }
            }
        }
        return false;
    }

    private MutationResult mutateUser(String idOrName, String actor, UserMutator mutator) throws IOException {
        return mutateUser(idOrName, actor, false, mutator);
    }

    private MutationResult mutateUser(
            String idOrName, String actor, boolean createIfMissingUuid, UserMutator mutator) throws IOException {
        UserRecord saved;
        long rev;
        boolean createdUser;
        rw.writeLock().lock();
        try {
            UserRecord existing = resolveUserLockedForWrite(idOrName, createIfMissingUuid);
            createdUser = createIfMissingUuid && !users.containsKey(existing.uuid());
            MutableOutcome<UserRecord> out = new MutableOutcome<>();
            mutator.mutate(existing, out);
            if (!out.changed || out.next == null) {
                return MutationResult.forUser(revision.get(), false, existing).withChanged(false);
            }
            storage.saveUser(out.next);
            if (createdUser) {
                if (!out.next.username().isEmpty() && existing.username().isEmpty()) {
                    nameToUuid.put(out.next.username().toLowerCase(Locale.ROOT), out.next.uuid());
                }
            }
            users.put(existing.uuid(), out.next);
            rev = revision.incrementAndGet();
            if (out.audit != null && !out.audit.isEmpty()) {
                logActionLocked(actor, "user", userLogTarget(out.next), out.audit);
            } else if (createdUser) {
                logActionLocked(actor, "user", userLogTarget(out.next), "Created user");
            }
            saved = out.next;
        } finally {
            rw.writeLock().unlock();
        }
        notifyUserUpdated(rev, saved, actor);
        return MutationResult.forUser(rev, false, saved);
    }

    private UserRecord resolveUserLockedForWrite(String idOrName, boolean createIfMissingUuid) throws ApiException {
        String clean = idOrName == null ? "" : idOrName.trim();
        if (!createIfMissingUuid) {
            return resolveUserLocked(clean);
        }
        if (clean.isEmpty()) {
            throw new ApiException(400, "invalid_request", "user identifier is required");
        }
        UUID uid = tryParseUuid(clean);
        if (uid != null) {
            if (NIL_UUID.equals(uid)) {
                throw new ApiException(400, "invalid_uuid", "uuid cannot be nil");
            }
            UserRecord existing = users.get(uid);
            if (existing != null) {
                return existing;
            }
            return new UserRecord(uid, "", config.defaultGroup(), List.of(), List.of(),
                    Map.of(), List.of(), List.of(), List.of());
        }
        return resolveUserLocked(clean);
    }

    private MutationResult mutateGroup(String name, String actor, GroupMutator mutator) throws IOException {
        GroupRecord saved;
        long rev;
        rw.writeLock().lock();
        try {
            GroupRecord existing = groups.get(name);
            if (existing == null) {
                throw new ApiException(404, "group_not_found", "group not found: " + name);
            }
            MutableOutcome<GroupRecord> out = new MutableOutcome<>();
            mutator.mutate(existing, out);
            if (!out.changed || out.next == null) {
                return MutationResult.forGroup(revision.get(), false, false, existing).withChanged(false);
            }
            storage.saveGroup(out.next);
            groups.put(name, out.next);
            rev = revision.incrementAndGet();
            if (out.audit != null && !out.audit.isEmpty()) {
                logActionLocked(actor, "group", name, out.audit);
            }
            saved = out.next;
        } finally {
            rw.writeLock().unlock();
        }
        notifyEvent(new ChangeEvent(rev, "group_updated", "", "", name, "", safeActor(actor), nowEpoch()));
        return MutationResult.forGroup(rev, false, false, saved);
    }

    private UserRecord resolveUserLocked(String idOrName) throws ApiException {
        String clean = idOrName == null ? "" : idOrName.trim();
        if (clean.isEmpty()) {
            throw new ApiException(400, "invalid_request", "user identifier is required");
        }
        UUID uid = tryParseUuid(clean);
        if (uid != null) {
            UserRecord u = users.get(uid);
            if (u == null) {
                throw new ApiException(404, "user_not_found", "user not found");
            }
            return u;
        }
        UUID mapped = nameToUuid.get(clean.toLowerCase(Locale.ROOT));
        UserRecord u = mapped == null ? null : users.get(mapped);
        if (u == null) {
            throw new ApiException(404, "user_not_found", "user not found");
        }
        return u;
    }

    private List<String> validateTrackGroupsLocked(List<String> rawGroups) throws ApiException {
        if (rawGroups == null) {
            return List.of();
        }
        List<String> normalized = new ArrayList<>(rawGroups.size());
        Set<String> seen = new HashSet<>(rawGroups.size());
        for (String raw : rawGroups) {
            String g = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
            if (g.isEmpty()) {
                throw new ApiException(400, "invalid_track", "track group name cannot be empty");
            }
            if (!seen.add(g)) {
                throw new ApiException(400, "invalid_track", "duplicate group '" + g + "' in track");
            }
            if (!groups.containsKey(g)) {
                throw new ApiException(404, "group_not_found", "group not found: " + g);
            }
            normalized.add(g);
        }
        return normalized;
    }

    private void logActionLocked(String actor, String targetType, String target, String action) {
        if (!config.auditLogEnabled()) {
            return;
        }
        LogEntry entry = new LogEntry(nowEpoch(), safeActor(actor), targetType, target, action);
        logs.add(entry);
        if (logs.size() > JsonLocalStorage.MAX_LOG_ENTRIES) {
            logs.subList(0, logs.size() - JsonLocalStorage.MAX_LOG_ENTRIES).clear();
        }
        try {
            storage.appendLog(entry);
        } catch (IOException ignored) {
        }
    }

    private void notifyUserUpdated(long rev, UserRecord u, String actor) {
        notifyEvent(new ChangeEvent(
                rev, "user_updated", u.uuid().toString(), u.username(), "", "", safeActor(actor), nowEpoch()));
    }

    private void notifyEvent(ChangeEvent event) {
        for (Consumer<ChangeEvent> listener : eventListeners) {
            try {
                listener.accept(event);
            } catch (RuntimeException ignored) {
            }
        }
    }

    private record RemoveListResult<T>(List<T> list, boolean removed) {
    }

    private static RemoveListResult<Node> removeNodeList(
            List<Node> nodes, String key, Map<String, String> contexts, boolean tempOnly) {
        boolean removed = false;
        List<Node> kept = new ArrayList<>(nodes.size());
        for (Node n : nodes) {
            if ((!tempOnly || n.expiry() > 0) && n.key().equals(key) && MetaEntry.sameContexts(n.contexts(), contexts)) {
                removed = true;
                continue;
            }
            kept.add(n);
        }
        return new RemoveListResult<>(kept, removed);
    }

    private static RemoveListResult<ParentEntry> removeParentList(
            List<ParentEntry> parents, String group, Map<String, String> contexts, boolean tempOnly) {
        boolean removed = false;
        List<ParentEntry> kept = new ArrayList<>(parents.size());
        for (ParentEntry p : parents) {
            if ((!tempOnly || p.expiry() > 0) && p.group().equals(group)
                    && MetaEntry.sameContexts(p.contexts(), contexts)) {
                removed = true;
                continue;
            }
            kept.add(p);
        }
        return new RemoveListResult<>(kept, removed);
    }

    private static List<PriorityMeta> setAffixInContextList(List<PriorityMeta> items, PriorityMeta pm) {
        List<PriorityMeta> kept = new ArrayList<>(items.size() + 1);
        for (PriorityMeta existing : items) {
            if (MetaEntry.sameContexts(existing.contexts(), pm.contexts())) {
                continue;
            }
            kept.add(existing);
        }
        kept.add(pm);
        return kept;
    }

    private static RemoveListResult<PriorityMeta> removeAffixList(
            List<PriorityMeta> items,
            int priority,
            String valueFilter,
            Map<String, String> contexts,
            boolean tempOnly) {
        boolean removed = false;
        List<PriorityMeta> kept = new ArrayList<>(items.size());
        for (PriorityMeta existing : items) {
            if (existing.priority() == priority
                    && (!tempOnly || existing.expiry() > 0)
                    && (valueFilter.isEmpty() || existing.value().equals(valueFilter))
                    && (contexts.isEmpty() || MetaEntry.sameContexts(existing.contexts(), contexts))) {
                removed = true;
                continue;
            }
            kept.add(existing);
        }
        return new RemoveListResult<>(kept, removed);
    }

    private static MetaMutationResult unsetMetaEntryList(
            Map<String, String> rawMeta,
            List<MetaEntry> rawEntries,
            String key,
            Map<String, String> contexts,
            boolean tempOnly) {
        Map<String, String> meta = new LinkedHashMap<>(rawMeta == null ? Map.of() : rawMeta);
        boolean removed = false;
        if (!tempOnly && contexts.isEmpty()) {
            if (meta.keySet().removeIf(k -> k.equalsIgnoreCase(key))) {
                removed = true;
            }
        }
        List<MetaEntry> kept = new ArrayList<>(rawEntries.size());
        for (MetaEntry existing : rawEntries) {
            if (existing.key().equalsIgnoreCase(key)
                    && (!tempOnly || existing.expiry() > 0)
                    && ((contexts.isEmpty() && !tempOnly) || MetaEntry.sameContexts(existing.contexts(), contexts))) {
                removed = true;
                continue;
            }
            kept.add(existing);
        }
        return new MetaMutationResult(meta, kept, removed, null);
    }

    private record CleanResult<T>(T value, int cleaned) {
    }

    private static CleanResult<UserRecord> cleanUserExpired(UserRecord u, long now) {
        int[] count = {0};
        List<Node> nodes = filterExpiredNodes(u.nodes(), now, count);
        List<ParentEntry> parents = filterExpiredParents(u.parents(), now, count);
        List<PriorityMeta> prefixes = filterExpiredAffixes(u.prefixes(), now, count);
        List<PriorityMeta> suffixes = filterExpiredAffixes(u.suffixes(), now, count);
        List<MetaEntry> entries = filterExpiredMetaEntries(u.metaEntries(), now, count);
        if (count[0] == 0) {
            return new CleanResult<>(u, 0);
        }
        return new CleanResult<>(
                new UserRecord(u.uuid(), u.username(), u.primaryGroup(), parents, nodes, u.meta(), prefixes, suffixes, entries),
                count[0]);
    }

    private static CleanResult<GroupRecord> cleanGroupExpired(GroupRecord g, long now) {
        int[] count = {0};
        List<Node> nodes = filterExpiredNodes(g.nodes(), now, count);
        List<ParentEntry> parents = filterExpiredParents(g.parents(), now, count);
        List<PriorityMeta> prefixes = filterExpiredAffixes(g.prefixes(), now, count);
        List<PriorityMeta> suffixes = filterExpiredAffixes(g.suffixes(), now, count);
        List<MetaEntry> entries = filterExpiredMetaEntries(g.metaEntries(), now, count);
        if (count[0] == 0) {
            return new CleanResult<>(g, 0);
        }
        return new CleanResult<>(
                new GroupRecord(g.name(), g.displayName(), g.weight(), parents, nodes, g.meta(), prefixes, suffixes, entries),
                count[0]);
    }

    private static List<Node> filterExpiredNodes(List<Node> list, long now, int[] count) {
        List<Node> out = new ArrayList<>(list.size());
        for (Node n : list) {
            if (n.isExpired(now)) {
                count[0]++;
            } else {
                out.add(n);
            }
        }
        return out;
    }

    private static List<ParentEntry> filterExpiredParents(List<ParentEntry> list, long now, int[] count) {
        List<ParentEntry> out = new ArrayList<>(list.size());
        for (ParentEntry p : list) {
            if (p.isExpired(now)) {
                count[0]++;
            } else {
                out.add(p);
            }
        }
        return out;
    }

    private static List<PriorityMeta> filterExpiredAffixes(List<PriorityMeta> list, long now, int[] count) {
        List<PriorityMeta> out = new ArrayList<>(list.size());
        for (PriorityMeta p : list) {
            if (p.isExpired(now)) {
                count[0]++;
            } else {
                out.add(p);
            }
        }
        return out;
    }

    private static List<MetaEntry> filterExpiredMetaEntries(List<MetaEntry> list, long now, int[] count) {
        List<MetaEntry> out = new ArrayList<>(list.size());
        for (MetaEntry m : list) {
            if (m.isExpired(now)) {
                count[0]++;
            } else {
                out.add(m);
            }
        }
        return out;
    }

    private record BulkSliceResult(List<Node> nodes, int affected, boolean changed) {
    }

    private static BulkSliceResult applyBulkToNodes(
            List<Node> nodes, String action, String field, String value, List<BulkConstraintRecord> constraints) {
        if (nodes.isEmpty()) {
            return new BulkSliceResult(nodes, 0, false);
        }
        List<Node> out = new ArrayList<>(nodes.size());
        int affected = 0;
        boolean changed = false;

        for (Node n : nodes) {
            if (!nodeMatchesAllConstraints(n, constraints)) {
                out.add(n);
                continue;
            }
            if ("delete".equals(action)) {
                affected++;
                changed = true;
                continue;
            }
            String nextKey = n.key();
            Map<String, String> nextCtx = new LinkedHashMap<>(n.contexts());
            switch (field) {
                case "permission" -> {
                    if (!nextKey.equals(value)) {
                        nextKey = value;
                        changed = true;
                    }
                }
                case "server", "world" -> {
                    String cur = nextCtx.get(field);
                    if (cur == null || !cur.equalsIgnoreCase(value)) {
                        nextCtx.put(field, value);
                        changed = true;
                    }
                }
                default -> {
                }
            }
            affected++;
            out.add(new Node(nextKey, n.value(), nextCtx, n.expiry(), n.source(), n.weight(), n.user()));
        }
        return new BulkSliceResult(out, affected, changed);
    }

    private static boolean nodeMatchesAllConstraints(Node n, List<BulkConstraintRecord> constraints) {
        for (BulkConstraintRecord c : constraints) {
            String actual = "";
            boolean hasField = true;
            switch (c.field()) {
                case "permission" -> actual = n.key().toLowerCase(Locale.ROOT);
                case "value" -> actual = n.value() ? "true" : "false";
                case "server", "world" -> {
                    String v = n.contexts().get(c.field());
                    if (v == null) {
                        hasField = false;
                    } else {
                        actual = v.toLowerCase(Locale.ROOT);
                    }
                }
                default -> {
                }
            }
            String pat = c.pattern().toLowerCase(Locale.ROOT);
            boolean matched = switch (c.operator()) {
                case "==" -> hasField && actual.equals(pat);
                case "!=" -> !hasField || !actual.equals(pat);
                case "~~" -> hasField && wildcardOrContains(actual, pat);
                case "!~" -> !hasField || !wildcardOrContains(actual, pat);
                default -> false;
            };
            if (!matched) {
                return false;
            }
        }
        return true;
    }

    private static boolean nodeKeyMatchesQuery(String nodeKey, String query) {
        String lk = nodeKey.trim().toLowerCase(Locale.ROOT);
        if (lk.equals(query)) {
            return true;
        }
        if (query.indexOf('*') >= 0 || query.indexOf('?') >= 0 || query.indexOf('[') >= 0) {
            if (globMatches(query, lk)) {
                return true;
            }
            if (query.endsWith(".*")) {
                String prefix = query.substring(0, query.length() - 1);
                return lk.startsWith(prefix);
            }
        }
        return false;
    }

    private static boolean wildcardOrContains(String value, String pattern) {
        if (pattern.indexOf('*') >= 0 || pattern.indexOf('?') >= 0 || pattern.indexOf('[') >= 0) {
            if (globMatches(pattern, value)) {
                return true;
            }
            if (pattern.contains("%") && globMatches(pattern.replace('%', '*'), value)) {
                return true;
            }
            return false;
        }
        if (pattern.contains("%") && globMatches(pattern.replace('%', '*'), value)) {
            return true;
        }
        return value.contains(pattern);
    }

    private record GlobClass(boolean negated, List<int[]> ranges, List<Character> singles) {
        boolean matches(char c) {
            boolean hit = false;
            for (char single : singles) {
                if (single == c) {
                    hit = true;
                    break;
                }
            }
            if (!hit) {
                for (int[] range : ranges) {
                    if (c >= range[0] && c <= range[1]) {
                        hit = true;
                        break;
                    }
                }
            }
            return negated != hit;
        }
    }

    private record GlobToken(char kind, char literal, GlobClass charClass) {
    }

    /**
     * Linear-time, non-backtracking glob matcher approximating Go's path.Match
     * ({@code *}, {@code ?}, {@code [...]} with wildcards not crossing {@code /}).
     * Dynamic programming over the token list guarantees polynomial time and zero
     * regex-backtracking ReDoS risk.
     */
    private static boolean globMatches(String pattern, String target) {
        if (pattern == null || target == null) {
            return false;
        }
        List<GlobToken> tokens = new ArrayList<>();
        int i = 0;
        int plen = pattern.length();
        while (i < plen) {
            char c = pattern.charAt(i);
            if (c == '*') {
                while (i < plen && pattern.charAt(i) == '*') {
                    i++;
                }
                tokens.add(new GlobToken('S', '\0', null));
                continue;
            }
            if (c == '?') {
                tokens.add(new GlobToken('Q', '\0', null));
                i++;
                continue;
            }
            if (c == '\\') {
                if (i + 1 >= plen) {
                    return false;
                }
                tokens.add(new GlobToken('L', pattern.charAt(i + 1), null));
                i += 2;
                continue;
            }
            if (c == '[') {
                int start = i + 1;
                boolean negated = false;
                if (start < plen && pattern.charAt(start) == '^') {
                    negated = true;
                    start++;
                }
                List<int[]> ranges = new ArrayList<>();
                List<Character> singles = new ArrayList<>();
                int p = start;
                boolean closed = false;
                while (p < plen) {
                    char ch = pattern.charAt(p);
                    if (ch == ']' && p > start) {
                        closed = true;
                        break;
                    }
                    if (ch == '\\') {
                        if (p + 1 >= plen) {
                            return false;
                        }
                        ch = pattern.charAt(p + 1);
                        p += 2;
                    } else {
                        p++;
                    }
                    if (p + 1 < plen && pattern.charAt(p) == '-' && pattern.charAt(p + 1) != ']') {
                        int q = p + 1;
                        char hi = pattern.charAt(q);
                        int next = q + 1;
                        if (hi == '\\') {
                            if (next >= plen) {
                                return false;
                            }
                            hi = pattern.charAt(next);
                            next++;
                        }
                        if (ch > hi) {
                            return false;
                        }
                        ranges.add(new int[]{ch, hi});
                        p = next;
                    } else {
                        singles.add(ch);
                    }
                }
                if (!closed || (ranges.isEmpty() && singles.isEmpty())) {
                    return false;
                }
                tokens.add(new GlobToken('C', '\0', new GlobClass(negated, ranges, singles)));
                i = p + 1;
                continue;
            }
            tokens.add(new GlobToken('L', c, null));
            i++;
        }

        int tlen = target.length();
        boolean[] dp = new boolean[tlen + 1];
        dp[0] = true;
        for (GlobToken token : tokens) {
            boolean[] next = new boolean[tlen + 1];
            switch (token.kind()) {
                case 'S' -> {
                    next[0] = dp[0];
                    for (int j = 1; j <= tlen; j++) {
                        char tc = target.charAt(j - 1);
                        next[j] = dp[j] || (next[j - 1] && tc != '/');
                    }
                }
                case 'Q' -> {
                    for (int j = 1; j <= tlen; j++) {
                        next[j] = dp[j - 1] && target.charAt(j - 1) != '/';
                    }
                }
                case 'L' -> {
                    char want = token.literal();
                    for (int j = 1; j <= tlen; j++) {
                        next[j] = dp[j - 1] && target.charAt(j - 1) == want;
                    }
                }
                case 'C' -> {
                    GlobClass cls = token.charClass();
                    for (int j = 1; j <= tlen; j++) {
                        next[j] = dp[j - 1] && cls.matches(target.charAt(j - 1));
                    }
                }
                default -> {
                    return false;
                }
            }
            boolean any = false;
            for (boolean b : next) {
                if (b) {
                    any = true;
                    break;
                }
            }
            if (!any) {
                return false;
            }
            dp = next;
        }
        return dp[tlen];
    }

    // Editor payload sanitizers matching stonyperms-gate/manager/web_sessions.go

    private GroupRecord sanitizeEditorGroup(JsonLocalStorage.StoredGroup raw) throws ApiException {
        if (raw == null) {
            throw new ApiException(400, "invalid_editor_payload", "null group entry");
        }
        String name = validateEntityName(raw.name, "group");
        String display = raw.displayName == null ? "" : raw.displayName.trim();
        validateEditorText(display, "displayName on group " + name);
        List<Node> nodes = sanitizeEditorNodes(raw.nodes, "group:" + name, raw.weight, false);
        List<ParentEntry> parents = sanitizeEditorParents(raw.parents, name);
        Map<String, String> meta = sanitizeEditorMetaMap(raw.meta);
        List<MetaEntry> metaEntries = sanitizeEditorMetaEntries(raw.metaEntries, meta);
        List<PriorityMeta> prefixes = sanitizeEditorAffixes(raw.prefixes);
        List<PriorityMeta> suffixes = sanitizeEditorAffixes(raw.suffixes);
        return new GroupRecord(name, display, raw.weight, parents, nodes, meta, prefixes, suffixes, metaEntries);
    }

    private TrackRecord sanitizeEditorTrack(JsonLocalStorage.StoredTrack raw, Set<String> validGroups)
            throws ApiException {
        if (raw == null) {
            throw new ApiException(400, "invalid_editor_payload", "null track entry");
        }
        String name = validateEntityName(raw.name, "track");
        List<String> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        if (raw.groups != null) {
            for (String g : raw.groups) {
                String gn = validateEntityName(g, "track group");
                if (!validGroups.contains(gn)) {
                    throw new ApiException(400, "invalid_editor_payload",
                            "track '" + name + "' references unknown group '" + gn + "'");
                }
                if (!seen.add(gn)) {
                    throw new ApiException(400, "invalid_editor_payload",
                            "track '" + name + "' contains duplicate group '" + gn + "'");
                }
                out.add(gn);
            }
        }
        return new TrackRecord(name, out);
    }

    private UserRecord sanitizeEditorUser(JsonLocalStorage.StoredUser raw) throws ApiException {
        if (raw == null) {
            throw new ApiException(400, "invalid_editor_payload", "null user entry");
        }
        String username = raw.username == null ? "" : raw.username.trim();
        validateEditorText(username, "username");
        UUID uid = tryParseUuid(raw.uuid);
        if (uid == null || NIL_UUID.equals(uid)) {
            if (username.isEmpty()) {
                throw new ApiException(400, "invalid_editor_payload", "user entry requires uuid or username");
            }
            uid = offlinePlayerUuid(username);
        }
        String primary = raw.primaryGroup == null ? "" : raw.primaryGroup.trim().toLowerCase(Locale.ROOT);
        if (primary.isEmpty()) {
            primary = config.defaultGroup();
        } else {
            validateEntityName(primary, "primaryGroup");
        }
        List<Node> nodes = sanitizeEditorNodes(raw.nodes, "user", 0, true);
        List<ParentEntry> parents = sanitizeEditorParents(raw.parents, "");
        Map<String, String> meta = sanitizeEditorMetaMap(raw.meta);
        List<MetaEntry> metaEntries = sanitizeEditorMetaEntries(raw.metaEntries, meta);
        List<PriorityMeta> prefixes = sanitizeEditorAffixes(raw.prefixes);
        List<PriorityMeta> suffixes = sanitizeEditorAffixes(raw.suffixes);
        return new UserRecord(uid, username, primary, parents, nodes, meta, prefixes, suffixes, metaEntries);
    }

    private static List<Node> sanitizeEditorNodes(
            List<JsonLocalStorage.StoredNode> raw, String source, int weight, boolean user) throws ApiException {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        List<Node> out = new ArrayList<>(raw.size());
        for (JsonLocalStorage.StoredNode n : raw) {
            if (n == null || n.key == null) {
                throw new ApiException(400, "invalid_editor_payload", "invalid permission node");
            }
            String key = n.key.trim();
            if (key.isEmpty() || key.length() > MAX_EDITOR_PERM_LEN || hasControlChars(key)) {
                throw new ApiException(400, "invalid_editor_payload", "invalid permission node: " + n.key);
            }
            Map<String, String> ctx = sanitizeEditorContexts(n.contexts);
            long exp = n.expiry == null || n.expiry < 0 ? 0L : n.expiry;
            out.add(new Node(key, n.value, ctx, exp, source, weight, user));
        }
        return out;
    }

    private static List<ParentEntry> sanitizeEditorParents(
            List<JsonLocalStorage.StoredParent> raw, String selfGroup) throws ApiException {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        List<ParentEntry> out = new ArrayList<>(raw.size());
        for (JsonLocalStorage.StoredParent p : raw) {
            if (p == null) {
                continue;
            }
            String grp = validateEntityName(p.group, "parent group");
            if (!selfGroup.isEmpty() && grp.equalsIgnoreCase(selfGroup)) {
                throw new ApiException(400, "invalid_editor_payload", "group '" + selfGroup + "' cannot inherit from itself");
            }
            Map<String, String> ctx = sanitizeEditorContexts(p.contexts);
            long exp = p.expiry == null || p.expiry < 0 ? 0L : p.expiry;
            out.add(new ParentEntry(grp, exp, ctx));
        }
        return out;
    }

    private static Map<String, String> sanitizeEditorMetaMap(Map<String, String> raw) throws ApiException {
        Map<String, String> out = new LinkedHashMap<>();
        if (raw == null) {
            return out;
        }
        for (Map.Entry<String, String> e : raw.entrySet()) {
            String k = e.getKey() == null ? "" : e.getKey().trim();
            if (k.isEmpty() || k.length() > 64 || hasControlChars(k)) {
                throw new ApiException(400, "invalid_editor_payload", "invalid meta key: " + e.getKey());
            }
            String v = e.getValue() == null ? "" : e.getValue();
            validateEditorText(v, "meta value for " + k);
            out.put(k, v);
        }
        return out;
    }

    private static List<MetaEntry> sanitizeEditorMetaEntries(
            List<JsonLocalStorage.StoredMetaEntry> raw, Map<String, String> outMeta) throws ApiException {
        List<MetaEntry> out = new ArrayList<>();
        Set<String> coveredGlobal = new HashSet<>();
        if (raw != null) {
            for (JsonLocalStorage.StoredMetaEntry me : raw) {
                if (me == null) {
                    continue;
                }
                String k = me.key == null ? "" : me.key.trim();
                if (k.isEmpty() || k.length() > 64 || hasControlChars(k)) {
                    throw new ApiException(400, "invalid_editor_payload", "invalid meta key");
                }
                String v = me.value == null ? "" : me.value;
                validateEditorText(v, "meta value for " + k);
                Map<String, String> ctx = sanitizeEditorContexts(me.contexts);
                long exp = me.expiry == null || me.expiry < 0 ? 0L : me.expiry;
                int prio = me.priority == null ? 0 : me.priority;
                out.add(new MetaEntry(k, v, prio, exp, ctx));
                if (exp == 0 && ctx.isEmpty()) {
                    coveredGlobal.add(k.toLowerCase(Locale.ROOT));
                    outMeta.putIfAbsent(k, v);
                }
            }
        }
        for (Map.Entry<String, String> e : outMeta.entrySet()) {
            if (!coveredGlobal.contains(e.getKey().toLowerCase(Locale.ROOT))) {
                out.add(new MetaEntry(e.getKey(), e.getValue(), 0, 0L, Map.of()));
            }
        }
        return out;
    }

    private static List<PriorityMeta> sanitizeEditorAffixes(List<JsonLocalStorage.StoredAffix> raw)
            throws ApiException {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        List<PriorityMeta> out = new ArrayList<>(raw.size());
        for (JsonLocalStorage.StoredAffix pm : raw) {
            if (pm == null) {
                continue;
            }
            String v = pm.value == null ? "" : pm.value;
            validateEditorUtf8Bytes(v, MAX_AFFIX_VALUE_BYTES, "affix value");
            Map<String, String> ctx = sanitizeEditorContexts(pm.contexts);
            long exp = pm.expiry == null || pm.expiry < 0 ? 0L : pm.expiry;
            out.add(new PriorityMeta(pm.priority, v, exp, ctx));
        }
        return out;
    }

    private static Map<String, String> sanitizeEditorContexts(Map<String, String> raw) throws ApiException {
        if (raw == null || raw.isEmpty()) {
            return Map.of();
        }
        if (raw.size() > MAX_EDITOR_CONTEXTS) {
            throw new ApiException(400, "invalid_editor_payload", "at most " + MAX_EDITOR_CONTEXTS + " contexts allowed");
        }
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : raw.entrySet()) {
            String k = e.getKey() == null ? "" : e.getKey().trim().toLowerCase(Locale.ROOT);
            if (!EDITOR_CTX_KEY_PATTERN.matcher(k).matches()) {
                throw new ApiException(400, "invalid_editor_payload", "invalid context key: " + e.getKey());
            }
            String v = e.getValue() == null ? "" : e.getValue().trim();
            if (v.length() > MAX_EDITOR_TEXT_LEN || hasControlChars(v)) {
                throw new ApiException(400, "invalid_editor_payload", "invalid context value for " + k);
            }
            out.put(k, v);
        }
        return out;
    }

    private static void validateEditorText(String s, String what) throws ApiException {
        if (s != null && (s.length() > MAX_EDITOR_TEXT_LEN || hasControlChars(s))) {
            throw new ApiException(400, "invalid_editor_payload", "invalid " + what);
        }
    }

    private static void validateEditorUtf8Bytes(String s, int maxBytes, String what) throws ApiException {
        if (s != null && (s.getBytes(StandardCharsets.UTF_8).length > maxBytes || hasControlChars(s))) {
            throw new ApiException(400, "invalid_editor_payload", "invalid " + what);
        }
    }

    private static void validateNoInheritanceCycles(Map<String, GroupRecord> allGroups) throws ApiException {
        Map<String, Integer> state = new HashMap<>(allGroups.size());
        for (String name : allGroups.keySet()) {
            if (state.getOrDefault(name, 0) == 0) {
                detectCycleDfs(name, allGroups, state);
            }
        }
    }

    private static void detectCycleDfs(
            String current, Map<String, GroupRecord> allGroups, Map<String, Integer> state) throws ApiException {
        state.put(current, 1);
        GroupRecord group = allGroups.get(current);
        if (group != null) {
            for (ParentEntry parent : group.parents()) {
                String next = parent.group().trim().toLowerCase(Locale.ROOT);
                int nextState = state.getOrDefault(next, 0);
                if (nextState == 1) {
                    throw new ApiException(400, "inheritance_cycle",
                            "group inheritance cycle detected involving '" + current + "' -> '" + next + "'");
                }
                if (nextState == 0 && allGroups.containsKey(next)) {
                    detectCycleDfs(next, allGroups, state);
                }
            }
        }
        state.put(current, 2);
    }

    private static boolean hasControlChars(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c == 0x7f) {
                return true;
            }
        }
        return false;
    }

    private static boolean editorEqual(Object a, Object b) {
        return JsonLocalStorage.COMPACT_GSON.toJson(a).equals(JsonLocalStorage.COMPACT_GSON.toJson(b));
    }

    private static boolean userInGroup(UserRecord u, String lowerGroup, long now) {
        if (u.primaryGroup().equalsIgnoreCase(lowerGroup)) {
            return true;
        }
        for (ParentEntry p : u.parents()) {
            if (p.group().equalsIgnoreCase(lowerGroup) && !p.isExpired(now)) {
                return true;
            }
        }
        return false;
    }

    private static List<ParentEntry> rewriteParentRefs(List<ParentEntry> list, String oldName, String newName) {
        List<ParentEntry> out = new ArrayList<>(list.size());
        for (ParentEntry p : list) {
            out.add(p.group().equalsIgnoreCase(oldName)
                    ? new ParentEntry(newName, p.expiry(), p.contexts())
                    : p);
        }
        return out;
    }

    private static List<Node> retargetGroupNodes(List<Node> list, String newGroup) {
        List<Node> out = new ArrayList<>(list.size());
        for (Node n : list) {
            out.add(new Node(n.key(), n.value(), n.contexts(), n.expiry(), "group:" + newGroup, n.weight(), false));
        }
        return out;
    }

    private static boolean hasParentRef(List<ParentEntry> parents, String target) {
        for (ParentEntry p : parents) {
            if (p.group().equalsIgnoreCase(target)) {
                return true;
            }
        }
        return false;
    }

    private static List<ParentEntry> removeParentRefs(List<ParentEntry> parents, String target) {
        List<ParentEntry> out = new ArrayList<>(parents.size());
        for (ParentEntry p : parents) {
            if (!p.group().equalsIgnoreCase(target)) {
                out.add(p);
            }
        }
        return out;
    }

    private void rebuildNameToUuidLocked() {
        nameToUuid.clear();
        for (UserRecord u : users.values()) {
            if (!u.username().isEmpty()) {
                nameToUuid.put(u.username().toLowerCase(Locale.ROOT), u.uuid());
            }
        }
    }

    private static boolean hasTrackGroupRef(List<String> groups, String target) {
        for (String g : groups) {
            if (g.equalsIgnoreCase(target)) {
                return true;
            }
        }
        return false;
    }

    private static Set<String> trackGroupSet(TrackRecord track) {
        Set<String> set = new HashSet<>();
        for (String g : track.groups()) {
            set.add(g.trim().toLowerCase(Locale.ROOT));
        }
        return set;
    }

    private static int trackIndexOf(List<String> groups, String target) {
        if (target == null || target.isEmpty()) {
            return -1;
        }
        for (int i = 0; i < groups.size(); i++) {
            if (groups.get(i).equalsIgnoreCase(target)) {
                return i;
            }
        }
        return -1;
    }

    private static long resolveExpiry(long durationSeconds, long expiry, long nowEpoch) throws ApiException {
        if (durationSeconds < 0L || durationSeconds > DurationParser.MAX_DURATION_SECONDS) {
            throw new ApiException(400, "invalid_expiry",
                    "durationSeconds must be between 0 and " + DurationParser.MAX_DURATION_SECONDS);
        }
        if (expiry < 0L) {
            throw new ApiException(400, "invalid_expiry", "expiry must not be negative");
        }
        if (durationSeconds > 0L && expiry > 0L) {
            throw new ApiException(400, "invalid_expiry", "cannot specify both durationSeconds and expiry");
        }
        if (durationSeconds > 0L) {
            return nowEpoch + durationSeconds;
        }
        return expiry;
    }

    private static String normalizePermKey(String key) throws ApiException {
        if (key == null || key.isBlank()) {
            throw new ApiException(400, "invalid_permission", "permission key is required");
        }
        String trimmed = key.trim();
        if (trimmed.regionMatches(true, 0, "r=", 0, 2)) {
            return "r=" + trimmed.substring(2).trim();
        }
        return trimmed.toLowerCase(Locale.ROOT);
    }

    private static String normalizeModifier(String modifier) {
        if (modifier == null) {
            return "replace";
        }
        return switch (modifier.trim().toLowerCase(Locale.ROOT)) {
            case "accumulate" -> "accumulate";
            case "deny" -> "deny";
            default -> "replace";
        };
    }

    private static String modeToModifier(ParentMode mode) {
        return switch (mode) {
            case ACCUMULATE -> "accumulate";
            case DENY -> "deny";
            default -> "replace";
        };
    }

    private static String validateEntityName(String raw, String label) throws ApiException {
        String clean = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        if (!ENTITY_NAME_PATTERN.matcher(clean).matches()) {
            throw new ApiException(400, "invalid_name", label + " name must match ^[a-z0-9_+-]{1,64}$");
        }
        return clean;
    }

    private static String requireEntityKey(String raw, String label) throws ApiException {
        if (raw == null || raw.isBlank()) {
            throw new ApiException(400, "invalid_name", label + " name is required");
        }
        return raw.trim().toLowerCase(Locale.ROOT);
    }

    private static String requireNonBlank(String raw, String label) throws ApiException {
        if (raw == null || raw.isBlank()) {
            throw new ApiException(400, "invalid_request", label + " is required");
        }
        return raw.trim();
    }

    private static String userLogTarget(UserRecord u) {
        if (u == null) {
            return "";
        }
        return u.username().isEmpty() ? u.uuid().toString() : u.username();
    }

    private static String safeActor(String actor) {
        return actor == null ? "" : actor.trim();
    }

    private static long nowEpoch() {
        return Instant.now().getEpochSecond();
    }

    private static UUID tryParseUuid(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(raw.trim());
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    public static UUID offlinePlayerUuid(String username) {
        String name = username == null ? "" : username;
        return UUID.nameUUIDFromBytes(("OfflinePlayer:" + name).getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] readBoundedImportStream(InputStream in, long maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        long total = 0L;
        int read;
        while ((read = in.read(buf)) != -1) {
            total += read;
            if (total > maxBytes) {
                throw new ApiException(400, "payload_too_large", "import payload exceeds 16 MiB limit");
            }
            out.write(buf, 0, read);
        }
        return out.toByteArray();
    }

    private static String randomHex(int bytes) {
        byte[] buf = new byte[bytes];
        RANDOM.nextBytes(buf);
        return HexFormat.of().formatHex(buf);
    }

    private static String randomBase64Token(int bytes) {
        byte[] buf = new byte[bytes];
        RANDOM.nextBytes(buf);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(buf);
    }

    @Override
    public void close() {
        try {
            if (cleanupScheduler != null) {
                cleanupScheduler.shutdownNow();
            }
        } finally {
            try {
                pasteRelay.close();
            } finally {
                try {
                    storage.close();
                } catch (IOException ignored) {
                }
            }
        }
    }
}
