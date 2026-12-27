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
            case "index.html" -> "<html><head></head><body><script src=\"/app.js\"></script></body></html>"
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

            for (String spaRoute : List.of("/", "/editor", "/editor/", "/verbose", "/tree", "/wiki", "/wiki/", "/wiki/group-commands", "/wiki/group-commands/")) {
                HttpResponse<String> webPage = rawHttp.send(
                        HttpRequest.newBuilder(URI.create(base + spaRoute)).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(200, webPage.statusCode(), "SPA route " + spaRoute);
                assertTrue(webPage.body().contains("window.STONYPERMS_VERSION=\"0.4.0-test\";"));
                assertEquals("nosniff", webPage.headers().firstValue("X-Content-Type-Options").orElse(""));
            }

            HttpResponse<String> badWikiAsset = rawHttp.send(
                    HttpRequest.newBuilder(URI.create(base + "/wiki/styles.css")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(404, badWikiAsset.statusCode());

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

    @Test
    void enforcesDisabledWritesDisabledSseCapacityCorsAndDelete404s(@TempDir Path tempDir) throws Exception {
        // 1. Read-only server with SSE disabled
        HttpServerConfig roCfg = new HttpServerConfig(
                "127.0.0.1:0", false, List.of(READ_TOKEN), false, List.of(),
                null, null, 30, "default", -1, -1, -1, -1, false, 1, "", "0.4.0");
        try (LocalPermissionManager mgr = new LocalPermissionManager(StandaloneConfig.defaults(tempDir.resolve("ro")), null);
             StonyPermsHttpServer srv = new StonyPermsHttpServer(mgr, roCfg, WebAssetProvider.empty())) {
            srv.start();
            URI base = URI.create("http://127.0.0.1:" + srv.boundPort());
            HttpClient http = HttpClient.newHttpClient();

            HttpResponse<String> writeDenied = http.send(
                    HttpRequest.newBuilder(URI.create(base + "/v1/groups"))
                            .header("Authorization", "Bearer " + READ_TOKEN)
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString("{\"name\":\"vip\",\"weight\":10}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(403, writeDenied.statusCode());
            assertTrue(writeDenied.body().contains("writes_disabled"));

            HttpResponse<String> sseDisabled = http.send(
                    HttpRequest.newBuilder(URI.create(base + "/v1/events"))
                            .header("Authorization", "Bearer " + READ_TOKEN)
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(503, sseDisabled.statusCode());
            assertTrue(sseDisabled.body().contains("sse_disabled"));

            HttpResponse<String> corsPreflight = http.send(
                    HttpRequest.newBuilder(URI.create(base + "/v1/editor/sessions/missing-token"))
                            .method("OPTIONS", HttpRequest.BodyPublishers.noBody())
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(204, corsPreflight.statusCode());
            assertEquals("*", corsPreflight.headers().firstValue("Access-Control-Allow-Origin").orElse(""));

            HttpResponse<String> missingSession = http.send(
                    HttpRequest.newBuilder(URI.create(base + "/v1/editor/sessions/does-not-exist"))
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(404, missingSession.statusCode());
            assertTrue(missingSession.body().contains("session_not_found"));
        }

        // 2. Full delete/track/group/SSE-capacity parity
        HttpServerConfig rwCfg = new HttpServerConfig(
                "127.0.0.1:0", false, List.of(READ_TOKEN), true, List.of(WRITE_TOKEN),
                null, null, 30, "default", -1, -1, -1, -1, true, 1, "", "0.4.0");
        try (LocalPermissionManager mgr = new LocalPermissionManager(StandaloneConfig.defaults(tempDir.resolve("rw")), null);
             StonyPermsHttpServer srv = new StonyPermsHttpServer(mgr, rwCfg, WebAssetProvider.empty())) {
            srv.start();
            URI base = URI.create("http://127.0.0.1:" + srv.boundPort());
            HttpClient http = HttpClient.newHttpClient();

            // SSE capacity cap = 1
            try (StonyPermsEventStream first = new StonyPermsEventStream(
                    base, READ_TOKEN, Duration.ofSeconds(2), 100, 1000, ignored -> {})) {
                first.start();
                long deadline = System.currentTimeMillis() + 5000L;
                while (!first.connected() && System.currentTimeMillis() < deadline) {
                    Thread.sleep(25);
                }
                assertTrue(first.connected());

                HttpResponse<String> second = http.send(
                        HttpRequest.newBuilder(URI.create(base + "/v1/events"))
                                .header("Authorization", "Bearer " + READ_TOKEN)
                                .GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(503, second.statusCode());
                assertTrue(second.body().contains("sse_capacity_exceeded"));
            }

            // Full CRUD + delete 404 parity via StonyPermsClient
            try (StonyPermsClient client = new StonyPermsClient(
                    base, READ_TOKEN, WRITE_TOKEN, Duration.ofSeconds(2), Duration.ofSeconds(5))) {
                client.createGroup("tier1", 10, "", "tester", null);
                client.createGroup("tier2", 20, "", "tester", null);
                client.addGroupParent("tier2", "tier1", ParentMode.ADD, 0L, 0L, Map.of(), "tester", null);
                client.setGroupSuffix("tier2", 5, " &7[T2]", 0L, 0L, Map.of(), "tester", null);
                client.createTrack("ladder", List.of("default", "tier1", "tier2"), "tester", null);
                client.setGroupTrack("tier2", "ladder", "tier1", Map.of(), "tester", null);
                client.clearGroupTrack("tier2", "ladder", Map.of(), "tester", null);
                client.removeGroupSuffix("tier2", 5, "tester", null);
                ApiException missingSuffix = assertThrows(ApiException.class,
                        () -> client.removeGroupSuffix("tier2", 5, "tester", null));
                assertEquals(404, missingSuffix.status());

                UUID uid = UUID.randomUUID();
                client.ensureUser(uid, "Bob", "default", true, "tester", null);
                client.setParent(uid.toString(), "tier1", ParentMode.ADD, 0L, 0L, Map.of(), false, "tester", null);
                client.setUserTrack(uid.toString(), "ladder", "tier2", Map.of(), "tester", null);
                assertEquals("tier1", client.demote(uid.toString(), "ladder", "tester", null).toGroup());
                client.clearUserTrack(uid.toString(), "ladder", Map.of(), "tester", null);
                client.setPermission(uid.toString(), "demo.node", true, 0L, 0L, Map.of(), "tester", null);
                client.unsetPermission(uid.toString(), "demo.node", Map.of(), "tester", null);
                ApiException missingNode = assertThrows(ApiException.class,
                        () -> client.unsetPermission(uid.toString(), "demo.node", Map.of(), "tester", null));
                assertEquals(404, missingNode.status());

                client.setMeta(uid.toString(), "tag", "hello", "tester", null);
                client.unsetMeta(uid.toString(), "tag", "tester", null);
                client.setPrefix(uid.toString(), 1, "[B]", 0L, 0L, Map.of(), "tester", null);
                client.removePrefix(uid.toString(), 1, "tester", null);
                client.setSuffix(uid.toString(), 1, "[S]", 0L, 0L, Map.of(), "tester", null);
                client.removeSuffix(uid.toString(), 1, "tester", null);
                assertFalse(client.fetchGroupMembers("default").isEmpty());
                assertEquals("Bob", client.fetchSnapshotByName("Bob", Map.of()).user().username());
                assertEquals(1, client.listUsers("", 0, 1).users().size());

                // Per-player color-coded permission tree session
                client.setPermission(uid.toString(), "paper.custom.fly", true, 0L, 0L, Map.of(), null, "tester", null);
                TreeSessionResult playerTree = client.createTreeSession(
                        "paper", "tester", "sp", List.of("paper.custom.fly", "paper.custom.admin"), "Bob", Map.of());
                assertEquals(2, playerTree.count());
                HttpResponse<String> playerTreeResp = HttpClient.newHttpClient().send(
                        HttpRequest.newBuilder(URI.create(base + "/v1/tree/sessions/" + playerTree.token())).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(200, playerTreeResp.statusCode());
                assertTrue(playerTreeResp.body().contains("\"targetUsername\":\"Bob\""), playerTreeResp.body());
                assertTrue(playerTreeResp.body().contains("\"paper.custom.fly\":\"true\""), playerTreeResp.body());
                assertTrue(playerTreeResp.body().contains("\"paper.custom.admin\":\"undefined\""), playerTreeResp.body());

                client.clearUser(uid.toString(), "all", "tester", null);
                client.deleteUser(uid.toString(), "tester", null);
                client.deleteTrack("ladder", "tester", null);
                client.deleteGroup("tier2", "tester", null);
                client.deleteGroup("tier1", "tester", null);
            }
        }
    }

    @Test
    void servesHttpsWhenPemCertificateAndPkcs8KeyAreConfigured(@TempDir Path tempDir) throws Exception {
        Path keystore = tempDir.resolve("test.p12");
        Process proc = new ProcessBuilder(
                "keytool", "-genkeypair", "-alias", "server",
                "-keyalg", "RSA", "-keysize", "2048", "-validity", "2",
                "-dname", "CN=localhost",
                "-ext", "san=ip:127.0.0.1,dns:localhost",
                "-keystore", keystore.toString(),
                "-storetype", "PKCS12",
                "-storepass", "changeit")
                .redirectErrorStream(true)
                .start();
        String output = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, proc.waitFor(), "keytool failed: " + output);

        java.security.KeyStore ks = java.security.KeyStore.getInstance("PKCS12");
        try (var in = java.nio.file.Files.newInputStream(keystore)) {
            ks.load(in, "changeit".toCharArray());
        }
        java.security.cert.Certificate cert = ks.getCertificate("server");
        java.security.PrivateKey key = (java.security.PrivateKey) ks.getKey("server", "changeit".toCharArray());

        Path certPem = tempDir.resolve("cert.pem");
        Path keyPem = tempDir.resolve("key.pem");
        java.nio.file.Files.writeString(certPem,
                "-----BEGIN CERTIFICATE-----\n"
                        + java.util.Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.UTF_8))
                                .encodeToString(cert.getEncoded())
                        + "\n-----END CERTIFICATE-----\n",
                StandardCharsets.UTF_8);
        java.nio.file.Files.writeString(keyPem,
                "-----BEGIN PRIVATE KEY-----\n"
                        + java.util.Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.UTF_8))
                                .encodeToString(key.getEncoded())
                        + "\n-----END PRIVATE KEY-----\n",
                StandardCharsets.UTF_8);

        HttpServerConfig tlsCfg = new HttpServerConfig(
                "127.0.0.1:0", false, List.of(READ_TOKEN), false, List.of(),
                certPem, keyPem, 30, "default", -1, -1, -1, -1, false, 4, "", "0.4.0");
        try (LocalPermissionManager mgr = new LocalPermissionManager(StandaloneConfig.defaults(tempDir.resolve("data")), null);
             StonyPermsHttpServer srv = new StonyPermsHttpServer(mgr, tlsCfg, WebAssetProvider.empty())) {
            srv.start();
            assertTrue(srv.publicBaseUrl().startsWith("https://"));

            javax.net.ssl.TrustManagerFactory tmf = javax.net.ssl.TrustManagerFactory.getInstance(
                    javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm());
            tmf.init(ks);
            javax.net.ssl.SSLContext clientSsl = javax.net.ssl.SSLContext.getInstance("TLS");
            clientSsl.init(null, tmf.getTrustManagers(), null);

            HttpClient httpsClient = HttpClient.newBuilder().sslContext(clientSsl).build();
            HttpResponse<String> resp = httpsClient.send(
                    HttpRequest.newBuilder(URI.create("https://127.0.0.1:" + srv.boundPort() + "/healthz"))
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, resp.statusCode());
            assertTrue(resp.body().contains("\"ok\""));
        }
    }

    @Test
    void doesNotSetMaxRspTimeAndPreservesPlusInPathAndValidatesBatchAndReturnsBatchEtag(@TempDir Path tempDir)
            throws Exception {
        HttpServerConfig cfg = new HttpServerConfig(
                "127.0.0.1:0", false, List.of(READ_TOKEN), true, List.of(WRITE_TOKEN),
                null, null, 30, "default", -1, -1, -1, -1, true, 8, "", "0.4.0");
        try (LocalPermissionManager mgr = new LocalPermissionManager(StandaloneConfig.defaults(tempDir.resolve("hub")), null);
             StonyPermsHttpServer srv = new StonyPermsHttpServer(mgr, cfg, WebAssetProvider.empty())) {
            srv.start();
            org.junit.jupiter.api.Assertions.assertNull(
                    System.getProperty("sun.net.httpserver.maxRspTime"),
                    "maxRspTime must not be set globally because it kills SSE streams at 15s");

            URI base = URI.create("http://127.0.0.1:" + srv.boundPort());
            HttpClient http = HttpClient.newHttpClient();

            // Literal '+' in group name must not be converted to space by path decoder
            HttpResponse<String> createPlus = http.send(
                    HttpRequest.newBuilder(URI.create(base + "/v1/groups"))
                            .header("Authorization", "Bearer " + WRITE_TOKEN)
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString("{\"name\":\"vip+\",\"weight\":55}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(201, createPlus.statusCode(), createPlus.body());
            HttpResponse<String> getPlus = http.send(
                    HttpRequest.newBuilder(URI.create(base + "/v1/groups/vip+"))
                            .header("Authorization", "Bearer " + READ_TOKEN)
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, getPlus.statusCode(), getPlus.body());
            assertTrue(getPlus.body().contains("\"vip+\""));

            // POST /v1/players/batch returns X-StonyPerms-Generation and ETag
            UUID uid = UUID.randomUUID();
            HttpResponse<String> batchResp = http.send(
                    HttpRequest.newBuilder(URI.create(base + "/v1/players/batch"))
                            .header("Authorization", "Bearer " + READ_TOKEN)
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString("{\"uuids\":[\"" + uid + "\"]}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, batchResp.statusCode(), batchResp.body());
            assertTrue(batchResp.headers().firstValue("X-StonyPerms-Generation").isPresent());
            assertTrue(batchResp.headers().firstValue("ETag").orElse("").startsWith("\"sp-"));

            // Strict batchUser validations
            String baseUserPath = base + "/v1/users/" + uid + "/batch";
            HttpResponse<String> badBool = http.send(
                    HttpRequest.newBuilder(URI.create(baseUserPath))
                            .header("Authorization", "Bearer " + WRITE_TOKEN)
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(
                                    "{\"operations\":[{\"op\":\"permission_set\",\"key\":\"test.perm\",\"value\":\"yes\"}]}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(400, badBool.statusCode(), badBool.body());
            assertTrue(badBool.body().contains("invalid_batch"));

            HttpResponse<String> badMeta = http.send(
                    HttpRequest.newBuilder(URI.create(baseUserPath))
                            .header("Authorization", "Bearer " + WRITE_TOKEN)
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(
                                    "{\"operations\":[{\"op\":\"meta_set\",\"key\":\"score\",\"value\":42}]}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(400, badMeta.statusCode(), badMeta.body());
            assertTrue(badMeta.body().contains("invalid_meta_value"));

            HttpResponse<String> badExpiry = http.send(
                    HttpRequest.newBuilder(URI.create(baseUserPath))
                            .header("Authorization", "Bearer " + WRITE_TOKEN)
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(
                                    "{\"operations\":[{\"op\":\"permission_set\",\"key\":\"test.perm\",\"value\":true,\"durationSeconds\":-5}]}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(400, badExpiry.statusCode(), badExpiry.body());
            assertTrue(badExpiry.body().contains("invalid_expiry"));

            // Context-scoped parent_set leaves global parent & primaryGroup intact; primary_group_set adds global parent
            mgr.createGroup("builder", 20, "", "admin");
            HttpResponse<String> goodBatch = http.send(
                    HttpRequest.newBuilder(URI.create(baseUserPath))
                            .header("Authorization", "Bearer " + WRITE_TOKEN)
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString("""
                                    {"operations":[
                                      {"op":"primary_group_set","group":"vip+"},
                                      {"op":"parent_set","group":"builder","contexts":{"server":"creative"}}
                                    ]}"""))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, goodBatch.statusCode(), goodBatch.body());
            var updated = mgr.fetchUser(uid.toString());
            assertEquals("vip+", updated.primaryGroup());
            assertTrue(updated.parents().stream().anyMatch(p -> p.group().equals("vip+") && p.contexts().isEmpty()));
            assertTrue(updated.parents().stream().anyMatch(p -> p.group().equals("builder") && "creative".equals(p.contexts().get("server"))));
        }
    }
}
