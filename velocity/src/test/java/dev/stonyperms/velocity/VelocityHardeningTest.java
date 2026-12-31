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
import static org.junit.jupiter.api.Assertions.assertNull;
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
        assertTrue(cmd.hasPermission(useInv), "stonyperms.use alone must pass VelocityCommand gate");

        CommandSource infoOnly = mock(CommandSource.class);
        when(infoOnly.hasPermission("stonyperms.info")).thenReturn(true);
        SimpleCommand.Invocation infoInv = mock(SimpleCommand.Invocation.class);
        when(infoInv.source()).thenReturn(infoOnly);
        assertTrue(cmd.hasPermission(infoInv), "stonyperms.info alone must pass VelocityCommand gate");

        CommandSource noNodes = mock(CommandSource.class);
        SimpleCommand.Invocation noNodesInv = mock(SimpleCommand.Invocation.class);
        when(noNodesInv.source()).thenReturn(noNodes);
        assertFalse(cmd.hasPermission(noNodesInv), "players with no StonyPerms nodes must stay rejected");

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
    void velocityProxyAliasesOnlyClaimSpvAndStonypermsvelocity() {
        List<String> all = new java.util.ArrayList<>();
        all.add(StonyPermsVelocityPlugin.VELOCITY_PRIMARY_COMMAND);
        all.addAll(java.util.Arrays.asList(StonyPermsVelocityPlugin.VELOCITY_COMMAND_ALIASES));
        assertEquals(List.of("spv", "stonypermsvelocity"), all);
        for (String forbidden : List.of("sp", "stonyperms", "perm", "perms", "spb", "spg", "stonypermsgate")) {
            assertFalse(all.contains(forbidden), "Velocity must not shadow /" + forbidden + ": " + all);
        }
    }

    @Test
    void commandLineComponentUsesRunOrSuggestClicksForPlayersAndPlainForConsole() {
        net.kyori.adventure.text.Component run = VelocityCommandPlatform.buildCommandLineComponent(
                true, "/sp info", "/sp info", "Show system stats", true);
        String runPlain = net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText()
                .serialize(run);
        assertTrue(runPlain.contains("/sp info"), runPlain);
        assertTrue(runPlain.contains("Show system stats"), runPlain);
        assertNotNull(run.children().get(0).clickEvent());
        assertEquals(net.kyori.adventure.text.event.ClickEvent.runCommand("/sp info"), run.children().get(0).clickEvent());
        assertNotNull(run.children().get(0).hoverEvent());

        net.kyori.adventure.text.Component suggest = VelocityCommandPlatform.buildCommandLineComponent(
                true, "/sp user <player> info", "/sp user Steve info", "Show user info", false);
        assertEquals(net.kyori.adventure.text.event.ClickEvent.suggestCommand("/sp user Steve info"),
                suggest.children().get(0).clickEvent());

        net.kyori.adventure.text.Component console = VelocityCommandPlatform.buildCommandLineComponent(
                false, "/sp info", "/sp info", "Show system stats", true);
        assertNull(console.clickEvent());
        assertEquals("/sp info - Show system stats",
                net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText().serialize(console));
    }

    @Test
    void commandLineComponentPreservesLiteralAmpersandColorCodesInExamples() {
        String syntax = "/spv group vip meta setprefix 100 \"&a[VIP] \"";

        net.kyori.adventure.text.Component player = VelocityCommandPlatform.buildCommandLineComponent(
                true, syntax, syntax, "", false);
        String playerPlain = net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText()
                .serialize(player);
        assertTrue(playerPlain.contains("&a[VIP] "), playerPlain);
        assertTrue(playerPlain.contains(syntax), playerPlain);
        assertEquals(net.kyori.adventure.text.format.NamedTextColor.AQUA, player.children().get(0).color());
        assertEquals(net.kyori.adventure.text.event.ClickEvent.suggestCommand(syntax), player.children().get(0).clickEvent());

        net.kyori.adventure.text.Component console = VelocityCommandPlatform.buildCommandLineComponent(
                false, syntax, syntax, "Set a green VIP prefix", false);
        String consolePlain = net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText()
                .serialize(console);
        assertTrue(consolePlain.contains("&a[VIP] "), consolePlain);
        assertEquals(syntax + " - Set a green VIP prefix", consolePlain);
        assertNull(console.clickEvent());
    }

    @Test
    void buttonRowComponentRendersClickableChipsAndPlainFallback() {
        List<dev.stonyperms.core.cmd.CommandPlatform.ChatButton> buttons = List.of(
                dev.stonyperms.core.cmd.CommandPlatform.ChatButton.run("[Prev]", "/sp help 1", "Go to page 1"),
                dev.stonyperms.core.cmd.CommandPlatform.ChatButton.disabled("[2]", true),
                dev.stonyperms.core.cmd.CommandPlatform.ChatButton.suggest("[Go]", "/sp help 3", "Insert page 3"),
                dev.stonyperms.core.cmd.CommandPlatform.ChatButton.disabled("...", false));
        net.kyori.adventure.text.Component row = VelocityCommandPlatform.buildButtonRowComponent(
                true, "Pages:", buttons, "Page 2/4");
        String plain = net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText()
                .serialize(row);
        assertTrue(plain.contains("Pages:"), plain);
        assertTrue(plain.contains("[Prev]"), plain);
        assertTrue(plain.contains("[2]"), plain);
        assertTrue(plain.contains("[Go]"), plain);
        assertTrue(plain.contains("..."), plain);
        // Children interleave spaces between buttons: [space, Prev, space, [2], space, [Go], space, ...]
        assertEquals(net.kyori.adventure.text.event.ClickEvent.runCommand("/sp help 1"),
                row.children().get(1).clickEvent());
        assertNull(row.children().get(3).clickEvent());
        assertEquals(net.kyori.adventure.text.event.ClickEvent.suggestCommand("/sp help 3"),
                row.children().get(5).clickEvent());
        assertNull(row.children().get(7).clickEvent());

        net.kyori.adventure.text.Component console = VelocityCommandPlatform.buildButtonRowComponent(
                false, "Pages:", buttons, "Page 2/4 - run /sp help 3 for next page.");
        assertNull(console.clickEvent());
        assertTrue(console.children().isEmpty());
        assertEquals("Page 2/4 - run /sp help 3 for next page.",
                net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText().serialize(console));
    }

    @Test
    void sendMessagePreservesLiteralLegacyCodesWithoutColorBleed() {
        var proxy = mock(com.velocitypowered.api.proxy.ProxyServer.class);
        var plugin = mock(StonyPermsVelocityPlugin.class);
        VelocityCommandPlatform platform = new VelocityCommandPlatform(proxy, plugin);

        CommandSource source = mock(CommandSource.class);
        var captor = org.mockito.ArgumentCaptor.forClass(net.kyori.adventure.text.Component.class);
        platform.sendMessage(source, "  prefixes: [100]='&a[VIP] '");
        org.mockito.Mockito.verify(source).sendMessage(captor.capture());

        net.kyori.adventure.text.Component sent = captor.getValue();
        assertNull(sent.color(), "plain text component must not apply or bleed legacy colors");
        assertTrue(sent.children().isEmpty(), "plain text component must not split on legacy codes");
        assertEquals("  prefixes: [100]='&a[VIP] '",
                net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText().serialize(sent));
    }
}
