package dev.stonyperms.neoforge;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NeoForgeRuntimeTest {

    @Test
    void combinesBrigadierRootAndTailArguments() {
        assertArrayEquals(
                new String[]{"user", "Steve", "info"},
                StonyPermsNeoForgeMod.combineRootAndTail("user", "Steve info", false));
        assertArrayEquals(
                new String[]{"group", "admin", ""},
                StonyPermsNeoForgeMod.combineRootAndTail("group", "admin ", true));
        assertArrayEquals(
                new String[]{"track", ""},
                StonyPermsNeoForgeMod.combineRootAndTail("track", "", true));
    }

    @Test
    void standaloneRuntimeReportsStatusAndObservedPermissions(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve(NeoForgeConfig.FILE_NAME), """
                config_version = 3
                mode = "standalone"
                server_name = "neotest"

                [standalone]
                storage_type = "json"
                storage_dir = "data"
                """, StandardCharsets.UTF_8);

        NeoForgeConfig cfg = NeoForgeConfig.load(dir, null, null);
        try (NeoForgeRuntime runtime = new NeoForgeRuntime(cfg, LoggerFactory.getLogger("test"))) {
            runtime.setPluginVersion("0.5.9");
            runtime.recordObservedPermissions(List.of("mod.b", "mod.a", "  mod.a  ", "", "bad\nperm"));
            assertEquals(List.of("mod.a", "mod.b"), runtime.knownPermissions());
            assertEquals(Map.of("server", "neotest"), runtime.defaultContexts());
            String status = dev.stonyperms.core.cmd.CommandPlatform.stripLegacyCodes(runtime.status());
            assertTrue(status.contains("StonyPerms System Info"), status);
            assertTrue(status.contains("Platform: NeoForge"), status);
            assertTrue(status.contains("Mode: standalone"), status);
            assertTrue(status.contains("Version: v0.5.9"), status);
            assertTrue(status.contains("Observed Perms: 2"), status);
            assertTrue(status.contains("Server: neotest"), status);
        }
    }
}
