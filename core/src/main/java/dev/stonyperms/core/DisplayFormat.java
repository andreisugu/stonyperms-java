package dev.stonyperms.core;

/** Shared chat and display-name formatting helpers for StonyPerms Java. */
public final class DisplayFormat {

    public static final String DEFAULT_CHAT_FORMAT = "{prefix}{name}{suffix}&r&7: &f{message}";
    private static final String COLOR_CODES = "0123456789abcdefklmnorABCDEFKLMNOR";

    private DisplayFormat() {
    }

    public record ChatParts(String beforeMessage, String afterMessage) {
    }

    public static String normalizeChatFormat(String format) {
        return format == null || format.isBlank() ? DEFAULT_CHAT_FORMAT : format;
    }

    public static String formatDisplayName(UserInfo user, String fallbackName) {
        String name = resolveName(user, fallbackName);
        String prefix = user == null ? "" : user.prefix();
        String suffix = user == null ? "" : user.suffix();
        return prefix + name + suffix;
    }

    public static ChatParts formatChatParts(String template, UserInfo user, String fallbackName) {
        String effective = normalizeChatFormat(template);
        String name = resolveName(user, fallbackName);
        String prefix = user == null ? "" : user.prefix();
        String suffix = user == null ? "" : user.suffix();
        String primaryGroup = user == null || user.primaryGroup().isEmpty() ? "default" : user.primaryGroup();

        String substituted = effective
                .replace("{prefix}", prefix)
                .replace("{suffix}", suffix)
                .replace("{name}", name)
                .replace("{player}", name)
                .replace("{username}", name)
                .replace("{displayname}", prefix + name + suffix)
                .replace("{group}", primaryGroup);

        int idx = substituted.indexOf("{message}");
        if (idx < 0) {
            return new ChatParts(substituted + " ", "");
        }
        return new ChatParts(substituted.substring(0, idx), substituted.substring(idx + "{message}".length()));
    }

    /**
     * Translates '&' legacy color/formatting codes (and {@code &#RRGGBB} hex colors)
     * to section signs ('§') when followed by a valid code.
     */
    public static String translateAlternateColorCodes(String input) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        char[] chars = input.toCharArray();
        for (int i = 0; i < chars.length - 1; i++) {
            if (chars[i] != '&') {
                continue;
            }
            if (chars[i + 1] == '#' && i + 7 < chars.length && isHexColor(chars, i + 2)) {
                chars[i] = '\u00a7';
                for (int j = i + 2; j < i + 8; j++) {
                    chars[j] = Character.toLowerCase(chars[j]);
                }
                i += 7;
            } else if (COLOR_CODES.indexOf(chars[i + 1]) >= 0) {
                chars[i] = '\u00a7';
                chars[i + 1] = Character.toLowerCase(chars[i + 1]);
            }
        }
        return new String(chars);
    }

    /**
     * Returns the last active legacy color character ('0'-'9', 'a'-'f') in {@code input},
     * or {@code '\0'} if no legacy color is active (including after {@code &r} or a {@code &#RRGGBB} hex color).
     */
    public static char trailingColorCode(String input) {
        if (input == null || input.isEmpty()) {
            return '\0';
        }
        char activeColor = '\0';
        for (int i = 0; i < input.length() - 1; i++) {
            char marker = input.charAt(i);
            if (marker != '&' && marker != '\u00a7') {
                continue;
            }
            char next = input.charAt(i + 1);
            if (next == '#' && i + 7 < input.length() && isHexColor(input, i + 2)) {
                activeColor = '\0';
                i += 7;
                continue;
            }
            char code = Character.toLowerCase(next);
            if ((code >= '0' && code <= '9') || (code >= 'a' && code <= 'f')) {
                activeColor = code;
                i++;
            } else if (code == 'r') {
                activeColor = '\0';
                i++;
            } else if (code >= 'k' && code <= 'o') {
                i++;
            }
        }
        return activeColor;
    }

    /**
     * Returns the last active {@code #rrggbb} hex color in {@code input}, or {@code null} if the
     * trailing color is a legacy code, reset, or absent.
     */
    public static String trailingHexColor(String input) {
        if (input == null || input.isEmpty()) {
            return null;
        }
        String activeHex = null;
        for (int i = 0; i < input.length() - 1; i++) {
            char marker = input.charAt(i);
            if (marker != '&' && marker != '\u00a7') {
                continue;
            }
            char next = input.charAt(i + 1);
            if (next == '#' && i + 7 < input.length() && isHexColor(input, i + 2)) {
                activeHex = "#" + input.substring(i + 2, i + 8).toLowerCase(java.util.Locale.ROOT);
                i += 7;
                continue;
            }
            char code = Character.toLowerCase(next);
            if ((code >= '0' && code <= '9') || (code >= 'a' && code <= 'f') || code == 'r') {
                activeHex = null;
                i++;
            } else if (code >= 'k' && code <= 'o') {
                i++;
            }
        }
        return activeHex;
    }

    private static boolean isHexColor(char[] chars, int start) {
        for (int j = start; j < start + 6; j++) {
            if (!isHexDigit(chars[j])) {
                return false;
            }
        }
        return true;
    }

    private static boolean isHexColor(String s, int start) {
        for (int j = start; j < start + 6; j++) {
            if (!isHexDigit(s.charAt(j))) {
                return false;
            }
        }
        return true;
    }

    private static boolean isHexDigit(char c) {
        return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
    }

    private static String resolveName(UserInfo user, String fallbackName) {
        if (user != null) {
            String nickname = user.meta().get("nickname");
            if (nickname != null && !nickname.isBlank()) {
                return nickname.trim();
            }
        }
        if (fallbackName != null && !fallbackName.isEmpty()) {
            return fallbackName;
        }
        return user == null ? "" : user.username();
    }
}
