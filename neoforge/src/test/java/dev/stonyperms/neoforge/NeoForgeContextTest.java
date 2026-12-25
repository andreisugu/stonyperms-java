package dev.stonyperms.neoforge;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class NeoForgeContextTest {

    @Test
    void buildsServerAndWorldContexts() {
        assertEquals(
                Map.of("server", "modded", "world", "minecraft:overworld"),
                NeoForgeContext.of("modded", "minecraft:overworld"));
    }

    @Test
    void omitsBlankValues() {
        assertEquals(Map.of("world", "minecraft:the_nether"), NeoForgeContext.of("  ", "minecraft:the_nether"));
        assertEquals(Map.of(), NeoForgeContext.of(null, ""));
    }
}
