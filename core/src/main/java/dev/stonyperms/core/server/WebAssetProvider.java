package dev.stonyperms.core.server;

import com.google.gson.Gson;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

/**
 * Loads embedded StonyPermsWeb static assets for {@link StonyPermsHttpServer}.
 */
@FunctionalInterface
public interface WebAssetProvider {

    /** Returns raw bytes for a relative asset path (e.g. {@code index.html} or {@code assets/gem-gate.svg}), or null. */
    byte[] load(String relativePath) throws IOException;

    static WebAssetProvider empty() {
        return ignored -> null;
    }

    static WebAssetProvider fromClassLoader(ClassLoader loader, String resourcePrefix) {
        Objects.requireNonNull(loader, "loader");
        String cleanPrefix = resourcePrefix == null ? "" : resourcePrefix.trim();
        while (cleanPrefix.startsWith("/")) {
            cleanPrefix = cleanPrefix.substring(1);
        }
        if (!cleanPrefix.isEmpty() && !cleanPrefix.endsWith("/")) {
            cleanPrefix = cleanPrefix + "/";
        }
        final String prefix = cleanPrefix;
        return relativePath -> {
            if (relativePath == null || relativePath.isBlank() || relativePath.contains("..")) {
                return null;
            }
            String clean = relativePath.startsWith("/") ? relativePath.substring(1) : relativePath;
            try (InputStream in = loader.getResourceAsStream(prefix + clean)) {
                return in == null ? null : in.readAllBytes();
            }
        };
    }

    /**
     * Injects {@code window.STONYPERMS_VERSION} before {@code <script src="/app.js"></script>}
     * (or legacy {@code ./app.js}), matching {@code stonyperms-gate/api/web.go#injectWebVersion}.
     */
    static byte[] injectWebVersion(byte[] htmlBytes, String version) {
        if (htmlBytes == null || version == null || version.isBlank()) {
            return htmlBytes;
        }
        String html = new String(htmlBytes, StandardCharsets.UTF_8);
        String quoted = new Gson().toJson(version.trim());
        String tag = "<script>window.STONYPERMS_VERSION=" + quoted + ";</script>\n";
        for (String appScript : new String[]{"<script src=\"/app.js\"></script>", "<script src=\"./app.js\"></script>"}) {
            int idx = html.indexOf(appScript);
            if (idx >= 0) {
                return (html.substring(0, idx) + tag + html.substring(idx)).getBytes(StandardCharsets.UTF_8);
            }
        }
        int headIdx = html.indexOf("</head>");
        if (headIdx >= 0) {
            return (html.substring(0, headIdx) + tag + html.substring(headIdx)).getBytes(StandardCharsets.UTF_8);
        }
        return (tag + html).getBytes(StandardCharsets.UTF_8);
    }
}
