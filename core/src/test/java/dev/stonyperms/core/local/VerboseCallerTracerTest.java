package dev.stonyperms.core.local;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VerboseCallerTracerTest {

    @Test
    void derivesCleanOriginsFromClassNames() {
        assertEquals("essentials", VerboseCallerTracer.deriveOriginFromClassName("com.earth2me.essentials.commands.Commandfly"));
        assertEquals("worldedit", VerboseCallerTracer.deriveOriginFromClassName("com.sk89q.worldedit.bukkit.BukkitPlayer"));
        assertEquals("minecraft", VerboseCallerTracer.deriveOriginFromClassName("net.minecraft.server.commands.GameModeCommand"));
        assertEquals("paper", VerboseCallerTracer.deriveOriginFromClassName("io.papermc.paper.command.brigadier.PaperCommands"));
        assertEquals("velocity", VerboseCallerTracer.deriveOriginFromClassName("com.velocitypowered.proxy.command.VelocityCommandManager"));
        assertTrue(VerboseCallerTracer.isInternalFrame("dev.stonyperms.core.local.LocalPermissionEngine"));
        assertFalse(VerboseCallerTracer.isInternalFrame("com.earth2me.essentials.commands.Commandfly"));
    }

    @Test
    void platformOriginResolverOverridesPackageHeuristic() {
        String resolved = VerboseCallerTracer.resolveOrigin(
                String.class,
                "com.example.myplugin.Foo",
                cls -> "EssentialsX");
        assertEquals("EssentialsX", resolved);
    }

    @Test
    void capturesStackTraceFramesSkippingStonyPermsInternals() {
        VerboseCallerTracer.CallOrigin captured = VerboseCallerTracer.capture();
        // When invoked from JUnit, the first non-internal frame is JUnit's runner or Gradle worker.
        assertFalse(captured.stackTrace().isEmpty());
        for (String frame : captured.stackTrace()) {
            assertFalse(frame.startsWith("dev.stonyperms."), "must skip StonyPerms frames: " + frame);
        }
    }
}
