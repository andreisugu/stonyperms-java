package dev.stonyperms.core;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NodeShorthandTest {

    @Test
    void handlesMaxIntAndHugeRangesWithoutOverflow() {
        List<String> nearMaxInt = Node.expandShorthand("homes.{2147483645-2147483647}");
        assertEquals(List.of("homes.2147483645", "homes.2147483646", "homes.2147483647"), nearMaxInt);

        List<String> nearMaxLong = Node.expandShorthand("homes.{9223372036854775805-9223372036854775807}");
        assertEquals(3, nearMaxLong.size());
        assertEquals("homes.9223372036854775807", nearMaxLong.get(2));

        List<String> capped = Node.expandShorthand("homes.{0-2147483647}");
        assertEquals(128, capped.size());
        assertEquals("homes.0", capped.get(0));
        assertEquals("homes.127", capped.get(127));
        assertTrue(new Node("homes.{2147483645-2147483647}", true, 0L, Map.of()).evaluateMatch("homes.2147483647").matched());
    }
}
