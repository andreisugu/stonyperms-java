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

        // The message boundary is located on the raw template before any placeholder
        // substitution so player-controlled values cannot hijack or split chat output.
        int idx = effective.indexOf("{message}");
        String beforeRaw;
        String afterRaw;
        if (idx < 0) {
            beforeRaw = effective + " ";
            afterRaw = "";
        } else {
            beforeRaw = effective.substring(0, idx);
            afterRaw = effective.substring(idx + "{message}".length());
        }
        String before = substitutePlaceholders(beforeRaw, prefix, suffix, name, primaryGroup);
        String after = substitutePlaceholders(afterRaw, prefix, suffix, name, primaryGroup);
        return new ChatParts(before, after);
    }

    private static String substitutePlaceholders(
            String template, String prefix, String suffix, String name, String primaryGroup) {
        if (template == null || template.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder(template.length() + 16);
        int i = 0;
        while (i < template.length()) {
            if (template.charAt(i) == '{') {
                int close = template.indexOf('}', i + 1);
                if (close > i) {
                    String token = template.substring(i, close + 1);
                    String replacement = switch (token) {
                        case "{prefix}" -> prefix;
                        case "{suffix}" -> suffix;
                        case "{name}", "{player}", "{username}" -> name;
                        case "{displayname}" -> prefix + name + suffix;
                        case "{group}" -> primaryGroup;
                        default -> null;
                    };
                    if (replacement != null) {
                        out.append(replacement);
                        i = close + 1;
                        continue;
                    }
                }
            }
            out.append(template.charAt(i));
            i++;
        }
        return out.toString();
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
            } else if ((chars[i + 1] == 'x' || chars[i + 1] == 'X')
                    && isRepeatedHexCode(chars, i)) {
                chars[i] = '\u00a7';
                chars[i + 1] = 'x';
                for (int j = i + 2; j < i + 14; j++) {
                    if ((j - i) % 2 == 0) {
                        chars[j] = '\u00a7';
                    } else {
                        chars[j] = Character.toLowerCase(chars[j]);
                    }
                }
                i += 13;
            } else if (COLOR_CODES.indexOf(chars[i + 1]) >= 0) {
                chars[i] = '\u00a7';
                chars[i + 1] = Character.toLowerCase(chars[i + 1]);
            }
        }
        return new String(chars);
    }

    /** Validates the repeated {@code &x&R&R&G&G&B&B} hex format starting at markerIndex. */
    private static boolean isRepeatedHexCode(char[] chars, int markerIndex) {
        if (markerIndex + 13 >= chars.length) {
            return false;
        }
        char marker = chars[markerIndex];
        if (marker != '&' && marker != '\u00a7') {
            return false;
        }
        if (Character.toLowerCase(chars[markerIndex + 1]) != 'x') {
            return false;
        }
        for (int k = 0; k < 6; k++) {
            int m = markerIndex + 2 + (k * 2);
            char sep = chars[m];
            if (sep != '&' && sep != '\u00a7') {
                return false;
            }
            if (!isHexDigit(chars[m + 1])) {
                return false;
            }
        }
        return true;
    }

    private static String repeatedHexRgb(String s, int markerIndex) {
        if (markerIndex + 13 >= s.length()) {
            return null;
        }
        char marker = s.charAt(markerIndex);
        if (marker != '&' && marker != '\u00a7') {
            return null;
        }
        if (Character.toLowerCase(s.charAt(markerIndex + 1)) != 'x') {
            return null;
        }
        StringBuilder hex = new StringBuilder(6);
        for (int k = 0; k < 6; k++) {
            int m = markerIndex + 2 + (k * 2);
            char sep = s.charAt(m);
            if (sep != '&' && sep != '\u00a7') {
                return null;
            }
            char digit = s.charAt(m + 1);
            if (!isHexDigit(digit)) {
                return null;
            }
            hex.append(Character.toLowerCase(digit));
        }
        return hex.toString();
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
            if ((next == 'x' || next == 'X') && repeatedHexRgb(input, i) != null) {
                activeColor = '\0';
                i += 13;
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
            String repeated = repeatedHexRgb(input, i);
            if (repeated != null) {
                activeHex = "#" + repeated;
                i += 13;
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

    private static final int[] LEGACY_PALETTE_RGB = {
            0x000000, // 0 black
            0x0000AA, // 1 dark_blue
            0x00AA00, // 2 dark_green
            0x00AAAA, // 3 dark_aqua
            0xAA0000, // 4 dark_red
            0xAA00AA, // 5 dark_purple
            0xFFAA00, // 6 gold
            0xAAAAAA, // 7 gray
            0x555555, // 8 dark_gray
            0x5555FF, // 9 blue
            0x55FF55, // a green
            0x55FFFF, // b aqua
            0xFF5555, // c red
            0xFF55FF, // d light_purple
            0xFFFF55, // e yellow
            0xFFFFFF  // f white
    };
    private static final char[] LEGACY_PALETTE_CODES = {
            '0', '1', '2', '3', '4', '5', '6', '7', '8', '9', 'a', 'b', 'c', 'd', 'e', 'f'
    };

    /** Maps a {@code #rrggbb} hex color string to the nearest vanilla legacy color code ('0'-'9', 'a'-'f'), or {@code '\0'} if invalid. */
    public static char nearestLegacyColorCode(String hex) {
        if (hex == null) {
            return '\0';
        }
        String clean = hex.startsWith("#") ? hex.substring(1) : hex;
        if (clean.length() != 6 || !isHexColor(clean, 0)) {
            return '\0';
        }
        return nearestLegacyColorCode(Integer.parseInt(clean, 16));
    }

    /** Maps a 24-bit RGB integer to the nearest vanilla legacy color code ('0'-'9', 'a'-'f') by squared Euclidean RGB distance. */
    public static char nearestLegacyColorCode(int rgb) {
        int r = (rgb >> 16) & 0xFF;
        int g = (rgb >> 8) & 0xFF;
        int b = rgb & 0xFF;
        char bestCode = 'f';
        int bestDist = Integer.MAX_VALUE;
        for (int i = 0; i < LEGACY_PALETTE_RGB.length; i++) {
            int p = LEGACY_PALETTE_RGB[i];
            int dr = r - ((p >> 16) & 0xFF);
            int dg = g - ((p >> 8) & 0xFF);
            int db = b - (p & 0xFF);
            int dist = dr * dr + dg * dg + db * db;
            if (dist < bestDist) {
                bestDist = dist;
                bestCode = LEGACY_PALETTE_CODES[i];
            }
        }
        return bestCode;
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
            if (nickname == null || nickname.isBlank()) {
                nickname = user.meta().get("nick");
            }
            if (nickname != null && !nickname.isBlank()) {
                String sanitized = sanitizeNickname(nickname.trim());
                if (!sanitized.isBlank()) {
                    return sanitized;
                }
            }
        }
        if (fallbackName != null && !fallbackName.isEmpty()) {
            return fallbackName;
        }
        return user == null ? "" : user.username();
    }

    /**
     * Untrusted nicknames must never inject legacy or hex color/formatting codes into
     * chat or display names. Strips section signs, {@code §}/{@code &} color codes,
     * {@code &#RRGGBB}, and {@code &x&R&R&G&G&B&B} sequences.
     */
    public static String sanitizeNickname(String nickname) {
        if (nickname == null || nickname.isEmpty()) {
            return "";
        }
        String current = nickname;
        while (true) {
            String next = stripColorCodesOnce(current);
            if (next.equals(current)) {
                return current;
            }
            current = next;
        }
    }

    private static String stripColorCodesOnce(String nickname) {
        StringBuilder out = new StringBuilder(nickname.length());
        int i = 0;
        while (i < nickname.length()) {
            char c = nickname.charAt(i);
            if (c == '\u00a7') {
                if (i + 1 < nickname.length()) {
                    char next = nickname.charAt(i + 1);
                    if (next == '#' && i + 7 < nickname.length() && isHexColor(nickname, i + 2)) {
                        i += 8;
                        continue;
                    }
                    if (repeatedHexRgb(nickname, i) != null) {
                        i += 14;
                        continue;
                    }
                    if (COLOR_CODES.indexOf(next) >= 0) {
                        i += 2;
                        continue;
                    }
                }
                i++;
                continue;
            }
            if (c == '&') {
                if (i + 1 < nickname.length()) {
                    char next = nickname.charAt(i + 1);
                    if (next == '#' && i + 7 < nickname.length() && isHexColor(nickname, i + 2)) {
                        i += 8;
                        continue;
                    }
                    if (repeatedHexRgb(nickname, i) != null) {
                        i += 14;
                        continue;
                    }
                    if (COLOR_CODES.indexOf(next) >= 0) {
                        i += 2;
                        continue;
                    }
                }
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }
}
