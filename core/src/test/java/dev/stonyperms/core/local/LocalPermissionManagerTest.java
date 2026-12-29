package dev.stonyperms.core.local;

import dev.stonyperms.api.DefaultStonyPermsAPI;
import dev.stonyperms.core.ApiException;
import dev.stonyperms.core.PermissionService;
import dev.stonyperms.core.ChangeEvent;
import dev.stonyperms.core.GroupRecord;
import dev.stonyperms.core.ImportResult;
import dev.stonyperms.core.LogEntry;
import dev.stonyperms.core.Node;
import dev.stonyperms.core.ParentMode;
import dev.stonyperms.core.PermissionResolver;
import dev.stonyperms.core.SnapshotCache;
import dev.stonyperms.core.Tri;
import dev.stonyperms.core.UserRecord;
import dev.stonyperms.core.VerboseSessionResult;
import dev.stonyperms.core.cmd.CommandHandler;
import dev.stonyperms.core.cmd.CommandPlatform;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LocalPermissionManagerTest {

    @Test
    void re2jHandlesLinearRedosAndCasePreservationAndInvalidPatterns() {
        Node redos = new Node("r=(a+)+b", true, 0L, Map.of());
        long startNs = System.nanoTime();
        Node.MatchResult redosMatch = redos.evaluateMatch("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaac");
        long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
        assertFalse(redosMatch.matched());
        assertTrue(elapsedMs < 250L, "RE2J must evaluate in linear time, took " + elapsedMs + "ms");

        Node shorthandClass = new Node("r=kit\\.\\D+\\.claim", true, 0L, Map.of());
        assertEquals("r=kit\\.\\D+\\.claim", shorthandClass.key());
        assertTrue(shorthandClass.evaluateMatch("kit.vip.claim").matched());
        assertFalse(shorthandClass.evaluateMatch("kit.123.claim").matched());

        Node malformed = new Node("r=[unclosed", true, 0L, Map.of());
        assertFalse(malformed.evaluateMatch("unclosed").matched());
    }

    @Test
    void lifecycleRenameCascadesAuditLogCapAndExpiryCleanup(@TempDir Path tempDir) throws Exception {
        try (LocalPermissionManager mgr = new LocalPermissionManager(StandaloneConfig.defaults(tempDir), null)) {
            mgr.createGroup("builder", 20, "&6Builder", "admin");
            mgr.createGroup("architect", 40, "&bArch", "admin");
            mgr.addGroupParent("architect", "builder", ParentMode.ADD, 0L, 0L, Map.of(), "admin");
            mgr.createTrack("build", List.of("builder", "architect"), "admin");

            UUID steveId = UUID.randomUUID();
            mgr.resolveOrCreateUser(steveId, "Steve", "builder", true, "admin");
            mgr.setPermission(steveId.toString(), "expired.perm", true, 0L, 1000L, Map.of(), "replace", "admin");
            mgr.setPermission(steveId.toString(), "active.perm", true, 0L, 9_999_999_999L, Map.of(), "replace", "admin");
            mgr.setAffix(steveId.toString(), true, 10, "[Old]", 0L, 1000L, Map.of(), "add", "replace", "admin");
            mgr.setMeta(steveId.toString(), "badge", "stale", 0L, 1000L, Map.of(), "replace", "admin");

            mgr.renameGroup("builder", "mason", "admin");
            UserRecord reloadedUser = mgr.fetchUser("Steve");
            assertEquals("mason", reloadedUser.primaryGroup());
            assertEquals(List.of("mason", "architect"), mgr.fetchTrack("build").groups());
            GroupRecord arch = mgr.fetchGroup("architect");
            assertTrue(arch.parents().stream().anyMatch(p -> p.group().equals("mason")));

            // Trigger expiry cleanup directly at epoch 2000
            mgr.cleanupExpired(2000L);
            UserRecord cleaned = mgr.fetchUser(steveId.toString());
            assertTrue(cleaned.nodes().stream().noneMatch(n -> n.key().equals("expired.perm")));
            assertTrue(cleaned.nodes().stream().anyMatch(n -> n.key().equals("active.perm")));
            assertTrue(cleaned.prefixes().isEmpty());
            assertTrue(cleaned.metaEntries().isEmpty());

            // Audit log respects 1000-entry rolling cap
            for (int i = 0; i < 1010; i++) {
                mgr.storage().appendLog(new LogEntry(1700000000L + i, "tester", "user", "Steve", "op-" + i));
            }
            try (LocalPermissionManager reopened = new LocalPermissionManager(StandaloneConfig.defaults(tempDir), null)) {
                assertTrue(reopened.fetchGroup("architect").parents().stream().anyMatch(p -> p.group().equals("mason")));
                assertEquals(JsonLocalStorage.MAX_LOG_ENTRIES, reopened.queryLogs(2000, "", "", "").size());
            }
        }
    }

    @Test
    void portableWebCodecEnforces64KiBCap() throws Exception {
        // High-entropy string keeps decompressed payload well above 64 KiB
        Random rng = new Random(42L);
        StringBuilder sb = new StringBuilder(110_000);
        for (int i = 0; i < 110_000; i++) {
            sb.append((char) ('a' + rng.nextInt(26)));
        }
        PortableWebCodec.EditorSavePayload huge = new PortableWebCodec.EditorSavePayload();
        JsonLocalStorage.StoredGroup g = new JsonLocalStorage.StoredGroup();
        g.name = "huge";
        JsonLocalStorage.StoredNode n = new JsonLocalStorage.StoredNode();
        n.key = sb.toString();
        n.value = true;
        g.nodes = List.of(n);
        huge.groups = List.of(g);

        String hugeCode = PortableWebCodec.encodeObject(huge);
        ApiException tooLarge = assertThrows(ApiException.class,
                () -> PortableWebCodec.decodeEditorPayload(hugeCode));
        assertEquals("payload_too_large", tooLarge.errorCode());
        String oversizedRaw = PortableWebCodec.PORTABLE_PREFIX + "a".repeat(PortableWebCodec.MAX_PORTABLE_CODE_BYTES + 10);
        assertThrows(ApiException.class, () -> PortableWebCodec.decodeEditorPayload(oversizedRaw));
    }

    @Test
    void applyEditorFileReadsSpeditFromStorageImports(@TempDir Path tempDir) throws Exception {
        try (LocalPermissionManager mgr = new LocalPermissionManager(StandaloneConfig.defaults(tempDir), null)) {
            Files.createDirectories(tempDir.resolve("imports"));
            PortableWebCodec.EditorSavePayload payload = new PortableWebCodec.EditorSavePayload();
            JsonLocalStorage.StoredGroup group = new JsonLocalStorage.StoredGroup();
            group.name = "vip";
            group.weight = 55;
            payload.groups = List.of(group);
            payload.tracks = List.of();
            payload.users = List.of();
            Files.writeString(tempDir.resolve("imports").resolve("changes.spedit"),
                    PortableWebCodec.encodeObject(payload));

            var result = mgr.applyEditorFile("changes", "Console");
            assertTrue(result.applied());
            assertEquals(55, mgr.fetchGroup("vip").weight());

            assertThrows(ApiException.class, () -> mgr.applyEditorFile("../escape", "Console"));
            assertThrows(ApiException.class, () -> mgr.applyEditorFile("missing", "Console"));
        }
    }

    @Test
    void backendPermissionServiceVerboseCaptureAndCommandsRoundTrip(@TempDir Path tempDir) throws Exception {
        List<ChangeEvent> events = new CopyOnWriteArrayList<>();
        StandaloneConfig offlineCfg = new StandaloneConfig(
                "json", tempDir, DatabaseConfig.defaults(), "default", "stored",
                StandaloneConfig.StackConfig.defaults(), true, StandaloneConfig.DEFAULT_WEB_URL, 60L, "");
        try (LocalStonyPermsBackend backend = LocalStonyPermsBackend.create(offlineCfg, events::add)) {
            java.util.concurrent.Executor exec = Runnable::run;
            SnapshotCache cache = new SnapshotCache(60_000L);
            PermissionService service = new PermissionService(backend, cache, new PermissionResolver(), true, true);
            service.setVerboseObserver((uuid, perm, dec) ->
                    backend.recordResolvedCheck(uuid, perm, dec.value().name().toLowerCase(Locale.ROOT), dec.source()));

            UUID alexId = UUID.randomUUID();
            backend.ensureOnlineUser(alexId, "Alex", "test");
            DefaultStonyPermsAPI api = new DefaultStonyPermsAPI(
                    service,
                    backend,
                    exec,
                    true,
                    "console",
                    uuid -> {
                        try {
                            service.refresh(uuid, Map.of("world", "world"));
                        } catch (Exception ignored) {
                        }
                    },
                    () -> {
                        try {
                            service.refresh(alexId, Map.of("world", "world"));
                        } catch (Exception ignored) {
                        }
                    });

            assertTrue(api.isStandalone());
            List<String> messages = new CopyOnWriteArrayList<>();
            List<String> urls = new CopyOnWriteArrayList<>();
            CommandHandler handler = new CommandHandler(api, new CommandPlatform() {
                @Override
                public boolean hasAdminPermission(Object sender) {
                    return true;
                }

                @Override
                public boolean hasWritePermission(Object sender) {
                    return true;
                }

                @Override
                public String actorName(Object sender) {
                    return "Console";
                }

                @Override
                public void sendMessage(Object sender, String message) {
                    messages.add(message);
                }

                @Override
                public void sendUrlMessage(Object sender, String prefix, String url, String hoverHint) {
                    urls.add(url);
                    messages.add(prefix + " " + url);
                }

                @Override
                public List<String> onlinePlayerNames() {
                    return List.of("Alex");
                }

                @Override
                public Optional<OnlinePlayerRef> findOnlinePlayer(String nameOrUuid) {
                    if ("Alex".equalsIgnoreCase(nameOrUuid) || alexId.toString().equalsIgnoreCase(nameOrUuid)) {
                        return Optional.of(new OnlinePlayerRef(alexId, "Alex", Map.of("world", "world")));
                    }
                    return Optional.empty();
                }

                @Override
                public void requestRefreshAll() {
                    try {
                        service.refresh(alexId, Map.of("world", "world"));
                    } catch (Exception ignored) {
                    }
                }

                @Override
                public void requestRefreshPlayer(UUID uuid) {
                    requestRefreshAll();
                }

                @Override
                public boolean reload() {
                    return true;
                }

                @Override
                public String statusSummary() {
                    return "standalone-test";
                }

                @Override
                public Map<String, String> defaultContexts() {
                    return Map.of();
                }
            });

            // Auto-ensure + set permission on Alex
            assertTrue(handler.execute("console", "sp", new String[]{"user", "Alex", "permission", "set", "demo.fly", "true"}));
            service.refresh(alexId, Map.of("world", "world"));
            assertEquals(Tri.TRUE, service.resolve(alexId, Map.of("world", "world"), "demo.fly").value());

            // Verbose capture lifecycle
            assertTrue(handler.execute("console", "sp", new String[]{"verbose", "record", "Alex"}));
            assertEquals(Tri.TRUE, service.resolve(alexId, Map.of("world", "world"), "demo.fly").value());
            assertEquals(Tri.UNDEFINED, service.resolve(alexId, Map.of("world", "world"), "demo.missing").value());
            assertTrue(handler.execute("console", "sp", new String[]{"verbose", "stop"}));
            assertTrue(handler.execute("console", "sp", new String[]{"verbose", "paste"}));
            String verboseUrl = urls.stream().filter(u -> u.contains("/verbose#data=")).findFirst().orElse("");
            assertFalse(verboseUrl.isEmpty(), "expected verbose URL in " + messages);
            String vCode = verboseUrl.substring(verboseUrl.indexOf("#data=") + "#data=".length());
            PortableWebCodec.VerboseSessionData vData =
                    PortableWebCodec.decodeObject(vCode, PortableWebCodec.VerboseSessionData.class);
            assertTrue(vData.entries.size() >= 2, "expected captured checks in verbose paste");

            // Rename group + track + info
            assertTrue(handler.execute("console", "sp", new String[]{"group", "donor", "create", "30"}));
            assertTrue(handler.execute("console", "sp", new String[]{"group", "donor", "rename", "supporter"}));
            assertEquals("supporter", backend.fetchGroup("supporter").name(), "messages=" + messages);
            assertTrue(handler.execute("console", "sp", new String[]{"track", "ranks", "rename", "tiers"}));
            assertEquals("tiers", backend.fetchTrack("tiers").name(), "messages=" + messages);
            assertTrue(handler.execute("console", "sp", new String[]{"info"}));
            assertTrue(messages.stream().anyMatch(m -> m.contains("standalone-test")));
        }

        // Verify persistence after backend reload
        try (LocalPermissionManager reopened = new LocalPermissionManager(StandaloneConfig.defaults(tempDir), null)) {
            assertEquals("supporter", reopened.fetchGroup("supporter").name());
            assertEquals("tiers", reopened.fetchTrack("tiers").name());
            assertEquals("true", reopened.check(reopened.fetchUser("Alex").uuid(), "demo.fly", Map.of()).value());
        }
    }

    @Test
    void deleteGroupCleansDanglingRefsSoRecreateCannotReviveMemberships(@TempDir Path tempDir) throws Exception {
        try (LocalPermissionManager mgr = new LocalPermissionManager(StandaloneConfig.defaults(tempDir), null)) {
            mgr.createGroup("vip", 50, "", "admin");
            mgr.createGroup("child", 10, "", "admin");
            mgr.addGroupParent("child", "vip", ParentMode.ADD, 0L, 0L, Map.of(), "admin");
            mgr.createTrack("tier_test", List.of("default", "vip"), "admin");

            UUID uid = UUID.randomUUID();
            mgr.resolveOrCreateUser(uid, "VipUser", "vip", true, "admin");
            mgr.setParent(uid.toString(), "vip", ParentMode.ADD, 0L, 0L, Map.of(), false, "admin");

            mgr.deleteGroup("vip", "admin");

            UserRecord afterDelete = mgr.fetchUser(uid.toString());
            assertEquals("default", afterDelete.primaryGroup());
            assertTrue(afterDelete.parents().stream().noneMatch(p -> p.group().equals("vip")));
            assertTrue(mgr.fetchGroup("child").parents().stream().noneMatch(p -> p.group().equals("vip")));
            assertEquals(List.of("default"), mgr.fetchTrack("tier_test").groups());
            assertThrows(ApiException.class, () -> mgr.fetchGroupMembers("vip"));

            mgr.createGroup("vip", 99, "", "admin");
            UserRecord recreated = mgr.fetchUser(uid.toString());
            assertEquals("default", recreated.primaryGroup());
            assertTrue(recreated.parents().stream().noneMatch(p -> p.group().equals("vip")));
            assertTrue(mgr.fetchGroup("child").parents().stream().noneMatch(p -> p.group().equals("vip")));
            assertEquals(List.of("default"), mgr.fetchTrack("tier_test").groups());
            assertTrue(mgr.fetchGroupMembers("vip").isEmpty());

            try (LocalPermissionManager reopened = new LocalPermissionManager(StandaloneConfig.defaults(tempDir), null)) {
                UserRecord persisted = reopened.fetchUser(uid.toString());
                assertEquals("default", persisted.primaryGroup());
                assertTrue(persisted.parents().stream().noneMatch(p -> p.group().equals("vip")));
                assertTrue(reopened.fetchGroup("child").parents().stream().noneMatch(p -> p.group().equals("vip")));
                assertEquals(List.of("default"), reopened.fetchTrack("tier_test").groups());
            }
        }
    }

    @Test
    void clearUserParentsResetsPrimaryGroupAndStepTrackSkipsExpiredContextParents(@TempDir Path tempDir)
            throws Exception {
        try (LocalPermissionManager mgr = new LocalPermissionManager(StandaloneConfig.defaults(tempDir), null)) {
            mgr.createGroup("vip", 50, "", "admin");
            mgr.createGroup("mvp", 60, "", "admin");
            mgr.createTrack("donors", List.of("vip", "mvp"), "admin");

            UUID clearId = UUID.randomUUID();
            mgr.resolveOrCreateUser(clearId, "ClearMe", "vip", true, "admin");
            mgr.setParent(clearId.toString(), "vip", ParentMode.ADD, 0L, 0L, Map.of(), false, "admin");
            mgr.setPermission(clearId.toString(), "keep.perm", true, 0L, 0L, Map.of(), "replace", "admin");
            mgr.clearUser(clearId.toString(), "parents", "admin");
            UserRecord cleared = mgr.fetchUser(clearId.toString());
            assertEquals("default", cleared.primaryGroup());
            assertTrue(cleared.parents().isEmpty());
            assertTrue(cleared.nodes().stream().anyMatch(n -> n.key().equals("keep.perm")));

            long now = java.time.Instant.now().getEpochSecond();
            UUID expiredId = UUID.randomUUID();
            mgr.resolveOrCreateUser(expiredId, "ExpiredParent", "default", true, "admin");
            mgr.setParent(expiredId.toString(), "vip", ParentMode.ADD, 0L, now - 30L, Map.of(), false, "admin");
            var expiredPromote = mgr.stepUserTrack(expiredId.toString(), "donors", true, "admin");
            assertEquals("", expiredPromote.fromGroup());
            assertEquals("vip", expiredPromote.toGroup());

            UUID contextualId = UUID.randomUUID();
            mgr.resolveOrCreateUser(contextualId, "ContextParent", "default", true, "admin");
            mgr.setParent(contextualId.toString(), "vip", ParentMode.ADD, 0L, 0L,
                    Map.of("server", "creative"), false, "admin");
            var contextualPromote = mgr.stepUserTrack(contextualId.toString(), "donors", true, "admin");
            assertEquals("", contextualPromote.fromGroup());
            assertEquals("vip", contextualPromote.toGroup());
        }
    }

    @Test
    void importRejectsUnknownSchemaVersionButStillAutoDetectsLuckPerms(@TempDir Path tempDir) throws Exception {
        try (LocalPermissionManager mgr = new LocalPermissionManager(StandaloneConfig.defaults(tempDir), null)) {
            mgr.createGroup("vip", 50, "", "admin");
            mgr.exportToFile("bundle.json", "admin");
            Path bundlePath = tempDir.resolve("exports").resolve("bundle.json");
            var obj = JsonLocalStorage.parseRawJson(Files.readString(bundlePath));
            obj.addProperty("schemaVersion", 2);
            Files.writeString(bundlePath, JsonLocalStorage.PRETTY_GSON.toJson(obj));

            ApiException error = assertThrows(ApiException.class,
                    () -> mgr.importFromFile("bundle.json", "", false, "admin"));
            assertEquals("invalid_bundle", error.errorCode());

            // LuckPerms auto-detection is unaffected by native schema validation.
            Files.writeString(tempDir.resolve("exports").resolve("lp.json"),
                    "{\"groups\":{\"lpgroup\":{\"nodes\":[{\"type\":\"permission\",\"key\":\"lp.perm\",\"value\":true}]}}}");
            ImportResult lp = mgr.importFromFile("lp.json", "", false, "admin");
            assertEquals("luckperms", lp.format());
        }
    }

    @Test
    void standaloneVerbosePasteStopsActiveRecording(@TempDir Path tempDir) throws Exception {
        StandaloneConfig cfg = new StandaloneConfig(
                "json", tempDir, DatabaseConfig.defaults(), "default", "stored",
                StandaloneConfig.StackConfig.defaults(), true, StandaloneConfig.DEFAULT_WEB_URL, 60L, "");
        try (LocalStonyPermsBackend backend = LocalStonyPermsBackend.create(cfg, null)) {
            UUID uid = UUID.randomUUID();
            backend.ensureOnlineUser(uid, "VerboseUser", "admin");
            backend.startVerboseRecording("Console", "", "");
            assertTrue(backend.isVerboseRecording());
            backend.recordResolvedCheck(uid, "demo.perm", "true", "user:direct");
            VerboseSessionResult first = backend.createVerboseSession("Console", "sp");
            assertFalse(backend.isVerboseRecording(), "verbose paste must stop active recording");
            assertTrue(first.count() >= 1);

            backend.recordResolvedCheck(uid, "after.stop", "true", "user:direct");
            VerboseSessionResult second = backend.createVerboseSession("Console", "sp");
            assertEquals(first.count(), second.count(), "checks after paste must not be recorded");
        }
    }

    @Test
    void promoteAndDemotePreserveTemporaryGroupExpiry(@TempDir Path tempDir) throws Exception {
        try (LocalPermissionManager mgr = new LocalPermissionManager(StandaloneConfig.defaults(tempDir), null)) {
            mgr.createGroup("vip", 50, "", "admin");
            mgr.createGroup("mvp", 60, "", "admin");
            mgr.createTrack("donors", List.of("vip", "mvp"), "admin");

            UUID id = UUID.randomUUID();
            long expiry = 9_999_999_000L;
            mgr.resolveOrCreateUser(id, "TempDonor", "default", true, "admin");
            mgr.setParent(id.toString(), "vip", ParentMode.ADD, 0L, expiry, Map.of(), true, "admin");

            var promoted = mgr.stepUserTrack(id.toString(), "donors", true, "admin");
            assertEquals("vip", promoted.fromGroup());
            assertEquals("mvp", promoted.toGroup());
            assertEquals(1, promoted.user().parents().size());
            assertEquals("mvp", promoted.user().parents().getFirst().group());
            assertEquals(expiry, promoted.user().parents().getFirst().expiry());

            var demoted = mgr.stepUserTrack(id.toString(), "donors", false, "admin");
            assertEquals("mvp", demoted.fromGroup());
            assertEquals("vip", demoted.toGroup());
            assertEquals(1, demoted.user().parents().size());
            assertEquals("vip", demoted.user().parents().getFirst().group());
            assertEquals(expiry, demoted.user().parents().getFirst().expiry());
        }
    }

    @Test
    void parentSetWithContextsOnlyReplacesMatchingContextAndPreservesPrimaryGroup(@TempDir Path tempDir) throws Exception {
        try (LocalPermissionManager mgr = new LocalPermissionManager(StandaloneConfig.defaults(tempDir), null)) {
            mgr.createGroup("vip", 50, "", "admin");
            mgr.createGroup("mvp", 60, "", "admin");
            mgr.createGroup("helper", 70, "", "admin");

            UUID id = UUID.randomUUID();
            mgr.resolveOrCreateUser(id, "CtxUser", "default", true, "admin");
            mgr.setParent(id.toString(), "vip", ParentMode.ADD, 0L, 0L, Map.of(), false, "admin");
            mgr.setParent(id.toString(), "vip", ParentMode.ADD, 0L, 0L, Map.of("server", "lobby"), false, "admin");
            mgr.setParent(id.toString(), "mvp", ParentMode.ADD, 0L, 0L, Map.of("server", "survival"), false, "admin");

            var updated = mgr.setParent(id.toString(), "helper", ParentMode.SET, 0L, 0L, Map.of("server", "lobby"), false, "admin");
            assertEquals("default", updated.user().primaryGroup());
            assertEquals(3, updated.user().parents().size());
            assertTrue(updated.user().parents().stream().anyMatch(p -> p.group().equals("vip") && p.contexts().isEmpty()));
            assertTrue(updated.user().parents().stream().anyMatch(p -> p.group().equals("mvp") && "survival".equals(p.contexts().get("server"))));
            assertTrue(updated.user().parents().stream().anyMatch(p -> p.group().equals("helper") && "lobby".equals(p.contexts().get("server"))));

            // Group parent set with context also preserves other contexts.
            mgr.createGroup("staff", 80, "", "admin");
            mgr.addGroupParent("staff", "vip", ParentMode.ADD, 0L, 0L, Map.of(), "admin");
            mgr.addGroupParent("staff", "vip", ParentMode.ADD, 0L, 0L, Map.of("server", "lobby"), "admin");
            mgr.addGroupParent("staff", "mvp", ParentMode.ADD, 0L, 0L, Map.of("server", "survival"), "admin");
            var grpUpdated = mgr.addGroupParent("staff", "helper", ParentMode.SET, 0L, 0L, Map.of("server", "lobby"), "admin");
            assertEquals(3, grpUpdated.group().parents().size());
            assertTrue(grpUpdated.group().parents().stream().anyMatch(p -> p.group().equals("vip") && p.contexts().isEmpty()));
            assertTrue(grpUpdated.group().parents().stream().anyMatch(p -> p.group().equals("mvp") && "survival".equals(p.contexts().get("server"))));
            assertTrue(grpUpdated.group().parents().stream().anyMatch(p -> p.group().equals("helper") && "lobby".equals(p.contexts().get("server"))));
        }
    }

    @Test
    void importReplacePreservesConfiguredDefaultGroupAndSanitizesEntities(@TempDir Path tempDir) throws Exception {
        StandaloneConfig cfg = new StandaloneConfig(
                "json", tempDir, DatabaseConfig.defaults(), "member", "stored",
                StandaloneConfig.StackConfig.defaults(), true, StandaloneConfig.DEFAULT_WEB_URL, 0L);
        try (LocalPermissionManager mgr = new LocalPermissionManager(cfg, null)) {
            Path exports = tempDir.resolve("exports");
            Files.createDirectories(exports);

            // Replace import without "member" or "default" preserves configured "member" (not hardcoded "default").
            String minimal = "{\"schemaVersion\":1,\"groups\":[{\"name\":\"vip\",\"weight\":50,\"nodes\":[{\"key\":\"vip.fly\",\"value\":true}]}],\"tracks\":[],\"users\":[{\"uuid\":\""
                    + UUID.randomUUID() + "\",\"username\":\"Alice\",\"primaryGroup\":\"\"}]}";
            Files.writeString(exports.resolve("minimal.json"), minimal);
            mgr.importFromFile("minimal.json", "", true, "admin");
            org.junit.jupiter.api.Assertions.assertNotNull(mgr.fetchGroup("member"));
            assertThrows(ApiException.class, () -> mgr.fetchGroup("default"));
            assertEquals("member", mgr.fetchUser("Alice").primaryGroup());

            // Sanitization rejects invalid entities (e.g. group inheriting from itself).
            String bad = "{\"schemaVersion\":1,\"groups\":[{\"name\":\"evil\",\"weight\":1,\"parents\":[{\"group\":\"evil\"}]}],\"tracks\":[],\"users\":[]}";
            Files.writeString(exports.resolve("bad.json"), bad);
            ApiException err = assertThrows(ApiException.class, () -> mgr.importFromFile("bad.json", "", false, "admin"));
            assertEquals("invalid_editor_payload", err.errorCode());
        }
    }

    @Test
    void routineEnsureOnlineUserDoesNotAppendAuditEntries(@TempDir Path tempDir) throws Exception {
        StandaloneConfig cfg = new StandaloneConfig(
                "json", tempDir, DatabaseConfig.defaults(), "default", "stored",
                StandaloneConfig.StackConfig.defaults(), true, StandaloneConfig.DEFAULT_WEB_URL, 60L, "");
        try (LocalStonyPermsBackend backend = LocalStonyPermsBackend.create(cfg, null)) {
            int baseline = backend.manager().queryLogs(100, "", "", "").size();
            UUID uid = UUID.randomUUID();
            backend.ensureOnlineUser(uid, "JoinerOne", "paper");
            backend.ensureOnlineUser(uid, "JoinerRenamed", "paper");
            assertEquals(baseline, backend.manager().queryLogs(100, "", "", "").size(),
                    "routine player join and username sync must not pollute the audit log");

            // Explicit admin API call still records an audit entry.
            backend.manager().resolveOrCreateUser(UUID.randomUUID(), "AdminCreated", "default", true, "admin");
            assertEquals(baseline + 1, backend.manager().queryLogs(100, "", "", "").size());
        }
    }

    @Test
    void cascadesDeletedGroupsAndRejectsCyclesAndSymlinksAndBoundsCatalogs(@TempDir Path tempDir) throws Exception {
        StandaloneConfig cfg = new StandaloneConfig(
                "json", tempDir, DatabaseConfig.defaults(), "member", "stored",
                StandaloneConfig.StackConfig.defaults(), true, StandaloneConfig.DEFAULT_WEB_URL, 0L);
        try (LocalPermissionManager mgr = new LocalPermissionManager(cfg, null)) {
            mgr.createGroup("member", 0, "", "admin");
            mgr.createGroup("alpha", 10, "", "admin");
            mgr.createGroup("beta", 20, "", "admin");
            mgr.createGroup("gone", 30, "", "admin");
            mgr.addGroupParent("beta", "gone", ParentMode.ADD, 0L, 0L, Map.of(), "admin");
            mgr.createTrack("rank", List.of("member", "gone", "beta"), "admin");
            UUID uid = UUID.randomUUID();
            mgr.resolveOrCreateUser(uid, "Carol", "gone", true, "admin");
            mgr.setParent(uid.toString(), "gone", ParentMode.ADD, 0L, 0L, Map.of(), false, "admin");

            // applyEditorPayload cascades deletedGroups across surviving groups, tracks, and users
            var delPayload = new PortableWebCodec.EditorSavePayload();
            delPayload.deletedGroups = List.of("gone");
            var delResult = mgr.applyEditorPayload("web", delPayload);
            assertEquals(1, delResult.groupsDeleted());
            assertFalse(mgr.fetchGroup("beta").parents().stream().anyMatch(p -> p.group().equals("gone")));
            assertFalse(mgr.fetchTrack("rank").groups().contains("gone"));
            assertEquals("member", mgr.fetchUser(uid.toString()).primaryGroup());
            assertFalse(mgr.fetchUser(uid.toString()).parents().stream().anyMatch(p -> p.group().equals("gone")));

            // Transitive inheritance cycle rejected in applyEditorPayload
            var gA = JsonLocalStorage.toStoredGroup(mgr.fetchGroup("alpha"));
            var pBeta = new JsonLocalStorage.StoredParent();
            pBeta.group = "beta";
            gA.parents = List.of(pBeta);
            var gB = JsonLocalStorage.toStoredGroup(mgr.fetchGroup("beta"));
            var pAlpha = new JsonLocalStorage.StoredParent();
            pAlpha.group = "alpha";
            gB.parents = List.of(pAlpha);
            var cyclePayload = new PortableWebCodec.EditorSavePayload();
            cyclePayload.groups = List.of(gA, gB);
            ApiException cycleErr = assertThrows(ApiException.class, () -> mgr.applyEditorPayload("web", cyclePayload));
            assertEquals("inheritance_cycle", cycleErr.errorCode());

            // Export symlink rejected (even intra-directory symlink)
            Path exports = tempDir.resolve("exports");
            Files.createDirectories(exports);
            Path realFile = exports.resolve("real.json");
            Files.writeString(realFile, "{\"schemaVersion\":1,\"groups\":[],\"tracks\":[],\"users\":[]}");
            Path linkFile = exports.resolve("link.json");
            try {
                Files.createSymbolicLink(linkFile, realFile);
                ApiException symErr = assertThrows(ApiException.class, () -> mgr.importFromFile("link.json", "", false, "admin"));
                assertEquals("invalid_request", symErr.errorCode());
            } catch (UnsupportedOperationException ignored) {
                // Skip symlink assertion on filesystems that disallow symlinks
            }

            // 256-byte affix accepted during import & omitted LuckPerms primaryGroup uses configured defaultGroup
            String longPrefix = "A".repeat(200);
            String lpJson = "{\"groups\":{\"member\":{\"nodes\":[]}},\"users\":{\"" + UUID.randomUUID()
                    + "\":{\"username\":\"LpUser\",\"nodes\":[{\"key\":\"prefix.10." + longPrefix + "\",\"value\":true}]}}}";
            Files.writeString(exports.resolve("lp.json"), lpJson);
            mgr.importFromFile("lp.json", "luckperms", false, "admin");
            assertEquals("member", mgr.fetchUser("LpUser").primaryGroup());
            assertEquals(longPrefix, mgr.fetchUser("LpUser").prefixes().getFirst().value());

            // meta & metaEntries stay case-deduped and synced on perm/temp writes and deletes
            mgr.setMeta(uid.toString(), "RankTag", "first", 0L, 0L, Map.of(), null, "admin");
            mgr.setMeta(uid.toString(), "ranktag", "second", 0L, 0L, Map.of(), null, "admin");
            var uMeta = mgr.fetchUser(uid.toString());
            assertEquals(1, uMeta.meta().size());
            assertEquals("second", uMeta.meta().get("ranktag"));
            assertEquals(1, uMeta.metaEntries().size());
            mgr.setMeta(uid.toString(), "RANKTAG", "temp", 60L, 0L, Map.of(), null, "admin");
            uMeta = mgr.fetchUser(uid.toString());
            assertEquals(1, uMeta.meta().size());
            assertEquals("temp", uMeta.meta().get("RANKTAG"));
            assertEquals(1, uMeta.metaEntries().size());
            assertEquals("temp", uMeta.metaEntries().getFirst().value());
            mgr.setMeta(uid.toString(), "TempOnly", "ephemeral", 60L, 0L, Map.of(), null, "admin");
            assertFalse(mgr.fetchUser(uid.toString()).meta().containsKey("TempOnly"));
            mgr.unsetMeta(uid.toString(), "temponly", Map.of(), true, "admin");
            mgr.unsetMeta(uid.toString(), "ranktag", Map.of(), false, "admin");
            assertTrue(mgr.fetchUser(uid.toString()).meta().isEmpty());
            assertTrue(mgr.fetchUser(uid.toString()).metaEntries().isEmpty());

            // Global parent_set updates primaryGroup
            mgr.setParent(uid.toString(), "beta", ParentMode.SET, 0L, 0L, Map.of(), false, "admin");
            assertEquals("beta", mgr.fetchUser(uid.toString()).primaryGroup());

            // backendCatalogs bounded to 64 servers and 64 context keys per server
            Map<String, List<String>> manyCtx = new java.util.LinkedHashMap<>();
            for (int i = 0; i < 80; i++) {
                manyCtx.put("k" + i, List.of("v" + i));
            }
            for (int i = 0; i < 75; i++) {
                mgr.registerBackendCatalog("srv-" + i, List.of("p." + i), manyCtx);
            }
            var catSnap = mgr.backendCatalogSnapshot();
            assertEquals(64, catSnap.permissions().size());
            assertEquals(64, catSnap.contexts().size());

            // Atomic bulkUpdate
            mgr.setPermission(uid.toString(), "old.perm", true, 0L, 0L, Map.of(), null, "admin");
            var bulk = mgr.bulkUpdate("users", "update", "permission", "new.perm",
                    List.of(new dev.stonyperms.core.BulkConstraintRecord("permission", "==", "old.perm")), false, "admin");
            assertEquals(1, bulk.usersChanged());
            assertTrue(mgr.fetchUser(uid.toString()).nodes().stream().anyMatch(n -> n.key().equals("new.perm")));
        }
    }

    @Test
    void defaultGroupStartsEmptyAndEditorExcludesHardcodedForeignNodes(@TempDir Path tempDir) throws Exception {
        Path jsonDir = tempDir.resolve("json");
        try (LocalPermissionManager mgr = new LocalPermissionManager(StandaloneConfig.defaults(jsonDir), null)) {
            assertTrue(mgr.fetchGroup("default").nodes().isEmpty(),
                    "JSON default group must start with no seeded permission nodes");
            mgr.setWebRuntimeConfig("https://stonyperms.example.com", true, "0.5.8");
            var editor = mgr.createEditorSession("Tester", "sp", "all", "", "", List.of("declared.mod.use"), Map.of());
            var session = mgr.getEditorSession(editor.token()).orElseThrow();
            assertTrue(session.knownPermissions.contains("*"));
            assertTrue(session.knownPermissions.contains("stonyperms.admin"));
            assertTrue(session.knownPermissions.contains("declared.mod.use"));
            for (String forbidden : List.of(
                    "gate.*", "gate.command.server", "gate.command.glist", "gate.command.ping",
                    "gate.command.alert", "gate.command.find", "gate.command.send",
                    "minecraft.command.gamemode", "minecraft.command.teleport",
                    "minecraft.command.kick", "minecraft.command.ban")) {
                assertFalse(session.knownPermissions.contains(forbidden),
                        "editor knownPermissions must not hardcode " + forbidden);
            }
            var tree = mgr.createTreeSession(".", "Tester", "sp", List.of("declared.mod.use"));
            var treeData = mgr.getTreeSession(tree.token()).orElseThrow();
            assertTrue(treeData.permissions.contains("declared.mod.use"));
            assertFalse(treeData.permissions.contains("gate.command.server"));
            assertFalse(treeData.permissions.contains("minecraft.command.gamemode"));
        }

        Path sqlFile = tempDir.resolve("sql/stonyperms.db");
        DatabaseConfig dbCfg = new DatabaseConfig(sqlFile.toString(), "", 3306, "", "", "", "", "sp_", "disable", 2, 1, 1800L, 10);
        StandaloneConfig sqlCfg = new StandaloneConfig(
                "sqlite", tempDir.resolve("sql"), dbCfg, "default", "stored",
                StandaloneConfig.StackConfig.defaults(), true,
                "https://stonyperms.example.com", 0L, "");
        try (LocalPermissionManager mgr = new LocalPermissionManager(sqlCfg, null)) {
            assertTrue(mgr.fetchGroup("default").nodes().isEmpty(),
                    "SQLite default group must start with no seeded permission nodes");
        }
    }
}
