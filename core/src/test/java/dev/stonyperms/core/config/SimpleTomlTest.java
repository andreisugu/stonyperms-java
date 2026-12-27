package dev.stonyperms.core.config;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SimpleTomlTest {

    @Test
    void parsesTablesCommentsPrimitivesAndArrays() throws Exception {
        String doc = """
                # Top comment
                config_version = 3
                mode = "standalone" # inline comment
                debug = false
                rate = 15.5

                [standalone]
                storage_type = 'sqlite'
                tags = ["alpha", "beta", "gamma"]

                [standalone.database]
                host = "127.0.0.1"
                port = 5432
                password = "a#b\\"c\\\\d"
                """;
        SimpleToml.Table root = SimpleToml.parse(doc);
        assertEquals(3, root.integer("config_version", 0));
        assertEquals("standalone", root.string("mode", ""));
        assertFalse(root.bool("debug", true));
        assertEquals(15.5, root.doubleVal("rate", 0.0));

        SimpleToml.Table st = root.table("standalone");
        assertEquals("sqlite", st.string("storage_type", ""));
        assertEquals(List.of("alpha", "beta", "gamma"), st.stringList("tags"));

        SimpleToml.Table db = st.table("database");
        assertEquals("127.0.0.1", db.string("host", ""));
        assertEquals(5432, db.integer("port", 0));
        assertEquals("a#b\"c\\d", db.string("password", ""));
    }

    @Test
    void rejectsMalformedTomlAndTypeMismatches() throws Exception {
        assertThrows(SimpleToml.TomlException.class, () -> SimpleToml.parse("mode = \"unterminated"));
        assertThrows(SimpleToml.TomlException.class, () -> SimpleToml.parse("[broken"));
        assertThrows(SimpleToml.TomlException.class, () -> SimpleToml.parse("a = 1\na = 2\n"));
        assertThrows(SimpleToml.TomlException.class, () -> SimpleToml.parse("not_a_kv_line"));

        SimpleToml.Table root = SimpleToml.parse("port = \"5432\"\nflag = 1\n");
        assertThrows(SimpleToml.TomlException.class, () -> root.integer("port", 0));
        assertThrows(SimpleToml.TomlException.class, () -> root.bool("flag", false));
    }

    @Test
    void quotesAndRoundTripsSpecialStrings() throws Exception {
        String tricky = "hello \"world\" # not-a-comment \\ path\nline2";
        String rendered = "val = " + SimpleToml.quote(tricky) + "\n";
        SimpleToml.Table parsed = SimpleToml.parse(rendered);
        assertEquals(tricky, parsed.string("val", ""));
        assertTrue(SimpleToml.quote(null).equals("\"\""));
    }

    @Test
    void canonicalAdapterConfigAllowsZeroExpiryCleanupSeconds(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws Exception {
        String toml = """
                config_version = 3
                mode = "standalone"

                [standalone]
                storage_type = "json"
                storage_dir = "stonyperms/data"
                expiry_cleanup_seconds = 0
                """;
        java.nio.file.Files.writeString(dir.resolve(CanonicalAdapterConfig.FILE_NAME), toml);
        CanonicalAdapterConfig.Loaded loaded = CanonicalAdapterConfig.load(
                dir, "Test", null, null, null);
        assertEquals(0L, loaded.standalone().expiryCleanupSeconds());
    }
}
