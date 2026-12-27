package dev.stonyperms.neoforge;

import dev.stonyperms.core.GroupRef;
import dev.stonyperms.core.Snapshot;
import dev.stonyperms.core.UserInfo;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.TextColor;
import net.minecraft.world.scores.TeamColor;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NeoForgeDisplayManagerTest {

    @Test
    void sortsHigherWeightFirstWithinScoreboardLimit() {
        Snapshot owner = new Snapshot(1, 1L, "", 60,
                new UserInfo("u1", "Steve", "owner", false, Map.of(), "&4[Owner] ", ""),
                List.of(new GroupRef("owner", "Owner", 1000)), List.of());
        Snapshot member = new Snapshot(1, 1L, "", 60,
                new UserInfo("u2", "Alex", "default", false, Map.of(), "&7", ""),
                List.of(new GroupRef("default", "Default", 0)), List.of());

        String ownerTeam = NeoForgeDisplayManager.teamNameFor(owner);
        String memberTeam = NeoForgeDisplayManager.teamNameFor(member);
        assertTrue(ownerTeam.length() <= 16 && memberTeam.length() <= 16);
        assertTrue(ownerTeam.compareTo(memberTeam) < 0);
    }

    @Test
    void extractsTrailingTeamColorFromPrefix() {
        assertEquals(Optional.of(TeamColor.RED), NeoForgeLegacyText.trailingTeamColor("&c[Admin] "));
        assertEquals(Optional.of(TeamColor.AQUA), NeoForgeLegacyText.trailingTeamColor("&7[&bVIP&b] "));
        assertEquals(Optional.empty(), NeoForgeLegacyText.trailingTeamColor("&a[VIP] &r"));
        assertEquals(Optional.empty(), NeoForgeLegacyText.trailingTeamColor("plain"));
    }

    @Test
    void formatsChatWithPrefixSuffixAndNickname() {
        UserInfo user = new UserInfo(
                "u1", "Steve", "vip", false, Map.of("nickname", "Stevie"), "&6[VIP] ", " &7*");
        Component rendered = NeoForgeDisplayManager.formatChatMessage(
                "{prefix}{name}{suffix}&r&7: &f{message}", user, "Steve", "hello neo!");
        assertEquals("[VIP] Stevie *: hello neo!", rendered.getString());
        assertEquals(TextColor.fromLegacyFormat(ChatFormatting.WHITE),
                NeoForgeLegacyText.trailingStyle("&6[VIP] Stevie &7*&r&7: &f").getColor());

        Component hexPrefix = NeoForgeLegacyText.parse("&#22CC88\u2605 [Neo] ");
        assertEquals("\u2605 [Neo] ", hexPrefix.getString());
        assertEquals(TextColor.fromRgb(0x22CC88),
                NeoForgeLegacyText.trailingStyle("&#22CC88\u2605 [Neo] ").getColor());
    }

    @Test
    void supportsNegativeWeightsHexTeamColorsAndDoesNotHijackForeignTeams() {
        Snapshot member = new Snapshot(1, 1L, "", 60,
                new UserInfo("u1", "A", "default", false, Map.of(), "&7", ""),
                List.of(new GroupRef("default", "Default", 0)), List.of());
        Snapshot negative = new Snapshot(1, 1L, "", 60,
                new UserInfo("u2", "B", "muted", false, Map.of(), "&8", ""),
                List.of(new GroupRef("muted", "Muted", -50)), List.of());
        String memberTeam = NeoForgeDisplayManager.teamNameFor(member);
        String negTeam = NeoForgeDisplayManager.teamNameFor(negative);
        assertTrue(memberTeam.length() <= 16 && negTeam.length() <= 16);
        assertTrue(memberTeam.compareTo(negTeam) < 0,
                "weight 0 (" + memberTeam + ") should sort before weight -50 (" + negTeam + ")");

        // Hex prefixes map to nearest vanilla TeamColor.
        assertEquals(Optional.of(TeamColor.RED), NeoForgeLegacyText.trailingTeamColor("&#FF5555[Admin] "));
        assertEquals(Optional.of(TeamColor.GREEN), NeoForgeLegacyText.trailingTeamColor("&x&5&5&f&f&5&5[VIP] "));
        assertEquals(Optional.of(TeamColor.GOLD), NeoForgeLegacyText.trailingTeamColor("&#FFAA00[Helper] "));

        // Never hijack a player already placed in another mod's non-sp_ team.
        assertTrue(NeoForgeDisplayManager.canManageExistingTeam(null));
        assertTrue(NeoForgeDisplayManager.canManageExistingTeam("sp_7ffff_abc1234"));
        org.junit.jupiter.api.Assertions.assertFalse(NeoForgeDisplayManager.canManageExistingTeam("other_mod_team"));
        org.junit.jupiter.api.Assertions.assertFalse(NeoForgeDisplayManager.canManageExistingTeam("vanish"));
    }
}
