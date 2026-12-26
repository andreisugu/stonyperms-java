package dev.stonyperms.neoforge;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NeoForgeHardeningTest {

    @Test
    void buildContextsHandlesNullLevelDimensionAndGameModeWithoutNpe() {
        Map<String, String> minimal = NeoForgeRuntime.buildContexts("modded", null, null, null);
        assertEquals(Map.of("server", "modded"), minimal);

        Map<String, String> full = NeoForgeRuntime.buildContexts(
                "modded", "minecraft:overworld", "overworld", "SPECTATOR");
        assertEquals("modded", full.get("server"));
        assertEquals("minecraft:overworld", full.get("world"));
        assertEquals("overworld", full.get("dimension-type"));
        assertEquals("spectator", full.get("gamemode"));
    }

    @Test
    void detectsConflictingPermissionsMods() {
        Set<String> loaded = Set.of("neoforge", "luckperms", "ftbranks");
        assertEquals(List.of("luckperms", "ftbranks"), StonyPermsNeoForgeMod.detectConflictingMods(loaded::contains));
        assertTrue(StonyPermsNeoForgeMod.detectConflictingMods(Set.of("neoforge", "stonyperms")::contains).isEmpty());
    }
}
