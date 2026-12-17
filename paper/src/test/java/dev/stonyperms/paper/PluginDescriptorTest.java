package dev.stonyperms.paper;

import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * plugin.yml declares the admin command in both modes, so it is the one place
 * where the retired {@code /spb} could come back: a stray command entry, an
 * {@code /sp} alias, or a duplicated permission block would make the surface
 * ambiguous again.
 */
class PluginDescriptorTest {

    @Test
    void declaresOnlyTheRenamedAdminCommand() throws Exception {
        assertEquals(Set.of("stonyperms"), section("commands").keySet());
    }

    @Test
    void declaresExactlyTheTwoAdminPermissionNodes() throws Exception {
        assertEquals(Set.of("stonyperms.admin", "stonyperms.write"), section("permissions").keySet());
    }

    @Test
    void usageNamesTheNewCommandAndClaimsNoProxyAlias() throws Exception {
        Map<?, ?> command = (Map<?, ?>) section("commands").get("stonyperms");
        assertNotNull(command);
        String usage = String.valueOf(command.get("usage"));
        assertTrue(usage.startsWith("/stonyperms "), usage);
        assertFalse(command.containsKey("aliases"),
                "an /sp alias here would claim /sp in bridge mode, which is what Gate owns");
    }

    @Test
    void descriptorNeverMentionsTheRetiredName() throws Exception {
        assertFalse(descriptor().toLowerCase(Locale.ROOT).contains("spb"));
    }

    private static String descriptor() throws Exception {
        try (InputStream stream = PluginDescriptorTest.class.getResourceAsStream("/plugin.yml")) {
            assertNotNull(stream, "plugin.yml must be on the test classpath");
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static Map<String, Object> section(String name) throws Exception {
        Map<String, Object> root = new Yaml().load(descriptor());
        Object section = root.get(name);
        assertNotNull(section, name + " section missing from plugin.yml");
        @SuppressWarnings("unchecked")
        Map<String, Object> typed = (Map<String, Object>) section;
        return typed;
    }
}
