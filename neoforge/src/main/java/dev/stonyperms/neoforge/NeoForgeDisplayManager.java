package dev.stonyperms.neoforge;

import dev.stonyperms.core.DisplayFormat;
import dev.stonyperms.core.GroupRef;
import dev.stonyperms.core.Snapshot;
import dev.stonyperms.core.UserInfo;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.scores.PlayerTeam;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;

/**
 * Applies scoreboard PlayerTeam prefixes, suffixes, colors, and tab sorting on
 * NeoForge servers, and formats chat lines according to StonyPerms snapshots.
 */
public final class NeoForgeDisplayManager {

    static final String TEAM_PREFIX = "sp_";
    private static final int WEIGHT_BIAS = 0x80000;
    private static final int WEIGHT_MIN = -WEIGHT_BIAS;
    private static final int WEIGHT_MAX = WEIGHT_BIAS - 1;
    private static final long HASH_MOD = 78_364_164_096L; // 36^7 (7 base-36 chars, ~36.2 bits)

    private NeoForgeDisplayManager() {
    }

    public static String teamNameFor(Snapshot snapshot) {
        if (snapshot == null) {
            return TEAM_PREFIX + "7ffff_0000000";
        }
        UserInfo user = snapshot.user();
        int weight = resolveWeight(snapshot);
        int clamped = Math.max(WEIGHT_MIN, Math.min(WEIGHT_MAX, weight));
        int shifted = clamped + WEIGHT_BIAS; // 0x00000..0xFFFFF (0 maps to 0x80000)
        int inverted = 0xFFFFF - shifted;    // higher weight sorts earlier lexicographically
        String hash = shortHash(clamped + "\0" + user.prefix() + "\0" + user.suffix());
        return String.format(Locale.ROOT, "%s%05x_%s", TEAM_PREFIX, inverted, hash);
    }

    private static String shortHash(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            long raw = 0L;
            for (int i = 0; i < 6; i++) {
                raw = (raw << 8) | (digest[i] & 0xFFL);
            }
            long bounded = Long.remainderUnsigned(raw, HASH_MOD);
            String base36 = Long.toString(bounded, 36);
            return "0".repeat(Math.max(0, 7 - base36.length())) + base36;
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    public static void apply(MinecraftServer server, ServerPlayer player, Snapshot snapshot, NeoForgeRuntime runtime) {
        if (server == null || player == null || runtime == null) {
            return;
        }
        if (!runtime.config().displayEnabled()) {
            clear(server, player.getScoreboardName());
            return;
        }
        if (runtime.isOpBypassed(server, player)) {
            clear(server, player.getScoreboardName());
            return;
        }
        if (snapshot == null) {
            if (runtime.config().failClosed()) {
                clear(server, player.getScoreboardName());
            }
            return;
        }

        UserInfo user = snapshot.user();
        ServerScoreboard board = server.getScoreboard();
        String playerName = player.getScoreboardName();
        String targetTeamName = teamNameFor(snapshot);

        PlayerTeam existing = board.getPlayersTeam(playerName);
        if (!canManageExistingTeam(existing == null ? null : existing.getName())) {
            // Respect teams owned by other mods/plugins; never hijack or remove them.
            return;
        }
        if (existing != null && !existing.getName().equals(targetTeamName)) {
            board.removePlayerFromTeam(playerName, existing);
            if (existing.getPlayers().isEmpty()) {
                board.removePlayerTeam(existing);
            }
            existing = null;
        }

        PlayerTeam team = board.getPlayerTeam(targetTeamName);
        if (team == null) {
            team = board.addPlayerTeam(targetTeamName);
        }
        team.setPlayerPrefix(NeoForgeLegacyText.parse(user.prefix()));
        team.setPlayerSuffix(NeoForgeLegacyText.parse(user.suffix()));
        team.setColor(NeoForgeLegacyText.trailingTeamColor(user.prefix()));

        if (existing != team) {
            board.addPlayerToTeam(playerName, team);
        }
    }

    static boolean canManageExistingTeam(String existingTeamName) {
        return existingTeamName == null || existingTeamName.startsWith(TEAM_PREFIX);
    }

    public static void clear(MinecraftServer server, String scoreboardName) {
        if (server == null || scoreboardName == null || scoreboardName.isEmpty()) {
            return;
        }
        ServerScoreboard board = server.getScoreboard();
        PlayerTeam existing = board.getPlayersTeam(scoreboardName);
        if (existing != null && existing.getName().startsWith(TEAM_PREFIX)) {
            board.removePlayerFromTeam(scoreboardName, existing);
            if (existing.getPlayers().isEmpty()) {
                board.removePlayerTeam(existing);
            }
        }
    }

    public static Component formatChatMessage(String format, UserInfo user, String username, String rawMessage) {
        DisplayFormat.ChatParts parts = DisplayFormat.formatChatParts(format, user, username);
        MutableComponent line = NeoForgeLegacyText.parse(parts.beforeMessage());
        line.append(Component.literal(rawMessage == null ? "" : rawMessage)
                .setStyle(NeoForgeLegacyText.trailingStyle(parts.beforeMessage())));
        if (!parts.afterMessage().isEmpty()) {
            line.append(NeoForgeLegacyText.parse(parts.afterMessage()));
        }
        return line;
    }

    private static int resolveWeight(Snapshot snapshot) {
        String primary = snapshot.user().primaryGroup();
        int bestAny = Integer.MIN_VALUE;
        boolean found = false;
        for (GroupRef ref : snapshot.groups()) {
            if (!found || ref.weight() > bestAny) {
                bestAny = ref.weight();
                found = true;
            }
            if (!primary.isEmpty() && ref.name().equalsIgnoreCase(primary)) {
                return ref.weight();
            }
        }
        return found ? bestAny : 0;
    }
}
