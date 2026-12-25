package dev.stonyperms.core.server;

import dev.stonyperms.core.ApiException;
import dev.stonyperms.core.BatchOp;
import dev.stonyperms.core.BulkConstraintRecord;
import dev.stonyperms.core.BulkUpdateSummaryRecord;
import dev.stonyperms.core.ChangeEvent;
import dev.stonyperms.core.CheckResult;
import dev.stonyperms.core.EditorApplyResult;
import dev.stonyperms.core.EditorSessionResult;
import dev.stonyperms.core.GroupRecord;
import dev.stonyperms.core.HealthInfo;
import dev.stonyperms.core.ParentMode;
import dev.stonyperms.core.SearchResultRecord;
import dev.stonyperms.core.Snapshot;
import dev.stonyperms.core.SnapshotSource;
import dev.stonyperms.core.StonyPermsClient;
import dev.stonyperms.core.StonyPermsEventStream;
import dev.stonyperms.core.TrackActionResult;
import dev.stonyperms.core.TreeSessionResult;
import dev.stonyperms.core.UserRecord;
import dev.stonyperms.core.VerboseSessionResult;
import dev.stonyperms.core.local.LocalPermissionManager;
import dev.stonyperms.core.local.StandaloneConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StonyPermsHttpServerTest {

    private static final String READ_TOKEN = "read-token-0123456789abcdef";
    private static final String WRITE_TOKEN = "write-token-fedcba9876543210";

    @Test
    void configValidatesLoopbackTokensAndTls() {
        assertThrows(IllegalArgumentException.class, () -> new HttpServerConfig(
                "0.0.0.0:8737", false, List.of(READ_TOKEN), false, List.of(),
                null, null, 30, "default", 60, 120, 15, 30, true, 32, "", "0.4.0"));

        assertThrows(IllegalArgumentException.class, () -> new HttpServerConfig(
                "127.0.0.1:0", false, List.of("short"), false, List.of(),
                null, null, 30, "default", 60, 120, 15, 30, true, 32, "", "0.4.0"));

        assertThrows(IllegalArgumentException.class, () -> new HttpServerConfig(
                "127.0.0.1:0", false, List.of(READ_TOKEN), true, List.of(READ_TOKEN),
                null, null, 30, "default", 60, 120, 15, 30, true, 32, "", "0.4.0"));
    }

    @Test
    void fullGateContractRoundTripWithClientAndSse(@TempDir Path tempDir) throws Exception {
        WebAssetProvider assets = path -> switch (path) {
            case "index.html" -> "<html><head></head><body><script src=\"./app.js\"></script></body></html>"
                    .getBytes(StandardCharsets.UTF_8);
            case "app.js" -> "console.log('stonyperms');".getBytes(StandardCharsets.UTF_8);
            default -> null;
        };

        HttpServerConfig cfg = new HttpServerConfig(
                "127.0.0.1:0", false, List.of(READ_TOKEN), true, List.of(WRITE_TOKEN),
                null, null, 30, "default", -1, -1, -1, -1, true, 32, "", "0.4.0-test");

        try (LocalPermissionManager mgr = new LocalPermissionManager(StandaloneConfig.defaults(tempDir), null);
             StonyPermsHttpServer server = new StonyPermsHttpServer(mgr, cfg, assets)) {
            server.setSseKeepaliveMs(10_000L);
            server.start();

            URI base = URI.create("http://127.0.0.1:" + server.boundPort());
            HttpClient rawHttp = HttpClient.newHttpClient();

            // 1. Public /healthz and embedded Web UI with version injection
            HttpResponse<String> healthz = rawHttp.send(
                    HttpRequest.newBuilder(URI.create(base + "/healthz")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, healthz.statusCode());
            assertTrue(healthz.body().contains("\"ok\""));

            HttpResponse<String> webPage = rawHttp.send(
                    HttpRequest.newBuilder(URI.create(base + "/editor")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, webPage.statusCode());
            assertTrue(webPage.body().contains("window.STONYPERMS_VERSION=\"0.4.0-test\";"));
            assertEquals("nosniff", webPage.headers().firstValue("X-Content-Type-Options").orElse(""));

            HttpResponse<String> jsAsset = rawHttp.send(
                    HttpRequest.newBuilder(URI.create(base + "/app.js")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, jsAsset.statusCode());
            assertTrue(jsAsset.body().contains("stonyperms"));

            // 2. Auth scope enforcement
            HttpResponse<String> unauth = rawHttp.send(
                    HttpRequest.newBuilder(URI.create(base + "/v1/health")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(401, unauth.statusCode());

            HttpResponse<String> insufficient = rawHttp.send(
                    HttpRequest.newBuilder(URI.create(base + "/v1/groups"))
                            .header("Authorization", "Bearer " + READ_TOKEN)
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString("{\"name\":\"vip\",\"weight\":10}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(403, insufficient.statusCode());
            assertTrue(insufficient.body().contains("insufficient_scope"));

            // 3. Connect real StonyPermsEventStream + StonyPermsClient
            BlockingQueue<ChangeEvent> sseEvents = new LinkedBlockingQueue<>();
            try (StonyPermsEventStream sse = new StonyPermsEventStream(
                    base, READ_TOKEN, Duration.ofSeconds(2), 100, 1000, sseEvents::offer);
                 StonyPermsClient client = new StonyPermsClient(
                         base, READ_TOKEN, WRITE_TOKEN, Duration.ofSeconds(2), Duration.ofSeconds(5))) {

                sse.start();
                long deadline = System.currentTimeMillis() + 5000L;
                while (!sse.connected() && System.currentTimeMillis() < deadline) {
                    Thread.sleep(25);
                }
                assertTrue(sse.connected(), "SSE stream should connect");

                HealthInfo health = client.fetchHealth();
                assertEquals("ok", health.status());
                assertTrue(health.writeEnabled());
                assertTrue(health.sseEnabled());

                // Group CRUD + parent + permission + meta + prefix + suffix
                var createdGroup = client.createGroup("vip", 50, "&aVIP", "tester", "idem-create-vip");
                assertEquals("vip", createdGroup.group().name());
                assertFalse(createdGroup.idempotentReplay());

                // Idempotent replay with same key & body
                var replayed = client.createGroup("vip", 50, "&aVIP", "tester", "idem-create-vip");
                assertTrue(replayed.idempotentReplay());
                assertEquals("vip", replayed.group().name());

                // Idempotency conflict with same key & different body
                ApiException conflict = assertThrows(ApiException.class,
                        () -> client.createGroup("vip", 99, "&aVIP", "tester", "idem-create-vip"));
                assertEquals(409, conflict.status());
                assertEquals("idempotency_conflict", conflict.errorCode());

                // SSE received group_updated
                ChangeEvent grpEvent = sseEvents.poll(3, TimeUnit.SECONDS);
                assertNotNull(grpEvent, "expected SSE event for group creation");
                assertEquals("group_updated", grpEvent.type());
                assertEquals("vip", grpEvent.group());

                client.setGroupPermission("vip", "server.fly", true, 0L, 0L, Map.of("server", "survival"), "tester", null);
                client.setGroupPrefix("vip", 50, "&a[VIP] ", 0L, 0L, Map.of(), "tester", null);
                client.setGroupMeta("vip", "color", "green", "tester", null);
                client.patchGroup("vip", 60, "&2VIP", "tester", null);

                GroupRecord fetchedVip = client.fetchGroup("vip");
                assertEquals(60, fetchedVip.weight());
                assertEquals("&2VIP", fetchedVip.displayName());

                // Track CRUD
                client.createTrack("donors", List.of("default", "vip"), "tester", null);
                assertEquals(List.of("default", "vip"), client.fetchTrack("donors").groups());

                // User CRUD + ETag 304 + batch + check + promote/demote
                UUID steveId = UUID.randomUUID();
                var ensured = client.ensureUser(steveId, "Steve", "default", true, "tester", null);
                assertTrue(ensured.created());
                assertEquals("Steve", ensured.user().username());

                TrackActionResult promoted = client.promote(steveId.toString(), "donors", "tester", null);
                assertEquals("vip", promoted.toGroup());

                SnapshotSource.FetchResult snap1 = client.fetchSnapshot(steveId, Map.of("server", "survival"), null);
                assertFalse(snap1.notModified());
                assertNotNull(snap1.etag());
                assertEquals(30, snap1.snapshot().ttlSeconds());
                assertEquals("&a[VIP] ", snap1.snapshot().user().prefix());

                SnapshotSource.FetchResult snap304 = client.fetchSnapshot(steveId, Map.of("server", "survival"), snap1.etag());
                assertTrue(snap304.notModified());

                Map<UUID, Snapshot> batchSnaps = client.fetchSnapshotsBatch(List.of(steveId), Map.of("server", "survival"));
                assertTrue(batchSnaps.containsKey(steveId));

                CheckResult check = client.check(steveId, "server.fly", Map.of("server", "survival"));
                assertEquals("true", check.value());

                client.batchUser(steveId.toString(), List.of(
                        BatchOp.permissionSet("custom.jump", true, 0L, 0L, Map.of()),
                        BatchOp.metaSet("nick", "Stevie")), "tester", null);
                UserRecord steveAfterBatch = client.fetchUser("Steve");
                assertTrue(steveAfterBatch.nodes().stream().anyMatch(n -> n.key().equals("custom.jump")));

                // Search, BulkUpdate, Logs, Catalog
                SearchResultRecord search = client.search("custom.jump");
                assertEquals(1, search.userHits().size());

                BulkUpdateSummaryRecord dryRun = client.bulkUpdate(
                        "users", "update", "permission", "custom.hop",
                        List.of(new BulkConstraintRecord("permission", "==", "custom.jump")),
                        true, "tester", null);
                assertTrue(dryRun.dryRun());
                assertEquals(1, dryRun.nodesAffected());

                assertFalse(client.fetchLogs(20, "", "", "").isEmpty());

                client.reportCatalog("survival", List.of("essentials.home", "essentials.spawn"),
                        Map.of("world", List.of("world", "world_nether")));

                // Live-Save Web Editor + CORS + Tree + Verbose
                EditorSessionResult editorSession = client.createEditorSession(
                        "tester", "sp", "all", "", "", List.of("proxy.extra"), Map.of("server", List.of("lobby")));
                assertTrue(editorSession.liveSave());
                assertTrue(editorSession.url().contains("/editor?session=" + editorSession.token()));

                HttpResponse<String> getEditor = rawHttp.send(
                        HttpRequest.newBuilder(URI.create(base + "/v1/editor/sessions/" + editorSession.token()))
                                .GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(200, getEditor.statusCode());
                assertEquals("*", getEditor.headers().firstValue("Access-Control-Allow-Origin").orElse(""));
                assertTrue(getEditor.body().contains("essentials.home"));
                assertTrue(getEditor.body().contains("world_nether"));

                // Save through ephemeral token and verify applyCode works
                String saveBody = """
                        {
                          "groups": [
                            {"name": "default", "weight": 0, "nodes": []},
                            {"name": "admin", "weight": 100, "nodes": [{"key": "*", "value": true}]},
                            {"name": "vip", "weight": 60, "nodes": [{"key": "server.fly", "value": true}]},
                            {"name": "helper", "weight": 25, "displayName": "&bHelper", "nodes": [{"key": "mod.kick", "value": true}]}
                          ],
                          "tracks": [{"name": "donors", "groups": ["default", "vip"]}],
                          "users": []
                        }
                        """;
                HttpResponse<String> saveResp = rawHttp.send(
                        HttpRequest.newBuilder(URI.create(base + "/v1/editor/sessions/" + editorSession.token() + "/save"))
                                .header("Content-Type", "application/json")
                                .POST(HttpRequest.BodyPublishers.ofString(saveBody))
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(200, saveResp.statusCode(), saveResp.body());
                assertTrue(saveResp.body().contains("\"applyCode\":\"sp_"));
                assertEquals("helper", client.fetchGroup("helper").name());

                // Extract short sp_ code and redeem via /v1/editor/applyedits
                int idx = saveResp.body().indexOf("\"applyCode\":\"") + "\"applyCode\":\"".length();
                String shortCode = saveResp.body().substring(idx, saveResp.body().indexOf('"', idx));
                EditorApplyResult applied = client.applyEditorEdits(shortCode, "tester");
                assertTrue(applied.applied());

                TreeSessionResult tree = client.createTreeSession("essentials", "tester", "sp", List.of());
                assertTrue(tree.url().contains("/tree?session=" + tree.token()));
                assertTrue(tree.count() >= 2);

                VerboseSessionResult verbose = client.createVerboseSession("tester", "sp");
                assertTrue(verbose.url().contains("/verbose?session=" + verbose.token()));

                // Reload
                assertTrue(client.triggerRemoteReload("tester", null).reloaded());
            }
        }
    }

    @Test
    void rateLimiterReturns429WithRetryAfter(@TempDir Path tempDir) throws Exception {
        HttpServerConfig cfg = new HttpServerConfig(
                "127.0.0.1:0", false, List.of(READ_TOKEN), false, List.of(),
                null, null, 30, "default", 0.01, 2, 15, 30, false, 4, "", "0.4.0");
        try (LocalPermissionManager mgr = new LocalPermissionManager(StandaloneConfig.defaults(tempDir), null);
             StonyPermsHttpServer server = new StonyPermsHttpServer(mgr, cfg, WebAssetProvider.empty())) {
            server.start();
            URI uri = URI.create("http://127.0.0.1:" + server.boundPort() + "/v1/revision");
            HttpClient http = HttpClient.newHttpClient();
            HttpRequest req = HttpRequest.newBuilder(uri)
                    .header("Authorization", "Bearer " + READ_TOKEN)
                    .GET().build();
            assertEquals(200, http.send(req, HttpResponse.BodyHandlers.ofString()).statusCode());
            assertEquals(200, http.send(req, HttpResponse.BodyHandlers.ofString()).statusCode());
            HttpResponse<String> limited = http.send(req, HttpResponse.BodyHandlers.ofString());
            assertEquals(429, limited.statusCode());
            assertEquals("1", limited.headers().firstValue("Retry-After").orElse(""));
            assertTrue(limited.body().contains("rate_limited"));
        }
    }
}
