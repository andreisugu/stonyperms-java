package dev.stonyperms.fabric;

import dev.stonyperms.core.Decision;
import dev.stonyperms.core.Tri;
import net.fabricmc.fabric.api.util.TriState;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class FabricPermissionMapperTest {

    @Test
    void mapsAllThreeValues() {
        assertEquals(TriState.TRUE, FabricPermissionMapper.map(new Decision(Tri.TRUE, "user")));
        assertEquals(TriState.FALSE, FabricPermissionMapper.map(new Decision(Tri.FALSE, "user")));
        assertEquals(TriState.DEFAULT, FabricPermissionMapper.map(new Decision(Tri.UNDEFINED, "default")));
        assertEquals(TriState.DEFAULT, FabricPermissionMapper.map(null));
    }
}
