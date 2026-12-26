package dev.stonyperms.fabric;

import net.fabricmc.loader.api.FabricLoader;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FabricHardeningTest {

    @Test
    void buildContextsHandlesNullLevelDimensionAndGameModeWithoutNpe() {
        Map<String, String> minimal = FabricRuntime.buildContexts("survival", null, null, null);
        assertEquals(Map.of("server", "survival"), minimal);

        Map<String, String> full = FabricRuntime.buildContexts(
                "survival", "minecraft:the_nether", "the_nether", "CREATIVE");
        assertEquals("survival", full.get("server"));
        assertEquals("minecraft:the_nether", full.get("world"));
        assertEquals("the_nether", full.get("dimension-type"));
        assertEquals("creative", full.get("gamemode"));
    }

    @Test
    void detectsConflictingPermissionsMods() {
        FabricLoader loader = fakeLoader(Set.of("fabric-api", "luckperms", "ftbranks"));
        assertEquals(List.of("luckperms", "ftbranks"), StonyPermsFabricMod.detectConflictingMods(loader));

        FabricLoader clean = fakeLoader(Set.of("fabric-api", "stonyperms"));
        assertTrue(StonyPermsFabricMod.detectConflictingMods(clean).isEmpty());
    }

    private static FabricLoader fakeLoader(Set<String> loaded) {
        return (FabricLoader) Proxy.newProxyInstance(
                FabricLoader.class.getClassLoader(),
                new Class<?>[] {FabricLoader.class},
                (proxy, method, args) -> {
                    if ("isModLoaded".equals(method.getName()) && args != null && args.length == 1) {
                        return loaded.contains(String.valueOf(args[0]));
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
    }
}
