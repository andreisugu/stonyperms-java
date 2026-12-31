package dev.stonyperms.core.local;

import dev.stonyperms.core.ExportResult;
import dev.stonyperms.core.GroupRecord;
import dev.stonyperms.core.ImportResult;
import dev.stonyperms.core.Node;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LuckPermsImporterTest {

    private static final String SAMPLE_LP_JSON = """
            {
              "metadata": {
                "generatedBy": "Console",
                "generatedAt": "2026-12-26 10:00:00 UTC"
              },
              "groups": {
                "default": {
                  "nodes": [
                    { "type": "weight", "key": "weight.10", "value": true },
                    { "type": "permission", "key": "essentials.spawn", "value": true }
                  ]
                },
                "vip": {
                  "nodes": [
                    { "type": "weight", "key": "weight.50", "value": true },
                    { "type": "display_name", "key": "displayname.VIP+", "value": true },
                    { "type": "inheritance", "key": "group.default", "value": true },
                    { "type": "prefix", "key": "prefix.50.&6[VIP\\\\.] ", "value": true },
                    { "type": "suffix", "key": "suffix.10. &e★", "value": true, "context": { "server": "hub" } },
                    { "type": "meta", "key": "meta.chat\\\\.color.&a", "value": true },
                    { "type": "meta", "key": "meta.home_limit.5", "value": true, "context": { "server": "survival" } },
                    { "type": "permission", "key": "essentials.fly", "value": true, "context": { "server": ["hub", "lobby"] } },
                    { "type": "permission", "key": "essentials.tnt", "value": false },
                    { "type": "regex_permission", "key": "r=essentials\\\\.home\\\\..*", "value": true }
                  ]
                }
              },
              "tracks": {
                "donors": {
                  "groups": ["default", "vip"]
                }
              },
              "users": {
                "e6b5c088-0680-44df-9e1b-9bf9dc792290": {
                  "username": "Alex",
                  "primaryGroup": "vip",
                  "nodes": [
                    { "type": "inheritance", "key": "group.vip", "value": true, "expiry": 1999999999 },
                    { "type": "permission", "key": "worldedit.wand", "value": true }
                  ]
                }
              }
            }
            """;

    @Test
    void importsUppercaseRegexPrefixAndPreservesPatternCase() throws Exception {
        String raw = """
                {
                  "groups": {
                    "vip": {
                      "nodes": [
                        { "type": "regex_permission", "key": "R=kit\\\\D", "value": true }
                      ]
                    }
                  }
                }
                """;
        LuckPermsImporter.ExportBundle bundle = LuckPermsImporter.convert(raw.getBytes(StandardCharsets.UTF_8));
        Node node = bundle.groups().getFirst().nodes().stream()
                .filter(candidate -> candidate.key().startsWith("r="))
                .findFirst()
                .orElseThrow();
        assertEquals("r=kit\\D", node.key());
        assertTrue(node.matchesPermission("kitA"));
        assertFalse(node.matchesPermission("kit1"));
    }

    @Test
    void detectsAndImportsGzippedLuckPermsExportIntoLocalManager(@TempDir Path tempDir) throws Exception {
        byte[] rawBytes = SAMPLE_LP_JSON.getBytes(StandardCharsets.UTF_8);
        assertTrue(LuckPermsImporter.isLuckPermsExport(rawBytes));
        assertFalse(LuckPermsImporter.isLuckPermsExport("{\"schemaVersion\":1,\"groups\":[]}".getBytes(StandardCharsets.UTF_8)));

        Path exportsDir = tempDir.resolve("exports");
        Files.createDirectories(exportsDir);
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(baos)) {
            gz.write(rawBytes);
        }
        Files.write(exportsDir.resolve("lp-export.json.gz"), baos.toByteArray());

        try (LocalPermissionManager mgr = new LocalPermissionManager(StandaloneConfig.defaults(tempDir), null)) {
            ImportResult summary = mgr.importFromFile("lp-export.json.gz", "", true, "Console");
            assertEquals("luckperms", summary.format());
            assertEquals(2, summary.groups());
            assertEquals(1, summary.tracks());
            assertEquals(1, summary.users());
            assertTrue(summary.replaced());

            GroupRecord vip = mgr.fetchGroup("vip");
            assertNotNull(vip);
            assertEquals(50, vip.weight());
            assertEquals("VIP+", vip.displayName());
            assertEquals(1, vip.prefixes().size());
            assertEquals("&6[VIP.] ", vip.prefixes().getFirst().value());
            assertEquals("&a", vip.meta().get("chat.color"));

            UUID alexId = UUID.fromString("e6b5c088-0680-44df-9e1b-9bf9dc792290");
            assertEquals("true", mgr.check(alexId, "essentials.fly", Map.of("server", "hub")).value());
            assertEquals("true", mgr.check(alexId, "essentials.fly", Map.of("server", "lobby")).value());
            assertEquals("undefined", mgr.check(alexId, "essentials.fly", Map.of("server", "survival")).value());
            assertEquals("true", mgr.check(alexId, "essentials.home.base", Map.of()).value());
            assertEquals("false", mgr.check(alexId, "essentials.tnt", Map.of()).value());
            assertEquals("true", mgr.check(alexId, "worldedit.wand", Map.of()).value());

            // Round-trip StonyPerms native export -> re-import
            ExportResult exported = mgr.exportToFile("roundtrip.json.gz", "Console");
            assertEquals("roundtrip.json.gz", exported.filename());
            assertEquals(2, exported.groups());
            assertEquals(1, exported.tracks());
            assertEquals(1, exported.users());

            ImportResult reimported = mgr.importFromFile("roundtrip.json.gz", "", true, "Console");
            assertEquals("stonyperms", reimported.format());
            assertEquals(2, reimported.groups());
        }
    }
}
