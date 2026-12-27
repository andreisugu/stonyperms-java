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
        assertEquals(ClickEvent.openUrl(portable), playerComp.children().get(0).clickEvent());
        assertEquals(ClickEvent.copyToClipboard(portable), playerComp.children().get(2).clickEvent());

        Component consoleComp = StonyPermsPlugin.buildPaperUrlComponent(
                false, "[StonyPerms] Web Editor link:", "Open Web Editor", portable, "Open in browser");
        assertTrue(PlainTextComponentSerializer.plainText().serialize(consoleComp).contains(portable));
    }
}
