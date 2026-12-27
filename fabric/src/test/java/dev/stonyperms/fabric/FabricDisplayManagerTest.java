package dev.stonyperms.fabric;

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

class FabricDisplayManagerTest {

    @Test
    void parsesLegacyPrefixTeamColorAndPreservesPlainChatContent() {
        Component prefix = FabricLegacyText.parse("&a[VIP] ");
        assertEquals("[VIP] ", prefix.getString());
        assertEquals(Optional.of(TeamColor.GREEN), FabricLegacyText.trailingTeamColor("&a[VIP] "));
        assertEquals(Optional.empty(), FabricLegacyText.trailingTeamColor("&a[VIP] &r"));

        UserInfo vip = new UserInfo("u1", "Andrei", "vip", false, Map.of(), "&a[VIP] ", "");
        Component chat = FabricDisplayManager.formatChatMessage(
                "{prefix}{name}{suffix}&r&7: &f{message}", vip, "Andrei", "&4raw-text");
        assertEquals("[VIP] Andrei: &4raw-text", chat.getString());
        assertEquals(TextColor.fromLegacyFormat(ChatFormatting.WHITE),
                FabricLegacyText.trailingStyle("&a[VIP] Andrei&r&7: &f").getColor());

        Component hexPrefix = FabricLegacyText.parse("&#FF55AA\u2605 [VIP] ");
        assertEquals("\u2605 [VIP] ", hexPrefix.getString());
        assertEquals(TextColor.fromRgb(0xFF55AA),
                FabricLegacyText.trailingStyle("&#FF55AA\u2605 [VIP] ").getColor());
    }

    @Test
    void teamNamesSortHigherWeightFirstWithinScoreboardLimit() {
        Snapshot owner = new Snapshot(1, 1L, "", 60,
                new UserInfo("u1", "A", "owner", false, Map.of(), "&4[Owner] ", ""),
                List.of(new GroupRef("owner", "Owner", 1000)), List.of());
        Snapshot vip = new Snapshot(1, 1L, "", 60,
                new UserInfo("u2", "B", "vip", false, Map.of(), "&a[VIP] ", ""),
                List.of(new GroupRef("vip", "VIP", 100)), List.of());

        String ownerTeam = FabricDisplayManager.teamNameFor(owner);
        String vipTeam = FabricDisplayManager.teamNameFor(vip);
        assertTrue(ownerTeam.length() <= 16 && vipTeam.length() <= 16);
        assertTrue(ownerTeam.compareTo(vipTeam) < 0,
                "ownerTeam " + ownerTeam + " should sort before vipTeam " + vipTeam);
    }

    @Test
    void supportsNegativeWeightsHexTeamColorsAndDoesNotHijackForeignTeams() {
        Snapshot member = new Snapshot(1, 1L, "", 60,
                new UserInfo("u1", "A", "default", false, Map.of(), "&7", ""),
                List.of(new GroupRef("default", "Default", 0)), List.of());
        Snapshot negative = new Snapshot(1, 1L, "", 60,
                new UserInfo("u2", "B", "muted", false, Map.of(), "&8", ""),
                List.of(new GroupRef("muted", "Muted", -50)), List.of());
        String memberTeam = FabricDisplayManager.teamNameFor(member);
        String negTeam = FabricDisplayManager.teamNameFor(negative);
        assertTrue(memberTeam.length() <= 16 && negTeam.length() <= 16);
        assertTrue(memberTeam.compareTo(negTeam) < 0,
                "weight 0 (" + memberTeam + ") should sort before weight -50 (" + negTeam + ")");

        // Hex prefixes map to nearest vanilla TeamColor.
        assertEquals(Optional.of(TeamColor.RED), FabricLegacyText.trailingTeamColor("&#FF5555[Admin] "));
        assertEquals(Optional.of(TeamColor.GREEN), FabricLegacyText.trailingTeamColor("&x&5&5&f&f&5&5[VIP] "));
        assertEquals(Optional.of(TeamColor.GOLD), FabricLegacyText.trailingTeamColor("&#FFAA00[Helper] "));

        // Never hijack a player already placed in another mod's non-sp_ team.
        assertTrue(FabricDisplayManager.canManageExistingTeam(null));
        assertTrue(FabricDisplayManager.canManageExistingTeam("sp_7ffff_abc1234"));
        org.junit.jupiter.api.Assertions.assertFalse(FabricDisplayManager.canManageExistingTeam("other_mod_team"));
        org.junit.jupiter.api.Assertions.assertFalse(FabricDisplayManager.canManageExistingTeam("vanish"));
    }
}
