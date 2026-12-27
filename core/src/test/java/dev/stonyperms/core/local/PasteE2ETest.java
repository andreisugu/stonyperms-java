package dev.stonyperms.core.local;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.stonyperms.core.ApiException;
import dev.stonyperms.core.EditorApplyResult;
import dev.stonyperms.core.EditorSessionResult;
import dev.stonyperms.core.GroupRecord;
import dev.stonyperms.core.TreeSessionResult;
import dev.stonyperms.core.VerboseSessionResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PasteE2ETest {

    private static final Gson GSON = new Gson();
    private static final HexFormat HEX = HexFormat.of();

    private static final class SpecFile {
        int schemaVersion;
        String format;
        int version;
        List<PositiveVector> vectors;
        List<NegativeVector> negative;
    }

    private static final class PositiveVector {
        String name;
        int purpose;
        String purposeName;
        String pasteId;
        String keyBase64Url;
        String nonceHex;
        String plaintextJson;
        String gzipHex;
        String envelopeBase64Url;
        String envelopeHex;
        String browserFragment;
        String applyCode;
    }

    private static final class NegativeVector {
        String name;
        int expectedPurpose;
        String keyBase64Url;
        String envelopeHex;
        String reason;
    }

    private static SpecFile loadSpec() throws IOException {
        try (InputStream in = PasteE2ETest.class.getClassLoader()
                .getResourceAsStream("spec/conformance/paste_e2e.json")) {
            assertNotNull(in, "missing spec/conformance/paste_e2e.json test resource");
            String json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            return GSON.fromJson(json, SpecFile.class);
        }
    }

    @Test
    void verifiesAllPositiveConformanceVectors() throws Exception {
        SpecFile spec = loadSpec();
        assertEquals("SP1E", spec.format);
        assertEquals(1, spec.version);
        assertFalse(spec.vectors.isEmpty());

        for (PositiveVector v : spec.vectors) {
            byte purpose = (byte) v.purpose;
            byte[] key = PasteE2E.decodeKeyBase64Url(v.keyBase64Url);
            byte[] nonce = HEX.parseHex(v.nonceHex);
            byte[] expectedPlain = v.plaintextJson.getBytes(StandardCharsets.UTF_8);
            byte[] envHex = HEX.parseHex(v.envelopeHex);
            byte[] envB64 = Base64.getUrlDecoder().decode(v.envelopeBase64Url);
            assertArrayEquals(envHex, envB64, v.name + ": hex and base64url envelopes must match");

            int maxJson = purpose == PasteE2E.PURPOSE_EDITOR_APPLY
                    ? PasteE2E.MAX_APPLY_JSON_BYTES : PasteE2E.MAX_SESSION_JSON_BYTES;

            byte[] opened = PasteE2E.open(envHex, key, purpose, maxJson);
            assertArrayEquals(expectedPlain, opened, v.name + ": open(envelope) plaintext mismatch");

            PasteE2E.SealedPaste resealed = PasteE2E.sealWithKeyAndNonce(purpose, key, nonce, expectedPlain);
            assertEquals(v.keyBase64Url, resealed.keyBase64Url(), v.name + ": key mismatch");
            assertEquals('S', resealed.envelope()[0]);
            assertEquals('P', resealed.envelope()[1]);
            assertEquals('1', resealed.envelope()[2]);
            assertEquals('E', resealed.envelope()[3]);
            assertEquals(PasteE2E.VERSION, resealed.envelope()[4]);
            assertEquals(purpose, resealed.envelope()[5]);
            assertArrayEquals(nonce, Arrays.copyOfRange(resealed.envelope(), 6, 18), v.name + ": nonce header mismatch");
            assertArrayEquals(expectedPlain, PasteE2E.open(resealed.envelope(), key, purpose, maxJson),
                    v.name + ": roundtrip mismatch");

            if (v.browserFragment != null) {
                String route = switch (purpose) {
                    case PasteE2E.PURPOSE_EDITOR_SESSION -> "editor";
                    case PasteE2E.PURPOSE_TREE_SESSION -> "tree";
                    case PasteE2E.PURPOSE_VERBOSE_SESSION -> "verbose";
                    default -> throw new AssertionError("unexpected session purpose: " + purpose);
                };
                String built = PasteE2E.buildBrowserUrl(
                        StandaloneConfig.DEFAULT_WEB_URL, route, v.pasteId, v.keyBase64Url,
                        PasteE2E.DEFAULT_PUBLIC_PASTE_URL);
                assertTrue(built.endsWith(v.browserFragment),
                        v.name + ": expected fragment " + v.browserFragment + " in " + built);
                assertFalse(built.contains("&relay="),
                        v.name + ": default relay must not emit &relay=");
            }

            if (v.applyCode != null) {
                Optional<PasteE2E.ParsedPasteCode> parsed = PasteE2E.parseApplyCode(v.applyCode);
                assertTrue(parsed.isPresent(), v.name + ": parseApplyCode must accept " + v.applyCode);
                assertEquals(v.pasteId, parsed.get().id(), v.name + ": apply id mismatch");
                assertArrayEquals(key, parsed.get().key(), v.name + ": apply key mismatch");
            }
        }
    }

    @Test
    void rejectsAllNegativeConformanceVectors() throws Exception {
        SpecFile spec = loadSpec();
        assertFalse(spec.negative.isEmpty());

        for (NegativeVector n : spec.negative) {
            byte[] key = PasteE2E.decodeKeyBase64Url(n.keyBase64Url);
            byte[] env = HEX.parseHex(n.envelopeHex);
            assertThrows(IllegalArgumentException.class,
                    () -> PasteE2E.open(env, key, (byte) n.expectedPurpose, PasteE2E.MAX_SESSION_JSON_BYTES),
                    n.name + " should fail: " + n.reason);
        }
    }

    @Test
    void validatesKeysApplyCodesUrlsAndSizeCaps() throws Exception {
        String validKey = "EBceJSwzOkFIT1ZdZGtyeYCHjpWco6qxuL_GzdTb4uk";
        assertEquals(32, PasteE2E.decodeKeyBase64Url(validKey).length);

        // Reject padding, wrong length, bad chars, and non-canonical trailing bits
        for (String badKey : List.of(
                "",
                validKey + "=",
                validKey.substring(0, 42),
                validKey + "A",
                validKey.replace('_', '/'),
                "EBceJSwzOkFIT1ZdZGtyeYCHjpWco6qxuL_GzdTb4ul" // non-canonical trailing bits
        )) {
            assertThrows(IllegalArgumentException.class, () -> PasteE2E.decodeKeyBase64Url(badKey),
                    "Should reject key: " + badKey);
        }

        // Strict apply code parsing (with leading/trailing whitespace trimmed)
        assertTrue(PasteE2E.parseApplyCode("p1_Ab3xK9mQ2pLw." + validKey).isPresent());
        Optional<PasteE2E.ParsedPasteCode> trimmedCode =
                PasteE2E.parseApplyCode("  \t p1_Ab3xK9mQ2pLw." + validKey + " \r\n");
        assertTrue(trimmedCode.isPresent());
        assertEquals("Ab3xK9mQ2pLw", trimmedCode.get().id());
        assertTrue(PasteE2E.parseApplyCode("p1_short12." + validKey).isEmpty()); // 7 chars < 8
        assertTrue(PasteE2E.parseApplyCode("p1_" + "a".repeat(33) + "." + validKey).isEmpty()); // 33 > 32
        assertTrue(PasteE2E.parseApplyCode("sp_Ab3xK9mQ2pLw." + validKey).isEmpty());
        assertTrue(PasteE2E.parseApplyCode("p1_Ab3xK9mQ2pLw." + validKey + "=").isEmpty());
        assertTrue(PasteE2E.parseApplyCode("p1_Ab3x K9mQ2pLw." + validKey).isEmpty());
        assertTrue(PasteE2E.parseApplyCode("p1_bad!id123." + validKey).isEmpty());
        assertTrue(PasteE2E.parseApplyCode("p1_Ab3xK9mQ2pLw.EBceJSwzOkFIT1ZdZGtyeYCHjpWco6qxuL_GzdTb4ul").isEmpty());
        assertTrue(PasteE2E.parseApplyCode(null).isEmpty());

        // URL normalization
        assertEquals("", PasteE2E.normalizePasteUrl(null));
        assertEquals("", PasteE2E.normalizePasteUrl(""));
        assertEquals("", PasteE2E.normalizePasteUrl("   "));
        assertEquals("", PasteE2E.normalizePasteUrl("disabled"));
        assertEquals("", PasteE2E.normalizePasteUrl("NONE"));
        assertEquals("", PasteE2E.normalizePasteUrl("Off"));
        assertEquals("https://paste.example.com", PasteE2E.normalizePasteUrl("https://paste.example.com///"));
        assertEquals("https://example.com/a@b", PasteE2E.normalizePasteUrl("https://example.com/a@b"));
        assertEquals("https://paste.example.com/@user", PasteE2E.normalizePasteUrl("https://paste.example.com/@user/"));
        assertEquals("https://EXAMPLE.COM", PasteE2E.normalizePasteUrl("HTTPS://EXAMPLE.COM/"));
        assertEquals("http://127.0.0.1:8787", PasteE2E.normalizePasteUrl("http://127.0.0.1:8787/"));
        assertEquals("http://localhost:8787", PasteE2E.normalizePasteUrl("http://localhost:8787"));
        assertEquals("http://[::1]:8787", PasteE2E.normalizePasteUrl("http://[::1]:8787/"));

        for (String badUrl : List.of(
                "http://paste.example.com",
                "http://127.0.0.2:8787",
                "ftp://paste.example.com",
                "javascript:alert(1)",
                "https://user:pass@paste.example.com",
                "https://user@paste.example.com",
                "https://@paste.example.com",
                "https://paste.example.com?leak=1",
                "https://paste.example.com#frag",
                "https://example.com:",
                "https://example.com:/path",
                "https://[::1]:",
                "https://paste.example.com:0",
                "https://paste.example.com:99999",
                "https://paste.example.com\\evil",
                "\thttps://paste.example.com",
                "\u0000https://paste.example.com",
                "https://paste.example.com\u007f",
                "https://paste.example.com\r\n",
                "https://example.com\u00A0",
                "\u00A0https://example.com",
                "https://exa\u00A0mple.com",
                "https://example.com\u0085"
        )) {
            assertThrows(IllegalArgumentException.class, () -> PasteE2E.normalizePasteUrl(badUrl),
                    "Should reject URL: " + badUrl);
        }

        // buildBrowserUrl omits relay for default (ignoring trailing slash), includes encoded relay for custom
        String defaultUrl = PasteE2E.buildBrowserUrl(
                "https://web.example.com/", "/editor", "Ab3xK9mQ2pLw", validKey,
                PasteE2E.DEFAULT_PUBLIC_PASTE_URL + "/");
        assertEquals("https://web.example.com/editor#p=Ab3xK9mQ2pLw." + validKey, defaultUrl);

        String customUrl = PasteE2E.buildBrowserUrl(
                "https://web.example.com", "tree", "Ab3xK9mQ2pLw", validKey,
                "https://relay.example.com:8443/");
        assertEquals("https://web.example.com/tree#p=Ab3xK9mQ2pLw." + validKey
                + "&relay=https%3A%2F%2Frelay.example.com%3A8443", customUrl);

        // Invalid UTF-8 inside a valid AES-GCM gzipped envelope must be rejected
        byte[] badUtf8 = new byte[]{(byte) 0xFF, (byte) 0xFE, (byte) 0x80};
        PasteE2E.SealedPaste badUtf8Sealed = PasteE2E.seal(PasteE2E.PURPOSE_EDITOR_APPLY, badUtf8);
        byte[] badUtf8Key = PasteE2E.decodeKeyBase64Url(badUtf8Sealed.keyBase64Url());
        IllegalArgumentException utf8Err = assertThrows(IllegalArgumentException.class,
                () -> PasteE2E.open(badUtf8Sealed.envelope(), badUtf8Key, PasteE2E.PURPOSE_EDITOR_APPLY, 1024));
        assertTrue(utf8Err.getMessage().contains("UTF-8"));

        // Bounded gunzip cap
        byte[] largeJson = ("{\"data\":\"" + "x".repeat(4096) + "\"}").getBytes(StandardCharsets.UTF_8);
        PasteE2E.SealedPaste sealed = PasteE2E.seal(PasteE2E.PURPOSE_EDITOR_APPLY, largeJson);
        byte[] key = PasteE2E.decodeKeyBase64Url(sealed.keyBase64Url());
        assertThrows(IllegalArgumentException.class,
                () -> PasteE2E.open(sealed.envelope(), key, PasteE2E.PURPOSE_EDITOR_APPLY, 128));
        assertArrayEquals(largeJson,
                PasteE2E.open(sealed.envelope(), key, PasteE2E.PURPOSE_EDITOR_APPLY, 8192));
    }

    @Test
    void localManagerUploadsEncryptedSessionsAndAppliesP1EditsWithDelete(@TempDir Path tempDir) throws Exception {
        MockPasteRelay relay = MockPasteRelay.start();
        try {
            StandaloneConfig cfg = new StandaloneConfig(
                    "json", tempDir, DatabaseConfig.defaults(), "default", "stored",
                    StandaloneConfig.StackConfig.defaults(), true, "https://web.example.com", 60L,
                    relay.baseUrl());
            try (LocalPermissionManager mgr = new LocalPermissionManager(cfg, null)) {
                mgr.createGroup("vip", 30, "", "admin");

                // 1. Editor session (with target query preserved before #p=)
                EditorSessionResult editor = mgr.createEditorSession(
                        "Console", "sp", "group", "vip", "", List.of("custom.perm"), Map.of());
                assertFalse(editor.liveSave());
                assertTrue(editor.url().startsWith("https://web.example.com/editor?target=group%3Avip#p="),
                        "unexpected editor URL: " + editor.url());
                assertTrue(editor.url().contains("&relay="));
                byte[] editorJson = decryptFromUrl(relay, editor.url(), PasteE2E.PURPOSE_EDITOR_SESSION,
                        PasteE2E.MAX_SESSION_JSON_BYTES);
                JsonObject editorObj = JsonParser.parseString(new String(editorJson, StandardCharsets.UTF_8)).getAsJsonObject();
                assertEquals(editor.token(), editorObj.get("token").getAsString(), "paste mode must include session token");
                assertFalse(editorObj.getAsJsonObject("metadata").get("liveSave").getAsBoolean());
                assertTrue(editorObj.has("groups"));
                assertTrue(editorObj.has("knownPermissions"));

                // 2. Tree session
                TreeSessionResult tree = mgr.createTreeSession(".", "Console", "sp", List.of("tree.node"));
                assertTrue(tree.url().startsWith("https://web.example.com/tree#p="));
                byte[] treeJson = decryptFromUrl(relay, tree.url(), PasteE2E.PURPOSE_TREE_SESSION,
                        PasteE2E.MAX_SESSION_JSON_BYTES);
                JsonObject treeObj = JsonParser.parseString(new String(treeJson, StandardCharsets.UTF_8)).getAsJsonObject();
                assertTrue(treeObj.getAsJsonArray("permissions").toString().contains("tree.node"));

                // 3. Verbose session
                mgr.engine().startVerboseRecording("Console", "", "");
                mgr.engine().recordCheck("Steve", "chat.color", dev.stonyperms.core.Tri.TRUE, "group:vip");
                VerboseSessionResult verbose = mgr.createVerboseSessionStoppingRecording("Console", "sp");
                assertTrue(verbose.url().startsWith("https://web.example.com/verbose#p="));
                byte[] verboseJson = decryptFromUrl(relay, verbose.url(), PasteE2E.PURPOSE_VERBOSE_SESSION,
                        PasteE2E.MAX_SESSION_JSON_BYTES);
                JsonObject verboseObj = JsonParser.parseString(new String(verboseJson, StandardCharsets.UTF_8)).getAsJsonObject();
                assertEquals(1, verboseObj.getAsJsonArray("entries").size());

                // 4. applyEditorCode with p1_... fetches, decrypts (0x02), applies, and DELETEs
                String applyJson = """
                        {"groups":[{"name":"builder","weight":50,"nodes":[{"key":"build.use","value":true}]}],"actor":"Steve"}
                        """;
                PasteE2E.SealedPaste applySealed = PasteE2E.seal(
                        PasteE2E.PURPOSE_EDITOR_APPLY, applyJson.getBytes(StandardCharsets.UTF_8));
                String applyId = "ApplyId12345";
                relay.blobs.put(applyId, applySealed.envelope());
                CountDownLatch deleteLatch = new CountDownLatch(1);
                relay.deleteLatch = deleteLatch;

                EditorApplyResult applied = mgr.applyEditorCode("p1_" + applyId + "." + applySealed.keyBase64Url(), "");
                assertEquals(1, applied.groupsUpdated());
                GroupRecord builder = mgr.fetchGroup("builder");
                assertEquals(50, builder.weight());
                assertTrue(deleteLatch.await(5, TimeUnit.SECONDS), "expected async DELETE /v1/pastes/" + applyId);
                assertTrue(relay.deletedIds.contains(applyId), "expected DELETE /v1/pastes/" + applyId);
                assertFalse(relay.blobs.containsKey(applyId));

                // 5. Purpose mismatch (editor-session 0x01 blob passed to p1_ apply expecting 0x02) must fail and NOT delete
                String sessionId = extractPasteId(editor.url());
                String sessionKey = extractPasteKey(editor.url());
                ApiException mismatch = assertThrows(ApiException.class,
                        () -> mgr.applyEditorCode("p1_" + sessionId + "." + sessionKey, "Steve"));
                assertEquals(400, mismatch.status());
                assertFalse(relay.deletedIds.contains(sessionId), "must not DELETE blob on purpose mismatch");
                assertTrue(relay.blobs.containsKey(sessionId));
            }
        } finally {
            relay.close();
        }
    }

    @Test
    void relayClientRejectsRedirectsAndOversizedBodies() throws Exception {
        MockPasteRelay relay = MockPasteRelay.start();
        try {
            PasteRelayClient client = new PasteRelayClient(Duration.ofSeconds(3), Duration.ofSeconds(2));
            byte[] key = new byte[PasteE2E.KEY_LEN];
            new SecureRandom().nextBytes(key);

            relay.redirectMode = true;
            ApiException uploadRedirect = assertThrows(ApiException.class,
                    () -> client.upload(relay.baseUrl(), PasteE2E.PURPOSE_EDITOR_SESSION, "{}".getBytes(StandardCharsets.UTF_8)));
            assertEquals(502, uploadRedirect.status());
            assertEquals("paste_relay_error", uploadRedirect.errorCode());
            ApiException downloadRedirect = assertThrows(ApiException.class,
                    () -> client.download(relay.baseUrl(), "Ab3xK9mQ2pLw", key,
                            PasteE2E.PURPOSE_EDITOR_APPLY, PasteE2E.MAX_APPLY_JSON_BYTES));
            assertEquals(502, downloadRedirect.status());
            assertEquals("paste_relay_error", downloadRedirect.errorCode());

            // Non-201 upload response (e.g. 200 OK) must be rejected
            relay.redirectMode = false;
            relay.uploadStatus = 200;
            ApiException uploadNotCreated = assertThrows(ApiException.class,
                    () -> client.upload(relay.baseUrl(), PasteE2E.PURPOSE_EDITOR_SESSION, "{}".getBytes(StandardCharsets.UTF_8)));
            assertEquals(502, uploadNotCreated.status());
            assertEquals("paste_relay_error", uploadNotCreated.errorCode());
            relay.uploadStatus = 0;

            // Oversized download response (> MAX_CIPHERTEXT_BYTES)
            relay.oversizedId = "TooBig123456";
            ApiException oversized = assertThrows(ApiException.class,
                    () -> client.download(relay.baseUrl(), "TooBig123456", key,
                            PasteE2E.PURPOSE_EDITOR_APPLY, PasteE2E.MAX_APPLY_JSON_BYTES));
            assertEquals(400, oversized.status());
            assertEquals("payload_too_large", oversized.errorCode());
        } finally {
            relay.close();
        }
    }

    @Test
    void relayClientAbortsSlowDripBodyAtWallClockDeadline() throws Exception {
        MockPasteRelay relay = MockPasteRelay.start();
        relay.slowDripId = "SlowDrip1234";
        try {
            PasteRelayClient client = new PasteRelayClient(Duration.ofMillis(400), Duration.ofSeconds(1));
            byte[] key = new byte[PasteE2E.KEY_LEN];
            new SecureRandom().nextBytes(key);
            long startNs = System.nanoTime();
            ApiException timeout = assertThrows(ApiException.class,
                    () -> client.download(relay.baseUrl(), "SlowDrip1234", key,
                            PasteE2E.PURPOSE_EDITOR_APPLY, PasteE2E.MAX_APPLY_JSON_BYTES));
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
            assertEquals(502, timeout.status());
            assertEquals("paste_relay_error", timeout.errorCode());
            assertTrue(elapsedMs < 2500L, "slow-drip body read was not aborted promptly: " + elapsedMs + " ms");
        } finally {
            relay.close();
        }
    }

    @Test
    void non201UploadTriggersFallbackAndOversizedFallbackFailsActionably(@TempDir Path tempDir) throws Exception {
        // 1. Relay returns HTTP 200 instead of 201 on POST /v1/pastes -> triggers fallback to #data=sp1_...
        MockPasteRelay relay200 = MockPasteRelay.start();
        relay200.uploadStatus = 200;
        try {
            StandaloneConfig cfg = new StandaloneConfig(
                    "json", tempDir.resolve("non201"), DatabaseConfig.defaults(), "default", "stored",
                    StandaloneConfig.StackConfig.defaults(), true, "https://web.example.com", 60L,
                    relay200.baseUrl());
            try (LocalPermissionManager mgr = new LocalPermissionManager(cfg, null)) {
                EditorSessionResult editor = mgr.createEditorSession("Console", "sp", "", "", "", List.of(), Map.of());
                assertTrue(editor.url().contains("#data=sp1_"), "expected fallback after HTTP 200 upload, got " + editor.url());
            }
        } finally {
            relay200.close();
        }

        // 2. Oversized (> 64 KiB) snapshot with relay disabled throws portable_payload_too_large (413)
        StandaloneConfig disabledCfg = new StandaloneConfig(
                "json", tempDir.resolve("oversized"), DatabaseConfig.defaults(), "default", "stored",
                StandaloneConfig.StackConfig.defaults(), true, "https://web.example.com", 60L,
                "disabled");
        try (LocalPermissionManager mgr = new LocalPermissionManager(disabledCfg, null)) {
            List<String> bigPerms = new java.util.ArrayList<>();
            for (int i = 0; i < 2000; i++) {
                bigPerms.add("example.plugin.permission.node.number." + i + ".extra_padding_to_exceed_limit");
            }
            ApiException tooLargeTree = assertThrows(ApiException.class,
                    () -> mgr.createTreeSession(".", "Console", "sp", bigPerms));
            assertEquals(413, tooLargeTree.status());
            assertEquals("portable_payload_too_large", tooLargeTree.errorCode());
            assertTrue(tooLargeTree.getMessage().contains("web_paste_url"));
            assertTrue(tooLargeTree.getMessage().contains("filter"));

            // Also verify editor fallback exceeds 64 KiB when many groups exist
            for (int i = 0; i < 600; i++) {
                mgr.createGroup("grp_" + i, i, "Display name padding " + "x".repeat(60), "Console");
            }
            ApiException tooLargeEditor = assertThrows(ApiException.class,
                    () -> mgr.createEditorSession("Console", "sp", "", "", "", List.of(), Map.of()));
            assertEquals(413, tooLargeEditor.status());
            assertEquals("portable_payload_too_large", tooLargeEditor.errorCode());
        }
    }

    @Test
    void fallsBackToInlineDataOnRelayErrorsAndSkipsNetworkWhenDisabled(@TempDir Path tempDir) throws Exception {
        // 1. Relay returns HTTP 500 -> graceful fallback to #data=sp1_...
        MockPasteRelay failingRelay = MockPasteRelay.start();
        failingRelay.errorStatus = 500;
        try {
            StandaloneConfig cfg = new StandaloneConfig(
                    "json", tempDir.resolve("err"), DatabaseConfig.defaults(), "default", "stored",
                    StandaloneConfig.StackConfig.defaults(), true, "https://web.example.com", 60L,
                    failingRelay.baseUrl());
            try (LocalPermissionManager mgr = new LocalPermissionManager(cfg, null)) {
                EditorSessionResult editor = mgr.createEditorSession("Console", "sp", "", "", "", List.of(), Map.of());
                assertTrue(editor.url().contains("#data=sp1_"), "expected fallback #data=sp1_, got " + editor.url());
                TreeSessionResult tree = mgr.createTreeSession(".", "Console", "sp", List.of());
                assertTrue(tree.url().contains("#data=sp1_"));
                VerboseSessionResult verbose = mgr.createVerboseSession("Console", "sp");
                assertTrue(verbose.url().contains("#data=sp1_"));
            }
        } finally {
            failingRelay.close();
        }

        // 2. Disabled web_paste_url = "" skips network completely and rejects p1_ codes
        MockPasteRelay unusedRelay = MockPasteRelay.start();
        try {
            StandaloneConfig disabledCfg = new StandaloneConfig(
                    "json", tempDir.resolve("off"), DatabaseConfig.defaults(), "default", "stored",
                    StandaloneConfig.StackConfig.defaults(), true, "https://web.example.com", 60L,
                    "disabled");
            assertEquals("", disabledCfg.webPasteUrl());
            try (LocalPermissionManager mgr = new LocalPermissionManager(disabledCfg, null)) {
                EditorSessionResult editor = mgr.createEditorSession("Console", "sp", "", "", "", List.of(), Map.of());
                assertTrue(editor.url().contains("#data=sp1_"));
                TreeSessionResult tree = mgr.createTreeSession(".", "Console", "sp", List.of());
                assertTrue(tree.url().contains("#data=sp1_"));
                VerboseSessionResult verbose = mgr.createVerboseSession("Console", "sp");
                assertTrue(verbose.url().contains("#data=sp1_"));

                String validKey = "EBceJSwzOkFIT1ZdZGtyeYCHjpWco6qxuL_GzdTb4uk";
                ApiException disabled = assertThrows(ApiException.class,
                        () -> mgr.applyEditorCode("p1_Ab3xK9mQ2pLw." + validKey, "Steve"));
                assertEquals("paste_relay_disabled", disabled.errorCode());
                assertEquals(0, unusedRelay.requestCount.get(), "disabled relay must make zero HTTP requests");
            }
        } finally {
            unusedRelay.close();
        }
    }

    @Test
    void subscriberCancelsOnTimeoutBeforeOnSubscribeAndNonExpectedStatusDoesNotDrain() throws Exception {
        // 1. Unit test: cancel() called before onSubscribe() must cancel subscription without calling request()
        PasteRelayClient.BoundedByteArraySubscriber bounded = new PasteRelayClient.BoundedByteArraySubscriber(1024);
        AtomicInteger boundedRequested = new AtomicInteger();
        AtomicInteger boundedCancelled = new AtomicInteger();
        bounded.cancel();
        bounded.onSubscribe(new java.util.concurrent.Flow.Subscription() {
            @Override
            public void request(long n) {
                boundedRequested.incrementAndGet();
            }

            @Override
            public void cancel() {
                boundedCancelled.incrementAndGet();
            }
        });
        assertEquals(0, boundedRequested.get(), "cancelled subscriber must never call request()");
        assertEquals(1, boundedCancelled.get(), "cancelled subscriber must cancel subscription onSubscribe");
        assertArrayEquals(new byte[0], bounded.getBody().toCompletableFuture().get(1, TimeUnit.SECONDS));

        // 2. Unit test: CancelImmediatelySubscriber cancels onSubscribe and completes with empty bytes
        PasteRelayClient.CancelImmediatelySubscriber cancelSub = new PasteRelayClient.CancelImmediatelySubscriber();
        AtomicInteger cancelRequested = new AtomicInteger();
        AtomicInteger cancelCancelled = new AtomicInteger();
        cancelSub.onSubscribe(new java.util.concurrent.Flow.Subscription() {
            @Override
            public void request(long n) {
                cancelRequested.incrementAndGet();
            }

            @Override
            public void cancel() {
                cancelCancelled.incrementAndGet();
            }
        });
        assertEquals(0, cancelRequested.get(), "CancelImmediatelySubscriber must never call request()");
        assertEquals(1, cancelCancelled.get(), "CancelImmediatelySubscriber must cancel subscription onSubscribe");
        assertArrayEquals(new byte[0], cancelSub.getBody().toCompletableFuture().get(1, TimeUnit.SECONDS));

        // 3. Integration test: huge 302 and 500 bodies must not be drained by PasteRelayClient
        final int totalBombBytes = 32 * 1024 * 1024;
        for (int status : new int[]{302, 500}) {
            MockPasteRelay relay = MockPasteRelay.start();
            relay.largeErrorStatus = status;
            relay.largeErrorBytes = totalBombBytes;
            try (PasteRelayClient client = new PasteRelayClient(Duration.ofSeconds(3), Duration.ofSeconds(1))) {
                byte[] key = new byte[PasteE2E.KEY_LEN];
                new SecureRandom().nextBytes(key);
                ApiException err = assertThrows(ApiException.class,
                        () -> client.download(relay.baseUrl(), "BombBody1234", key,
                                PasteE2E.PURPOSE_EDITOR_APPLY, PasteE2E.MAX_APPLY_JSON_BYTES));
                assertEquals(502, err.status());
                assertEquals("paste_relay_error", err.errorCode());
                assertTrue(relay.largeErrorBytesWritten.get() < totalBombBytes,
                        "HTTP " + status + " body should not be fully drained; wrote "
                                + relay.largeErrorBytesWritten.get() + " of " + totalBombBytes + " bytes");
            } finally {
                relay.close();
            }
        }
    }

    @Test
    void localManagerCloseClosesPasteRelayHttpClient(@TempDir Path tempDir) throws Exception {
        MockPasteRelay relay = MockPasteRelay.start();
        try {
            java.util.Set<String> before = selectorManagerThreadNames();
            StandaloneConfig cfg = new StandaloneConfig(
                    "json", tempDir.resolve("close-test"), DatabaseConfig.defaults(), "default", "stored",
                    StandaloneConfig.StackConfig.defaults(), true, "https://web.example.com", 60L,
                    relay.baseUrl());
            LocalPermissionManager mgr = new LocalPermissionManager(cfg, null);
            try {
                // Trigger an HTTP request through pasteRelay so its HttpClient spawns a SelectorManager thread.
                EditorSessionResult editor = mgr.createEditorSession("Console", "sp", "", "", "", List.of(), Map.of());
                assertTrue(editor.url().contains("#p="));
            } finally {
                mgr.close();
            }
            java.util.Set<String> created = new java.util.HashSet<>(selectorManagerThreadNames());
            created.removeAll(before);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!created.isEmpty() && System.nanoTime() < deadline) {
                java.util.Set<String> alive = selectorManagerThreadNames();
                created.retainAll(alive);
                if (!created.isEmpty()) {
                    Thread.sleep(25);
                }
            }
            assertTrue(created.isEmpty(), "expected PasteRelayClient HttpClient selector threads to terminate, still alive: " + created);
        } finally {
            relay.close();
        }
    }

    private static java.util.Set<String> selectorManagerThreadNames() {
        java.util.Set<String> names = new java.util.HashSet<>();
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            if (t.isAlive() && t.getName().startsWith("HttpClient-") && t.getName().endsWith("-SelectorManager")) {
                names.add(t.getName());
            }
        }
        return names;
    }

    private static byte[] decryptFromUrl(MockPasteRelay relay, String url, byte purpose, int maxJsonBytes) {
        String id = extractPasteId(url);
        byte[] key = PasteE2E.decodeKeyBase64Url(extractPasteKey(url));
        byte[] env = relay.blobs.get(id);
        assertNotNull(env, "missing uploaded blob for id " + id);
        return PasteE2E.open(env, key, purpose, maxJsonBytes);
    }

    private static String extractPasteId(String url) {
        String p = url.substring(url.indexOf("#p=") + 3);
        int amp = p.indexOf('&');
        if (amp >= 0) {
            p = p.substring(0, amp);
        }
        return p.substring(0, p.indexOf('.'));
    }

    private static String extractPasteKey(String url) {
        String p = url.substring(url.indexOf("#p=") + 3);
        int amp = p.indexOf('&');
        if (amp >= 0) {
            p = p.substring(0, amp);
        }
        return p.substring(p.indexOf('.') + 1);
    }

    private static final class MockPasteRelay implements AutoCloseable {
        final HttpServer server;
        final Map<String, byte[]> blobs = new ConcurrentHashMap<>();
        final List<String> deletedIds = new CopyOnWriteArrayList<>();
        final AtomicInteger seq = new AtomicInteger(1);
        final AtomicInteger requestCount = new AtomicInteger(0);
        volatile boolean redirectMode;
        volatile int errorStatus;
        volatile int largeErrorStatus;
        volatile int largeErrorBytes;
        final AtomicInteger largeErrorBytesWritten = new AtomicInteger(0);
        volatile int uploadStatus;
        volatile String oversizedId;
        volatile String slowDripId;
        volatile CountDownLatch deleteLatch;

        private MockPasteRelay(HttpServer server) {
            this.server = server;
        }

        static MockPasteRelay start() throws IOException {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            MockPasteRelay relay = new MockPasteRelay(server);
            server.createContext("/v1/pastes", relay::handle);
            server.createContext("/redirect-target", ex -> {
                ex.sendResponseHeaders(200, -1);
                ex.close();
            });
            server.start();
            return relay;
        }

        String baseUrl() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        private void handle(HttpExchange ex) throws IOException {
            requestCount.incrementAndGet();
            if (redirectMode) {
                ex.getResponseHeaders().set("Location", baseUrl() + "/redirect-target");
                ex.sendResponseHeaders(302, -1);
                ex.close();
                return;
            }
            if (largeErrorStatus > 0) {
                if (largeErrorStatus >= 300 && largeErrorStatus < 400) {
                    ex.getResponseHeaders().set("Location", baseUrl() + "/redirect-target");
                }
                ex.getResponseHeaders().set("Content-Type", "application/octet-stream");
                ex.sendResponseHeaders(largeErrorStatus, largeErrorBytes);
                try (OutputStream out = ex.getResponseBody()) {
                    byte[] chunk = new byte[64 * 1024];
                    int written = 0;
                    while (written < largeErrorBytes) {
                        int n = Math.min(chunk.length, largeErrorBytes - written);
                        out.write(chunk, 0, n);
                        out.flush();
                        written += n;
                        largeErrorBytesWritten.set(written);
                    }
                } catch (IOException ignored) {
                    // Client cancelled stream immediately on subscribe as expected.
                }
                return;
            }
            if (errorStatus > 0) {
                ex.sendResponseHeaders(errorStatus, -1);
                ex.close();
                return;
            }
            String method = ex.getRequestMethod();
            String path = ex.getRequestURI().getPath();
            if ("POST".equals(method) && "/v1/pastes".equals(path)) {
                byte[] body = ex.getRequestBody().readAllBytes();
                String id = String.format("PasteId%05d", seq.getAndIncrement());
                blobs.put(id, body);
                byte[] resp = ("{\"id\":\"" + id + "\",\"ttlSeconds\":3600,\"bytes\":" + body.length + "}")
                        .getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().set("Content-Type", "application/json");
                int status = uploadStatus > 0 ? uploadStatus : 201;
                ex.sendResponseHeaders(status, resp.length);
                try (OutputStream out = ex.getResponseBody()) {
                    out.write(resp);
                }
                return;
            }
            if (path.startsWith("/v1/pastes/")) {
                String id = path.substring("/v1/pastes/".length());
                if ("GET".equals(method)) {
                    if (id.equals(slowDripId)) {
                        ex.getResponseHeaders().set("Content-Type", "application/octet-stream");
                        ex.sendResponseHeaders(200, 0);
                        try (OutputStream out = ex.getResponseBody()) {
                            for (int i = 0; i < 40; i++) {
                                out.write('S');
                                out.flush();
                                try {
                                    Thread.sleep(150);
                                } catch (InterruptedException ignored) {
                                    return;
                                }
                            }
                        } catch (IOException ignored) {
                            // Client aborted at wall-clock deadline as expected.
                        }
                        return;
                    }
                    if (id.equals(oversizedId)) {
                        int size = PasteE2E.MAX_CIPHERTEXT_BYTES + 128;
                        ex.getResponseHeaders().set("Content-Type", "application/octet-stream");
                        ex.sendResponseHeaders(200, size);
                        try (OutputStream out = ex.getResponseBody()) {
                            byte[] chunk = new byte[8192];
                            int written = 0;
                            while (written < size) {
                                int n = Math.min(chunk.length, size - written);
                                out.write(chunk, 0, n);
                                written += n;
                            }
                        }
                        return;
                    }
                    byte[] data = blobs.get(id);
                    if (data == null) {
                        ex.sendResponseHeaders(404, -1);
                        ex.close();
                        return;
                    }
                    ex.getResponseHeaders().set("Content-Type", "application/octet-stream");
                    ex.sendResponseHeaders(200, data.length);
                    try (OutputStream out = ex.getResponseBody()) {
                        out.write(data);
                    }
                    return;
                }
                if ("DELETE".equals(method)) {
                    byte[] data = blobs.get(id);
                    if (data == null) {
                        ex.sendResponseHeaders(404, -1);
                        ex.close();
                        return;
                    }
                    if (data.length < 6 || data[5] != PasteE2E.PURPOSE_EDITOR_APPLY) {
                        ex.sendResponseHeaders(403, -1);
                        ex.close();
                        return;
                    }
                    blobs.remove(id);
                    deletedIds.add(id);
                    ex.sendResponseHeaders(204, -1);
                    ex.close();
                    CountDownLatch latch = deleteLatch;
                    if (latch != null) {
                        latch.countDown();
                    }
                    return;
                }
            }
            ex.sendResponseHeaders(404, -1);
            ex.close();
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
