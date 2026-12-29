package dev.stonyperms.paper;

import dev.stonyperms.core.UserInfo;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PaperChatRenderTest {

    @Test
    void rendersPrefixNameAndPreservesPlainPlayerMessage() {
        UserInfo vip = new UserInfo("u1", "Andrei", "vip", false, Map.of(), "&a[VIP] ", "");
        Component message = Component.text("&4not-parsed");

        Component rendered = StonyPermsPlugin.renderChatMessage(
                "{prefix}{name}{suffix}&r&7: &f{message}", vip, "Andrei", message);

        assertEquals("[VIP] Andrei: &4not-parsed", PlainTextComponentSerializer.plainText().serialize(rendered));
        assertEquals(NamedTextColor.WHITE, rendered.children().get(1).color());
    }

    @Test
    void rendersHexPrefixUnicodeAndSpecialCharsSafely() {
        UserInfo vip = new UserInfo("u1", "Andrei", "vip", false, Map.of(), "&#FF55AA\u2605 [VIP] ", "");
        Component message = Component.text("100% $10 &4raw");

        Component rendered = StonyPermsPlugin.renderChatMessage(
                "{prefix}{name}{suffix}&r&7: &#22CC88{message}", vip, "Andrei", message);

        assertEquals("\u2605 [VIP] Andrei: 100% $10 &4raw", PlainTextComponentSerializer.plainText().serialize(rendered));
        assertEquals(net.kyori.adventure.text.format.TextColor.fromHexString("#22cc88"), rendered.children().get(1).color());
    }

    @Test
    void buildsCompactClickableButtonsForPortablePlayerUrlAndRawForConsole() {
        String portable = "https://stonyperms.192015145.xyz/editor#data=sp1_" + "A".repeat(300);

        Component playerComp = StonyPermsPlugin.buildPaperUrlComponent(
                true, "[StonyPerms] Web Editor link:", "Open Web Editor", portable, "Open in browser");
        String playerPlain = PlainTextComponentSerializer.plainText().serialize(playerComp);
        assertTrue(playerPlain.contains("[Open Web Editor]"), playerPlain);
        assertTrue(playerPlain.contains("[Copy URL]"), playerPlain);
        assertFalse(playerPlain.contains("#data=sp1_"), playerPlain);
        assertEquals(ClickEvent.openUrl(portable), playerComp.children().get(1).clickEvent());
        assertEquals(ClickEvent.copyToClipboard(portable), playerComp.children().get(3).clickEvent());

        Component consoleComp = StonyPermsPlugin.buildPaperUrlComponent(
                false, "[StonyPerms] Web Editor link:", "Open Web Editor", portable, "Open in browser");
        assertTrue(PlainTextComponentSerializer.plainText().serialize(consoleComp).contains(portable));
    }

    @Test
    void commandLineComponentUsesRunOrSuggestClicksForPlayersAndPlainForConsole() {
        Component run = StonyPermsPlugin.buildPaperCommandLineComponent(
                true, "/sp info", "/sp info", "Show system stats", true);
        String runPlain = PlainTextComponentSerializer.plainText().serialize(run);
        assertTrue(runPlain.contains("/sp info"), runPlain);
        assertTrue(runPlain.contains("Show system stats"), runPlain);
        assertEquals(ClickEvent.runCommand("/sp info"), run.children().get(0).clickEvent());

        Component suggest = StonyPermsPlugin.buildPaperCommandLineComponent(
                true, "/sp user <player> info", "/sp user Steve info", "Show user info", false);
        assertEquals(ClickEvent.suggestCommand("/sp user Steve info"), suggest.children().get(0).clickEvent());

        Component console = StonyPermsPlugin.buildPaperCommandLineComponent(
                false, "/sp info", "/sp info", "Show system stats", true);
        assertEquals(null, console.clickEvent());
        assertEquals("/sp info - Show system stats", PlainTextComponentSerializer.plainText().serialize(console));
    }

    @Test
    void commandLineComponentPreservesLiteralAmpersandColorCodesInExamples() {
        String syntax = "/sp group vip meta setprefix 100 \"&a[VIP] \"";

        Component player = StonyPermsPlugin.buildPaperCommandLineComponent(true, syntax, syntax, "", false);
        String playerPlain = PlainTextComponentSerializer.plainText().serialize(player);
        assertTrue(playerPlain.contains("&a[VIP] "), playerPlain);
        assertTrue(playerPlain.contains(syntax), playerPlain);
        assertEquals(NamedTextColor.AQUA, player.children().get(0).color());
        assertEquals(ClickEvent.suggestCommand(syntax), player.children().get(0).clickEvent());

        Component console = StonyPermsPlugin.buildPaperCommandLineComponent(
                false, syntax, syntax, "Set a green VIP prefix", false);
        String consolePlain = PlainTextComponentSerializer.plainText().serialize(console);
        assertTrue(consolePlain.contains("&a[VIP] "), consolePlain);
        assertEquals(syntax + " - Set a green VIP prefix", consolePlain);
        assertEquals(null, console.clickEvent());
    }

    @Test
    void buttonRowComponentRendersClickableChipsAndPlainFallback() {
        var buttons = java.util.List.of(
                dev.stonyperms.core.cmd.CommandPlatform.ChatButton.run("[Prev]", "/sp help 1", "Go to page 1"),
                dev.stonyperms.core.cmd.CommandPlatform.ChatButton.disabled("[2]", true),
                dev.stonyperms.core.cmd.CommandPlatform.ChatButton.suggest("[Go]", "/sp help 3", "Insert page 3"),
                dev.stonyperms.core.cmd.CommandPlatform.ChatButton.disabled("...", false));
        Component row = StonyPermsPlugin.buildPaperButtonRowComponent(true, "Pages:", buttons, "Page 2/4");
        String plain = PlainTextComponentSerializer.plainText().serialize(row);
        assertTrue(plain.contains("Pages:"), plain);
        assertTrue(plain.contains("[Prev]"), plain);
        assertTrue(plain.contains("[2]"), plain);
        assertTrue(plain.contains("[Go]"), plain);
        assertTrue(plain.contains("..."), plain);
        // Children interleave spaces between buttons: [space, Prev, space, [2], space, [Go], space, ...]
        assertEquals(ClickEvent.runCommand("/sp help 1"), row.children().get(1).clickEvent());
        assertEquals(null, row.children().get(3).clickEvent());
        assertEquals(ClickEvent.suggestCommand("/sp help 3"), row.children().get(5).clickEvent());
        assertEquals(null, row.children().get(7).clickEvent());

        Component console = StonyPermsPlugin.buildPaperButtonRowComponent(
                false, "Pages:", buttons, "Page 2/4 - run /sp help 3 for next page.");
        assertEquals(null, console.clickEvent());
        assertTrue(console.children().isEmpty());
        assertEquals("Page 2/4 - run /sp help 3 for next page.",
                PlainTextComponentSerializer.plainText().serialize(console));
    }
}
