package dev.stonyperms.core;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DisplayFormatTest {

    @Test
    void formatsPrimaryGroupDisplayAndChatWithoutParsingMessagePlaceholder() {
        UserInfo vip = new UserInfo("uuid-1", "Andrei", "vip", false, Map.of(), "&a[VIP] ", " &e*");

        assertEquals("&a[VIP] Andrei &e*", DisplayFormat.formatDisplayName(vip, "Andrei"));

        DisplayFormat.ChatParts parts = DisplayFormat.formatChatParts(
                "{prefix}{name}{suffix}&r&7: &f{message}", vip, "Andrei");
        assertEquals("&a[VIP] Andrei &e*&r&7: &f", parts.beforeMessage());
        assertEquals("", parts.afterMessage());
    }


    @Test
    void prefersNetworkNicknameFromUserMeta() {
        UserInfo nicked = new UserInfo("uuid-1", "Andrei", "mvp", false,
                Map.of("nickname", "&bShadow"), "&b[MVP] ", "");

        assertEquals("&b[MVP] Shadow", DisplayFormat.formatDisplayName(nicked, "Andrei"));

        DisplayFormat.ChatParts parts = DisplayFormat.formatChatParts(
                "{prefix}{name}{suffix}&r&7: &f{message}", nicked, "Andrei");
        assertEquals("&b[MVP] Shadow&r&7: &f", parts.beforeMessage());
    }

    @Test
    void translatesLegacyCodesAndExtractsTrailingActiveColor() {
        assertEquals("\u00a74[Owner] \u00a7lAndrei & notacode",
                DisplayFormat.translateAlternateColorCodes("&4[Owner] &LAndrei & notacode"));
        assertEquals('4', DisplayFormat.trailingColorCode("&4&l[Owner] "));
        assertEquals('\0', DisplayFormat.trailingColorCode("&4[Owner] &r"));
        assertEquals('7', DisplayFormat.trailingColorCode("&7"));
        assertEquals("\u00a7#ff55aa\u2605 [VIP] ", DisplayFormat.translateAlternateColorCodes("&#FF55AA\u2605 [VIP] "));
        assertEquals("#ff55aa", DisplayFormat.trailingHexColor("&a[Old] &#FF55AA[New] "));
        assertEquals('\0', DisplayFormat.trailingColorCode("&a[Old] &#FF55AA[New] "));
        assertEquals(null, DisplayFormat.trailingHexColor("&#FF55AA[New] &f"));
        assertEquals(null, DisplayFormat.trailingHexColor("&#FF55AA[New] &r"));
    }

    @Test
    void sanitizeNicknameStripsNestedColorCodePayloadsToFixedPoint() {
        assertEquals("Steve", DisplayFormat.sanitizeNickname("&&0kSteve"));
        assertEquals("Evil", DisplayFormat.sanitizeNickname("&&acEvil"));
        assertEquals("Bob", DisplayFormat.sanitizeNickname("&&0#ff0000Bob"));
        assertEquals("Evil", DisplayFormat.sanitizeNickname("&&#000000cEvil"));
        assertEquals("Clean", DisplayFormat.sanitizeNickname("&§0kClean"));
        assertEquals("Plain", DisplayFormat.sanitizeNickname("&&0a&lPlain"));
        assertEquals("&Plain", DisplayFormat.sanitizeNickname("&&0&a&lPlain"));
    }
}
