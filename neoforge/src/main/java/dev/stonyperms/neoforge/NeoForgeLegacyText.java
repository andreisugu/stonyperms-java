package dev.stonyperms.neoforge;

import dev.stonyperms.core.DisplayFormat;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.network.chat.TextColor;
import net.minecraft.world.scores.TeamColor;

import java.util.Optional;

/** Converts legacy '&' / '§' (and {@code &#RRGGBB} hex) StonyPerms affixes into Minecraft Components and TeamColors. */
public final class NeoForgeLegacyText {

    private NeoForgeLegacyText() {
    }

    public static MutableComponent parse(String legacy) {
        MutableComponent root = Component.empty();
        if (legacy == null || legacy.isEmpty()) {
            return root;
        }

        Style style = Style.EMPTY;
        StringBuilder run = new StringBuilder();
        for (int i = 0; i < legacy.length(); i++) {
            char ch = legacy.charAt(i);
            if ((ch == '&' || ch == '\u00a7') && i + 1 < legacy.length()) {
                int hexLen = hexCodeLength(legacy, i);
                if (hexLen > 0) {
                    int rgb = parseHexRgb(legacy, i);
                    if (!run.isEmpty()) {
                        root.append(Component.literal(run.toString()).setStyle(style));
                        run.setLength(0);
                    }
                    style = Style.EMPTY.withColor(TextColor.fromRgb(rgb));
                    i += hexLen - 1;
                    continue;
                }
                ChatFormatting fmt = ChatFormatting.getByCode(Character.toLowerCase(legacy.charAt(i + 1)));
                if (fmt != null) {
                    if (!run.isEmpty()) {
                        root.append(Component.literal(run.toString()).setStyle(style));
                        run.setLength(0);
                    }
                    style = applyFormat(style, fmt);
                    i++;
                    continue;
                }
            }
            run.append(ch);
        }
        if (!run.isEmpty()) {
            root.append(Component.literal(run.toString()).setStyle(style));
        }
        return root;
    }

    public static Style trailingStyle(String legacy) {
        if (legacy == null || legacy.isEmpty()) {
            return Style.EMPTY;
        }
        Style style = Style.EMPTY;
        for (int i = 0; i < legacy.length() - 1; i++) {
            char ch = legacy.charAt(i);
            if (ch == '&' || ch == '\u00a7') {
                int hexLen = hexCodeLength(legacy, i);
                if (hexLen > 0) {
                    int rgb = parseHexRgb(legacy, i);
                    style = Style.EMPTY.withColor(TextColor.fromRgb(rgb));
                    i += hexLen - 1;
                    continue;
                }
                ChatFormatting fmt = ChatFormatting.getByCode(Character.toLowerCase(legacy.charAt(i + 1)));
                if (fmt != null) {
                    style = applyFormat(style, fmt);
                    i++;
                }
            }
        }
        return style;
    }

    private static int hexCodeLength(String s, int markerIndex) {
        char marker = s.charAt(markerIndex);
        if (marker != '&' && marker != '\u00a7') {
            return -1;
        }
        if (markerIndex + 7 < s.length() && s.charAt(markerIndex + 1) == '#') {
            for (int j = markerIndex + 2; j < markerIndex + 8; j++) {
                if (Character.digit(s.charAt(j), 16) < 0) {
                    return -1;
                }
            }
            return 8;
        }
        if (markerIndex + 13 < s.length()
                && Character.toLowerCase(s.charAt(markerIndex + 1)) == 'x') {
            for (int k = 0; k < 6; k++) {
                int m = markerIndex + 2 + (k * 2);
                char sep = s.charAt(m);
                if (sep != '&' && sep != '\u00a7') {
                    return -1;
                }
                if (Character.digit(s.charAt(m + 1), 16) < 0) {
                    return -1;
                }
            }
            return 14;
        }
        return -1;
    }

    private static int parseHexRgb(String s, int markerIndex) {
        int len = hexCodeLength(s, markerIndex);
        if (len < 0) {
            return -1;
        }
        int rgb = 0;
        if (len == 8) {
            for (int j = markerIndex + 2; j < markerIndex + 8; j++) {
                rgb = (rgb << 4) | Character.digit(s.charAt(j), 16);
            }
        } else {
            for (int k = 0; k < 6; k++) {
                rgb = (rgb << 4) | Character.digit(s.charAt(markerIndex + 3 + (k * 2)), 16);
            }
        }
        return rgb;
    }

    public static Optional<TeamColor> trailingTeamColor(String legacy) {
        char code = DisplayFormat.trailingColorCode(legacy);
        if (code == '\0') {
            String hex = DisplayFormat.trailingHexColor(legacy);
            if (hex != null) {
                code = DisplayFormat.nearestLegacyColorCode(hex);
            }
        }
        return Optional.ofNullable(switch (code) {
            case '0' -> TeamColor.BLACK;
            case '1' -> TeamColor.DARK_BLUE;
            case '2' -> TeamColor.DARK_GREEN;
            case '3' -> TeamColor.DARK_AQUA;
            case '4' -> TeamColor.DARK_RED;
            case '5' -> TeamColor.DARK_PURPLE;
            case '6' -> TeamColor.GOLD;
            case '7' -> TeamColor.GRAY;
            case '8' -> TeamColor.DARK_GRAY;
            case '9' -> TeamColor.BLUE;
            case 'a' -> TeamColor.GREEN;
            case 'b' -> TeamColor.AQUA;
            case 'c' -> TeamColor.RED;
            case 'd' -> TeamColor.LIGHT_PURPLE;
            case 'e' -> TeamColor.YELLOW;
            case 'f' -> TeamColor.WHITE;
            default -> null;
        });
    }

    private static Style applyFormat(Style style, ChatFormatting fmt) {
        if (fmt == ChatFormatting.RESET) {
            return Style.EMPTY;
        }
        return style.applyLegacyFormat(fmt);
    }
}
