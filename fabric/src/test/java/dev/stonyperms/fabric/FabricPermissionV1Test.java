package dev.stonyperms.fabric;

import com.mojang.serialization.Codec;
import dev.stonyperms.core.Decision;
import dev.stonyperms.core.Tri;
import net.fabricmc.fabric.api.permission.v1.PermissionContext;
import net.fabricmc.fabric.api.permission.v1.PermissionNode;
import net.minecraft.resources.Identifier;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class FabricPermissionV1Test {

    @Test
    void normalizesSlashesAndUnderscoresToDots() {
        assertEquals(
                List.of("mymod.command.fly", "mymod.command/fly"),
                StonyPermsFabricMod.fabricV1CandidateKeys("mymod", "command/fly"));
        assertEquals(
                List.of("mymod.admin_panel", "mymod.admin.panel"),
                StonyPermsFabricMod.fabricV1CandidateKeys("mymod", "admin_panel"));
        assertEquals(
                List.of("mymod.sub.admin_panel", "mymod.sub.admin.panel", "mymod.sub/admin_panel"),
                StonyPermsFabricMod.fabricV1CandidateKeys("mymod", "sub/admin_panel"));
    }

    @Test
    void decodesTypedMetaValuesThroughCodecs() {
        assertEquals("gold", StonyPermsFabricMod.decodeFabricV1Meta(Codec.STRING, "gold"));
        assertEquals("42", StonyPermsFabricMod.decodeFabricV1Meta(Codec.STRING, "42"));
        assertEquals(15, StonyPermsFabricMod.decodeFabricV1Meta(Codec.INT, "15"));
        assertNull(StonyPermsFabricMod.decodeFabricV1Meta(Codec.INT, "not-an-int"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void resolvesSlashNormalizedBooleanAndTypedMetadataNodes() {
        UUID uuid = UUID.fromString("00000000-0000-4000-8000-000000000042");
        FabricRuntime rt = mock(FabricRuntime.class);
        PermissionContext ctx = mock(PermissionContext.class);
        when(ctx.uuid()).thenReturn(uuid);

        // Boolean permission with '/' path (LuckPerms #4310)
        PermissionNode<Boolean> flyNode = mock(PermissionNode.class);
        when(flyNode.key()).thenReturn(Identifier.fromNamespaceAndPath("mymod", "command/fly"));
        when(flyNode.codec()).thenReturn(Codec.BOOL);
        when(flyNode.cast(true)).thenReturn(Boolean.TRUE);
        when(rt.resolveOffline(uuid, "mymod.command.fly"))
                .thenReturn(new Decision(Tri.TRUE, "group:vip"));

        assertTrue(StonyPermsFabricMod.resolveFabricPermissionV1(rt, ctx, null, flyNode));

        // Non-boolean INT permission node resolved from StonyPerms meta
        PermissionNode<Integer> homesNode = mock(PermissionNode.class);
        when(homesNode.key()).thenReturn(Identifier.fromNamespaceAndPath("mymod", "homes/limit"));
        when(homesNode.codec()).thenReturn(Codec.INT);
        when(rt.optionOffline(uuid, "mymod.homes.limit")).thenReturn(Optional.of("10"));

        assertEquals(10, StonyPermsFabricMod.resolveFabricPermissionV1(rt, ctx, null, homesNode));
    }
}
