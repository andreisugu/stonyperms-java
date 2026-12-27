package dev.stonyperms.velocity;

import com.velocitypowered.api.command.CommandSource;
import com.velocitypowered.api.command.SimpleCommand;
import com.velocitypowered.api.event.PostOrder;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.player.ServerConnectedEvent;
import com.velocitypowered.api.proxy.ConsoleCommandSource;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class VelocityHardeningTest {

    @Test
    void listensToServerConnectedAtFirstOrderForEarlyContextUpdates() throws NoSuchMethodException {
        Method method = StonyPermsVelocityPlugin.class.getMethod("onServerConnected", ServerConnectedEvent.class);
        Subscribe sub = method.getAnnotation(Subscribe.class);
        assertNotNull(sub);
        assertEquals(PostOrder.FIRST, sub.order());
    }

    @Test
    void detectsConflictingProxyPermissionPlugins() {
        Set<String> loaded = Set.of("luckperms", "miniplaceholders");
        assertEquals(List.of("luckperms"), StonyPermsVelocityPlugin.detectConflictingPlugins(loaded::contains));
        assertTrue(StonyPermsVelocityPlugin.detectConflictingPlugins(Set.of("miniplaceholders")::contains).isEmpty());
    }

    @Test
    void velocityCommandHasPermissionMatchesCommandHandler() {
        VelocityCommand cmd = new VelocityCommand(() -> null);

        CommandSource useOnly = mock(CommandSource.class);
        when(useOnly.hasPermission("stonyperms.use")).thenReturn(true);
        SimpleCommand.Invocation useInv = mock(SimpleCommand.Invocation.class);
        when(useInv.source()).thenReturn(useOnly);
        assertFalse(cmd.hasPermission(useInv), "stonyperms.use alone must not pass VelocityCommand gate");

        CommandSource writeOnly = mock(CommandSource.class);
        when(writeOnly.hasPermission("stonyperms.write")).thenReturn(true);
        SimpleCommand.Invocation writeInv = mock(SimpleCommand.Invocation.class);
        when(writeInv.source()).thenReturn(writeOnly);
        assertTrue(cmd.hasPermission(writeInv));

        CommandSource adminOnly = mock(CommandSource.class);
        when(adminOnly.hasPermission("stonyperms.admin")).thenReturn(true);
        SimpleCommand.Invocation adminInv = mock(SimpleCommand.Invocation.class);
        when(adminInv.source()).thenReturn(adminOnly);
        assertTrue(cmd.hasPermission(adminInv));

        ConsoleCommandSource console = mock(ConsoleCommandSource.class);
        SimpleCommand.Invocation consoleInv = mock(SimpleCommand.Invocation.class);
        when(consoleInv.source()).thenReturn(console);
        assertTrue(cmd.hasPermission(consoleInv));
    }

    @Test
    void urlComponentUsesCompactButtonsForPortablePlayerLinks() {
        String portable = "https://stonyperms.192015145.xyz/editor#data=sp1_" + "B".repeat(300);
        net.kyori.adventure.text.Component playerComp = VelocityCommandPlatform.buildUrlComponent(
                true, "[StonyPerms] Web Editor link:", "Open Web Editor", portable, "Open in browser");
        String plain = net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText()
                .serialize(playerComp);
        assertTrue(plain.contains("[Open Web Editor]"), plain);
        assertTrue(plain.contains("[Copy URL]"), plain);
        assertFalse(plain.contains("#data=sp1_"), plain);

        String live = "https://stonyperms.192015145.xyz/editor?session=xyz789";
        net.kyori.adventure.text.Component liveComp = VelocityCommandPlatform.buildUrlComponent(
                true, "[StonyPerms] Web Editor link:", "Open Web Editor", live, "Open in browser");
        String livePlain = net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText()
                .serialize(liveComp);
        assertTrue(livePlain.contains(live), livePlain);
        assertTrue(livePlain.contains("[Copy]"), livePlain);

        net.kyori.adventure.text.Component consoleComp = VelocityCommandPlatform.buildUrlComponent(
                false, "[StonyPerms] Web Editor link:", "Open Web Editor", portable, "Open in browser");
        assertTrue(net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText()
                .serialize(consoleComp).contains(portable));
    }

    @Test
    void velocityProxyAliasesIncludeSpvAndDoNotShadowBackendStonyperms() {
        List<String> all = new java.util.ArrayList<>();
        all.add(StonyPermsVelocityPlugin.VELOCITY_PRIMARY_COMMAND);
        all.addAll(java.util.Arrays.asList(StonyPermsVelocityPlugin.VELOCITY_COMMAND_ALIASES));
        assertTrue(all.contains("spv"), all.toString());
        assertTrue(all.contains("stonypermsvelocity"), all.toString());
        assertTrue(all.contains("sp"), all.toString());
        assertTrue(all.contains("perm"), all.toString());
        assertTrue(all.contains("perms"), all.toString());
        assertFalse(all.contains("stonyperms"), "Velocity must not shadow backend /stonyperms: " + all);
        assertFalse(all.contains("spb"), "Velocity must not claim /spb: " + all);
        assertFalse(all.contains("spg"), "Velocity must not claim /spg: " + all);
    }
}
