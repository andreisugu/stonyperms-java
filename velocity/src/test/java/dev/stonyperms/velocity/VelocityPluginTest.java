package dev.stonyperms.velocity;

import com.velocitypowered.api.command.CommandManager;
import com.velocitypowered.api.command.CommandMeta;
import com.velocitypowered.api.command.SimpleCommand;
import com.velocitypowered.api.event.connection.LoginEvent;
import com.velocitypowered.api.event.permission.PermissionsSetupEvent;
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent;
import com.velocitypowered.api.event.proxy.ProxyShutdownEvent;
import com.velocitypowered.api.permission.PermissionFunction;
import com.velocitypowered.api.permission.PermissionProvider;
import com.velocitypowered.api.permission.Tristate;
import com.velocitypowered.api.proxy.ConsoleCommandSource;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.ServerConnection;
import com.velocitypowered.api.proxy.server.RegisteredServer;
import com.velocitypowered.api.proxy.server.ServerInfo;
import dev.stonyperms.core.StonyPermsClient;
import dev.stonyperms.core.StonyPermsEventStream;
import dev.stonyperms.core.ChangeEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class VelocityPluginTest {

    private static final String READ_TOKEN = "velocity-read-token-0123456789";
    private static final String WRITE_TOKEN = "velocity-write-token-9876543210";

    @Test
    void loadsDefaultConfigAndValidatesHttpApiOptions(@TempDir Path dataDir) throws Exception {
        VelocityConfig def = VelocityConfig.loadOrCreate(dataDir, "0.4.0");
        assertTrue(def.isStandalone());
        assertFalse(def.httpApiEnabled());
        assertTrue(Files.isRegularFile(dataDir.resolve("config.toml")));

        String badRemote = """
                mode = "standalone"
                [http_api]
                enabled = true
                listen = "0.0.0.0:8737"
                token = "velocity-read-token-0123456789"
                allow_remote = false
                """;
        assertThrows(VelocityConfig.ConfigException.class,
                () -> VelocityConfig.parse(badRemote, dataDir, "0.4.0"));
    }

    @Test
    void velocityHubServesEmbeddedWebUiAndBridgesPaperFabricClients(@TempDir Path dataDir) throws Exception {
        String configToml = """
                config_version = 1
                mode = "standalone"
                apply_proxy_permissions = true
                apply_server_contexts = true

                [standalone]
                storage_type = "json"
                storage_dir = "data"
                default_group = "default"

                [http_api]
                enabled = true
                listen = "127.0.0.1:0"
                token = "%s"
                write_enabled = true
                write_token = "%s"
                sse_enabled = true
                """.formatted(READ_TOKEN, WRITE_TOKEN);
        Files.writeString(dataDir.resolve("config.toml"), configToml, StandardCharsets.UTF_8);

        ProxyServer proxy = mock(ProxyServer.class);
        CommandManager cmdManager = mock(CommandManager.class);
        CommandMeta.Builder metaBuilder = mock(CommandMeta.Builder.class);
        CommandMeta meta = mock(CommandMeta.class);
        when(proxy.getCommandManager()).thenReturn(cmdManager);
        when(cmdManager.metaBuilder(anyString())).thenReturn(metaBuilder);
        when(metaBuilder.aliases(any(String[].class))).thenReturn(metaBuilder);
        when(metaBuilder.plugin(any())).thenReturn(metaBuilder);
        when(metaBuilder.build()).thenReturn(meta);

        RegisteredServer lobby = mock(RegisteredServer.class);
        when(lobby.getServerInfo()).thenReturn(new ServerInfo("lobby", new InetSocketAddress("127.0.0.1", 25566)));
        RegisteredServer survival = mock(RegisteredServer.class);
        when(survival.getServerInfo()).thenReturn(new ServerInfo("survival", new InetSocketAddress("127.0.0.1", 25567)));
        when(proxy.getAllServers()).thenReturn(List.of(lobby, survival));
        when(proxy.getAllPlayers()).thenReturn(List.of());
        when(proxy.getPlayerCount()).thenReturn(0);

        StonyPermsVelocityPlugin plugin = new StonyPermsVelocityPlugin(
                proxy, LoggerFactory.getLogger(VelocityPluginTest.class), dataDir);
        plugin.onProxyInitialize(new ProxyInitializeEvent());

        try {
            assertTrue(StonyPermsVelocityPlugin.getApi().isPresent());
            assertTrue(plugin.httpServer().isPresent());
            int port = plugin.httpServer().get().boundPort();
            assertTrue(port > 0);
            URI base = URI.create("http://127.0.0.1:" + port);

            // 1. Verify real bundled StonyPermsWeb assets are served with version injection
            HttpClient http = HttpClient.newHttpClient();
            HttpResponse<String> index = http.send(
                    HttpRequest.newBuilder(URI.create(base + "/")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, index.statusCode());
            assertTrue(index.body().contains("window.STONYPERMS_VERSION="));
            assertTrue(index.body().contains("StonyPerms"));

            HttpResponse<String> gem = http.send(
                    HttpRequest.newBuilder(URI.create(base + "/assets/gem-java.svg")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, gem.statusCode());
            assertTrue(gem.body().contains("<svg"));

            // 2. Verify a simulated Paper/Fabric bridge client + SSE connects to Velocity hub
            BlockingQueue<ChangeEvent> events = new LinkedBlockingQueue<>();
            try (StonyPermsClient bridgeClient = new StonyPermsClient(
                    base, READ_TOKEN, WRITE_TOKEN, Duration.ofSeconds(2), Duration.ofSeconds(5));
                 StonyPermsEventStream sse = new StonyPermsEventStream(
                         base, READ_TOKEN, Duration.ofSeconds(2), 100, 1000, events::offer)) {
                sse.start();
                long deadline = System.currentTimeMillis() + 5000L;
                while (!sse.connected() && System.currentTimeMillis() < deadline) {
                    Thread.sleep(25);
                }
                assertTrue(sse.connected(), "bridge SSE client should connect to Velocity hub");

                UUID playerId = UUID.randomUUID();
                bridgeClient.ensureUser(playerId, "Alex", "default", true, "paper", null);
                bridgeClient.setPermission(playerId.toString(), "survival.fly", true, 0L, 0L,
                        Map.of("server", "survival"), "paper", null);

                ChangeEvent ev = events.poll(3, TimeUnit.SECONDS);
                assertNotNull(ev, "expected SSE event from Velocity hub");

                // 3. Verify Velocity's own PermissionProvider resolves per-server contexts live
                Player player = mock(Player.class);
                when(player.getUniqueId()).thenReturn(playerId);
                when(player.getUsername()).thenReturn("Alex");
                ServerConnection survivalConn = mock(ServerConnection.class);
                when(survivalConn.getServerInfo()).thenReturn(new ServerInfo("survival", new InetSocketAddress("127.0.0.1", 25567)));
                ServerConnection lobbyConn = mock(ServerConnection.class);
                when(lobbyConn.getServerInfo()).thenReturn(new ServerInfo("lobby", new InetSocketAddress("127.0.0.1", 25566)));

                when(player.getCurrentServer()).thenReturn(Optional.of(survivalConn));
                plugin.onLogin(new LoginEvent(player, ""));

                PermissionProvider fallback = subject -> PermissionFunction.ALWAYS_TRUE;
                PermissionsSetupEvent setupPlayer = new PermissionsSetupEvent(player, fallback);
                plugin.onPermissionsSetup(setupPlayer);
                PermissionFunction fn = setupPlayer.createFunction(player);

                assertEquals(Tristate.TRUE, fn.getPermissionValue("survival.fly"));

                // Switch player to lobby -> survival-only permission no longer granted
                when(player.getCurrentServer()).thenReturn(Optional.of(lobbyConn));
                assertEquals(Tristate.UNDEFINED, fn.getPermissionValue("survival.fly"));

                // Console keeps fallback provider (ALWAYS_TRUE)
                ConsoleCommandSource console = mock(ConsoleCommandSource.class);
                PermissionsSetupEvent setupConsole = new PermissionsSetupEvent(console, fallback);
                plugin.onPermissionsSetup(setupConsole);
                assertEquals(Tristate.TRUE, setupConsole.createFunction(console).getPermissionValue("anything.admin"));

                // 4. Verify live Web Editor session includes Velocity's registered server names
                var editor = bridgeClient.createEditorSession("Console", "sp", "all", "", "", List.of(), Map.of());
                assertTrue(editor.liveSave());
                HttpResponse<String> sessionJson = http.send(
                        HttpRequest.newBuilder(URI.create(base + "/v1/editor/sessions/" + editor.token())).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(200, sessionJson.statusCode());
                assertTrue(sessionJson.body().contains("\"lobby\""));
                assertTrue(sessionJson.body().contains("\"survival\""));

                // 4b. Verify Velocity CLI autocomplete includes reported backend catalog and stored nodes
                plugin.standaloneBackend().manager().registerBackendCatalog(
                        "lobby", List.of("backend.catalog.test"), Map.of());
                plugin.standaloneBackend().manager().setGroupPermission(
                        "default", "minecraft:command.gamemode", true, 0L, 0L, Map.of(), null, "test");
                var known = plugin.collectKnownPermissionsWithCatalog();
                assertTrue(known.contains("backend.catalog.test"));
                assertTrue(known.contains("minecraft:command.gamemode"));
                assertFalse(known.contains("minecraft.command.gamemode"));
                String status = dev.stonyperms.core.cmd.CommandPlatform.stripLegacyCodes(plugin.statusSummary());
                assertTrue(status.contains("Version: v"), status);
                assertTrue(status.contains("Platform: Velocity"), status);
                assertTrue(status.contains("Backend Catalogs: 1 server(s), 1 node(s)"), status);
                assertTrue(status.contains("groups"), status);

                // 5. Verify EVERY web asset required by StonyPermsHttpServer is bundled and served 200
                for (String relPath : dev.stonyperms.core.server.StonyPermsHttpServer.requiredWebAssetPaths()) {
                    String route = "index.html".equals(relPath) ? "/" : "/" + relPath;
                    HttpResponse<byte[]> assetResp = http.send(
                            HttpRequest.newBuilder(URI.create(base + route)).GET().build(),
                            HttpResponse.BodyHandlers.ofByteArray());
                    assertEquals(200, assetResp.statusCode(), "missing bundled web asset route: " + route);
                    assertTrue(assetResp.body().length > 0, "empty bundled web asset: " + route);
                }
            }
        } finally {
            plugin.onProxyShutdown(new ProxyShutdownEvent());
            assertTrue(StonyPermsVelocityPlugin.getApi().isEmpty());
        }
    }

    @Test
    void parsesBridgeModeConfigAndRejectsMissingToken(@TempDir Path dataDir) throws Exception {
        String bridgeToml = """
                config_version = 1
                mode = "bridge"
                [bridge]
                url = "http://127.0.0.1:8737"
                token = "%s"
                write_enabled = true
                write_token = "%s"
                sse_enabled = true
                """.formatted(READ_TOKEN, WRITE_TOKEN);
        VelocityConfig cfg = VelocityConfig.parse(bridgeToml, dataDir, "0.4.0");
        assertEquals(1, cfg.configVersion());
        assertFalse(cfg.isStandalone());
        assertEquals(URI.create("http://127.0.0.1:8737"), cfg.bridgeUrl());
        assertEquals(READ_TOKEN, cfg.bridgeToken());
        assertTrue(cfg.bridgeWriteEnabled());
        assertEquals(WRITE_TOKEN, cfg.bridgeWriteToken());

        String missingToken = """
                mode = "bridge"
                [bridge]
                url = "http://127.0.0.1:8737"
                token = ""
                token_file = ""
                """;
        assertThrows(VelocityConfig.ConfigException.class,
                () -> VelocityConfig.parse(missingToken, dataDir, "0.4.0"));
    }
}
