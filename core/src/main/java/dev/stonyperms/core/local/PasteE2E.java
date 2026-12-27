package dev.stonyperms.core.local;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.Deflater;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Canonical {@code SP1E} Zero-Knowledge End-to-End Encrypted Ephemeral Paste Protocol
 * implementation matching {@code spec/SPEC.md §11}.
 *
 * <p>Uses only standard JDK cryptography and compression APIs (zero external dependencies).
 */
public final class PasteE2E {

    public static final String DEFAULT_PUBLIC_PASTE_URL = "https://paste.stonyperms.192015145.xyz";
    public static final String APPLY_CODE_PREFIX = "p1_";

    public static final byte[] MAGIC = new byte[]{'S', 'P', '1', 'E'};
    public static final byte VERSION = 0x01;
    public static final int HEADER_LEN = 6;
    public static final int NONCE_LEN = 12;
    public static final int KEY_LEN = 32;
    public static final int TAG_LEN_BITS = 128;
    public static final int TAG_LEN_BYTES = 16;
    public static final int MIN_ENVELOPE_BYTES = 35;

    public static final int MAX_CIPHERTEXT_BYTES = 1 << 20;
    public static final int MAX_SESSION_JSON_BYTES = 4 << 20;
    public static final int MAX_APPLY_JSON_BYTES = 1 << 20;

    public static final byte PURPOSE_EDITOR_SESSION = 0x01;
    public static final byte PURPOSE_EDITOR_APPLY = 0x02;
    public static final byte PURPOSE_TREE_SESSION = 0x03;
    public static final byte PURPOSE_VERBOSE_SESSION = 0x04;

    private static final Pattern PASTE_ID_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{8,32}$");
    private static final Pattern KEY_B64URL_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{43}$");
    private static final Pattern APPLY_CODE_PATTERN =
            Pattern.compile("^p1_([A-Za-z0-9_-]{8,32})\\.([A-Za-z0-9_-]{43})$");

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder B64_URL_ENC = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder B64_URL_DEC = Base64.getUrlDecoder();

    private PasteE2E() {
    }

    /** Encrypted SP1E binary envelope paired with its unpadded base64url 256-bit key. */
    public record SealedPaste(byte[] envelope, String keyBase64Url) {
    }

    /** Parsed {@code p1_{id}.{key}} apply command code. */
    public record ParsedPasteCode(String id, byte[] key) {
    }

    public static boolean isValidPurpose(byte purpose) {
        return purpose >= PURPOSE_EDITOR_SESSION && purpose <= PURPOSE_VERBOSE_SESSION;
    }

    public static boolean isValidPasteId(String id) {
        return id != null && PASTE_ID_PATTERN.matcher(id).matches();
    }

    /** Compresses and encrypts {@code plaintextJson} with a fresh random 256-bit key and 96-bit nonce. */
    public static SealedPaste seal(byte purpose, byte[] plaintextJson) throws IOException {
        byte[] key = new byte[KEY_LEN];
        byte[] nonce = new byte[NONCE_LEN];
        RANDOM.nextBytes(key);
        RANDOM.nextBytes(nonce);
        return sealWithKeyAndNonce(purpose, key, nonce, plaintextJson);
    }

    /** Deterministic variant of {@link #seal(byte, byte[])} for conformance and unit testing. */
    public static SealedPaste sealWithKeyAndNonce(
            byte purpose, byte[] key, byte[] nonce, byte[] plaintextJson) throws IOException {
        if (!isValidPurpose(purpose)) {
            throw new IllegalArgumentException("unsupported SP1E purpose: 0x"
                    + String.format(Locale.ROOT, "%02x", purpose & 0xff));
        }
        if (key == null || key.length != KEY_LEN) {
            throw new IllegalArgumentException("SP1E key must be exactly " + KEY_LEN + " bytes");
        }
        if (nonce == null || nonce.length != NONCE_LEN) {
            throw new IllegalArgumentException("SP1E nonce must be exactly " + NONCE_LEN + " bytes");
        }
        if (plaintextJson == null) {
            throw new IllegalArgumentException("plaintextJson must not be null");
        }
        int maxJson = purpose == PURPOSE_EDITOR_APPLY ? MAX_APPLY_JSON_BYTES : MAX_SESSION_JSON_BYTES;
        if (plaintextJson.length > maxJson) {
            throw new IllegalArgumentException("plaintext JSON exceeds " + maxJson + " bytes");
        }

        byte[] compressed = gzipBestCompression(plaintextJson);
        byte[] header = new byte[]{MAGIC[0], MAGIC[1], MAGIC[2], MAGIC[3], VERSION, purpose};

        byte[] ciphertextAndTag;
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_LEN_BITS, nonce));
            cipher.updateAAD(header);
            ciphertextAndTag = cipher.doFinal(compressed);
        } catch (GeneralSecurityException error) {
            throw new IllegalStateException("AES-256-GCM encryption failed", error);
        }

        int totalLen = HEADER_LEN + NONCE_LEN + ciphertextAndTag.length;
        if (totalLen < MIN_ENVELOPE_BYTES || totalLen > MAX_CIPHERTEXT_BYTES) {
            throw new IllegalArgumentException(
                    "encrypted SP1E envelope size " + totalLen + " outside ["
                            + MIN_ENVELOPE_BYTES + ", " + MAX_CIPHERTEXT_BYTES + "]");
        }

        byte[] envelope = new byte[totalLen];
        System.arraycopy(header, 0, envelope, 0, HEADER_LEN);
        System.arraycopy(nonce, 0, envelope, HEADER_LEN, NONCE_LEN);
        System.arraycopy(ciphertextAndTag, 0, envelope, HEADER_LEN + NONCE_LEN, ciphertextAndTag.length);
        return new SealedPaste(envelope, B64_URL_ENC.encodeToString(key));
    }

    /**
     * Authenticates, decrypts, and decompresses an {@code SP1E} envelope while enforcing
     * magic, version, expected purpose, AAD integrity, exact key length, and decompressed size cap.
     */
    public static byte[] open(byte[] envelope, byte[] key, byte expectedPurpose, int maxJsonBytes) {
        if (!isValidPurpose(expectedPurpose)) {
            throw new IllegalArgumentException("unsupported expected SP1E purpose: 0x"
                    + String.format(Locale.ROOT, "%02x", expectedPurpose & 0xff));
        }
        if (maxJsonBytes <= 0) {
            throw new IllegalArgumentException("maxJsonBytes must be positive");
        }
        if (key == null || key.length != KEY_LEN) {
            throw new IllegalArgumentException("SP1E key must be exactly " + KEY_LEN + " bytes");
        }
        if (envelope == null || envelope.length < MIN_ENVELOPE_BYTES) {
            throw new IllegalArgumentException("SP1E envelope too short (minimum " + MIN_ENVELOPE_BYTES + " bytes)");
        }
        if (envelope.length > MAX_CIPHERTEXT_BYTES) {
            throw new IllegalArgumentException("SP1E envelope exceeds " + MAX_CIPHERTEXT_BYTES + " bytes");
        }
        for (int i = 0; i < MAGIC.length; i++) {
            if (envelope[i] != MAGIC[i]) {
                throw new IllegalArgumentException("invalid SP1E magic header");
            }
        }
        if (envelope[4] != VERSION) {
            throw new IllegalArgumentException("unsupported SP1E version: 0x"
                    + String.format(Locale.ROOT, "%02x", envelope[4] & 0xff));
        }
        if (envelope[5] != expectedPurpose) {
            throw new IllegalArgumentException("SP1E purpose mismatch: expected 0x"
                    + String.format(Locale.ROOT, "%02x", expectedPurpose & 0xff)
                    + ", got 0x" + String.format(Locale.ROOT, "%02x", envelope[5] & 0xff));
        }

        byte[] header = Arrays.copyOfRange(envelope, 0, HEADER_LEN);
        byte[] nonce = Arrays.copyOfRange(envelope, HEADER_LEN, HEADER_LEN + NONCE_LEN);
        byte[] ciphertextAndTag = Arrays.copyOfRange(envelope, HEADER_LEN + NONCE_LEN, envelope.length);
        if (ciphertextAndTag.length < TAG_LEN_BYTES + 1) {
            throw new IllegalArgumentException("SP1E ciphertext truncated");
        }

        byte[] compressed;
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_LEN_BITS, nonce));
            cipher.updateAAD(header);
            compressed = cipher.doFinal(ciphertextAndTag);
        } catch (GeneralSecurityException error) {
            throw new IllegalArgumentException("SP1E authentication or decryption failed", error);
        }

        byte[] plaintext = gunzipBounded(compressed, maxJsonBytes);
        validateUtf8(plaintext);
        return plaintext;
    }

    /** Strictly decodes a 32-byte unpadded base64url key (rejecting padding, wrong length, or non-canonical bits). */
    public static byte[] decodeKeyBase64Url(String raw) {
        if (raw == null || !KEY_B64URL_PATTERN.matcher(raw).matches()) {
            throw new IllegalArgumentException("SP1E key must be 43 unpadded base64url characters");
        }
        byte[] decoded;
        try {
            decoded = B64_URL_DEC.decode(raw);
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("invalid base64url SP1E key", error);
        }
        if (decoded.length != KEY_LEN) {
            throw new IllegalArgumentException("SP1E key must decode to exactly " + KEY_LEN + " bytes");
        }
        if (!B64_URL_ENC.encodeToString(decoded).equals(raw)) {
            throw new IllegalArgumentException("non-canonical base64url SP1E key");
        }
        return decoded;
    }

    /** Strictly parses {@code p1_{id}.{key}} apply codes after trimming surrounding whitespace. */
    public static Optional<ParsedPasteCode> parseApplyCode(String code) {
        if (code == null) {
            return Optional.empty();
        }
        String trimmed = code.trim();
        if (trimmed.isEmpty()) {
            return Optional.empty();
        }
        Matcher matcher = APPLY_CODE_PATTERN.matcher(trimmed);
        if (!matcher.matches()) {
            return Optional.empty();
        }
        String id = matcher.group(1);
        String keyStr = matcher.group(2);
        try {
            byte[] key = decodeKeyBase64Url(keyStr);
            return Optional.of(new ParsedPasteCode(id, key));
        } catch (IllegalArgumentException error) {
            return Optional.empty();
        }
    }

    /**
     * Normalizes and validates {@code web_paste_url}.
     *
     * <p>Returns {@code ""} for null, blank, {@code disabled}, {@code none}, or {@code off}.
     * Otherwise requires {@code https://} (or loopback {@code http://127.0.0.1}, {@code http://localhost},
     * {@code http://[::1]}) with no userinfo, query, or fragment, and strips trailing slashes.
     */
    public static String normalizePasteUrl(String raw) {
        if (raw == null) {
            return "";
        }
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c <= 0x1F || c == 0x7F) {
                throw new IllegalArgumentException("webPasteUrl must not contain control characters");
            }
            if (c == '\\') {
                throw new IllegalArgumentException("webPasteUrl must not contain backslashes");
            }
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()
                || "disabled".equalsIgnoreCase(trimmed)
                || "none".equalsIgnoreCase(trimmed)
                || "off".equalsIgnoreCase(trimmed)) {
            return "";
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c <= 0x20 || c == 0x7F || Character.isWhitespace(c) || Character.isSpaceChar(c)
                    || Character.isISOControl(c)) {
                throw new IllegalArgumentException("webPasteUrl must not contain whitespace or control characters");
            }
        }
        if (trimmed.indexOf('?') >= 0 || trimmed.indexOf('#') >= 0) {
            throw new IllegalArgumentException("webPasteUrl must not contain a query string or fragment");
        }
        int schemeSep = trimmed.indexOf("://");
        if (schemeSep <= 0) {
            throw new IllegalArgumentException("webPasteUrl must be a valid https URL: " + raw);
        }
        String afterScheme = trimmed.substring(schemeSep + 3);
        int slashIdx = afterScheme.indexOf('/');
        String authority = slashIdx >= 0 ? afterScheme.substring(0, slashIdx) : afterScheme;
        if (authority.isEmpty() || authority.indexOf('@') >= 0) {
            throw new IllegalArgumentException("webPasteUrl must not contain userinfo credentials");
        }
        if (authority.endsWith(":") && !authority.endsWith("::")) {
            throw new IllegalArgumentException("webPasteUrl must not contain an empty port: " + raw);
        }
        URI parsed;
        try {
            parsed = URI.create(trimmed);
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("webPasteUrl must be a valid https URL: " + raw, error);
        }
        String scheme = parsed.getScheme() == null ? "" : parsed.getScheme().toLowerCase(Locale.ROOT);
        String host = parsed.getHost();
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("webPasteUrl must include a host: " + raw);
        }
        if ("https".equals(scheme)) {
            // valid
        } else if ("http".equals(scheme) && isLoopbackHost(host)) {
            // loopback HTTP allowed for local testing
        } else {
            throw new IllegalArgumentException(
                    "webPasteUrl must use https:// (or loopback http://127.0.0.1, localhost, [::1]): " + raw);
        }
        if (parsed.getRawUserInfo() != null) {
            throw new IllegalArgumentException("webPasteUrl must not contain userinfo credentials");
        }
        if (parsed.getRawQuery() != null) {
            throw new IllegalArgumentException("webPasteUrl must not contain a query string");
        }
        if (parsed.getRawFragment() != null) {
            throw new IllegalArgumentException("webPasteUrl must not contain a fragment");
        }
        if (parsed.getPort() == 0 || parsed.getPort() > 65535 || parsed.getPort() < -1) {
            throw new IllegalArgumentException("webPasteUrl port out of range: " + raw);
        }
        String normalized = scheme + trimmed.substring(schemeSep);
        while (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized;
    }

    /**
     * Builds a browser URL with the decryption key strictly inside {@code #fragment}.
     * Appends {@code &relay=<encoded>} only when {@code pasteUrl} is non-empty and differs
     * from {@link #DEFAULT_PUBLIC_PASTE_URL}.
     */
    public static String buildBrowserUrl(
            String webBaseUrl, String route, String id, String keyBase64Url, String pasteUrl) {
        if (!isValidPasteId(id)) {
            throw new IllegalArgumentException("invalid paste id");
        }
        decodeKeyBase64Url(keyBase64Url);

        String base = (webBaseUrl == null || webBaseUrl.isBlank())
                ? StandaloneConfig.DEFAULT_WEB_URL : webBaseUrl.trim();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        if (base.isEmpty()) {
            base = StandaloneConfig.DEFAULT_WEB_URL;
        }
        String cleanRoute = route == null ? "" : route.trim();
        while (cleanRoute.startsWith("/")) {
            cleanRoute = cleanRoute.substring(1);
        }

        StringBuilder sb = new StringBuilder(base.length() + cleanRoute.length() + id.length() + keyBase64Url.length() + 32);
        sb.append(base).append('/').append(cleanRoute)
                .append("#p=").append(id).append('.').append(keyBase64Url);

        String normalizedRelay = normalizePasteUrl(pasteUrl);
        if (!normalizedRelay.isEmpty() && !normalizedRelay.equalsIgnoreCase(DEFAULT_PUBLIC_PASTE_URL)) {
            sb.append("&relay=").append(percentEncode(normalizedRelay));
        }
        return sb.toString();
    }

    private static boolean isLoopbackHost(String host) {
        return "127.0.0.1".equals(host)
                || "localhost".equalsIgnoreCase(host)
                || "[::1]".equals(host)
                || "::1".equals(host);
    }

    private static byte[] gzipBestCompression(byte[] input) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(Math.max(64, input.length / 2));
        try (GZIPOutputStream gz = new GZIPOutputStream(baos) {
            {
                this.def.setLevel(Deflater.BEST_COMPRESSION);
            }
        }) {
            gz.write(input);
        }
        return baos.toByteArray();
    }

    private static void validateUtf8(byte[] bytes) {
        try {
            StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes));
        } catch (CharacterCodingException error) {
            throw new IllegalArgumentException("decompressed SP1E payload is not valid UTF-8", error);
        }
    }

    private static byte[] gunzipBounded(byte[] compressed, int maxBytes) {
        try (GZIPInputStream gz = new GZIPInputStream(new ByteArrayInputStream(compressed));
             ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(maxBytes, Math.max(64, compressed.length * 2)))) {
            byte[] buf = new byte[4096];
            int total = 0;
            int read;
            while ((read = gz.read(buf)) != -1) {
                total += read;
                if (total > maxBytes) {
                    throw new IllegalArgumentException(
                            "decompressed SP1E payload exceeds " + maxBytes + " bytes");
                }
                out.write(buf, 0, read);
            }
            return out.toByteArray();
        } catch (IllegalArgumentException error) {
            throw error;
        } catch (IOException error) {
            throw new IllegalArgumentException("invalid gzip payload in SP1E envelope", error);
        }
    }

    private static String percentEncode(String s) {
        byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte raw : bytes) {
            int c = raw & 0xff;
            boolean unreserved = (c >= 'A' && c <= 'Z')
                    || (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9')
                    || c == '-' || c == '_' || c == '.' || c == '~';
            if (unreserved) {
                out.append((char) c);
            } else {
                out.append('%');
                out.append(Character.toUpperCase(Character.forDigit((c >> 4) & 0xf, 16)));
                out.append(Character.toUpperCase(Character.forDigit(c & 0xf, 16)));
            }
        }
        return out.toString();
    }
}
