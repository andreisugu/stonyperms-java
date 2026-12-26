package dev.stonyperms.paper;

import dev.stonyperms.core.UserInfo;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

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
}
