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
 * plugin.yml declares the admin command in both standalone and bridge modes:
 * {@code /stonyperms} with short alias {@code /sp} (Gate uses {@code /spg} and
 * Velocity uses {@code /spv}, matching LuckPerms' proxy alias separation), and
 * never reintroduces the retired {@code /spb}.
 */
class PluginDescriptorTest {

    @Test
    void declaresOnlyTheRenamedAdminCommand() throws Exception {
        assertEquals(Set.of("stonyperms"), section("commands").keySet());
    }

    @Test
    void declaresAdminWriteAndFineGrainedReadPermissionNodes() throws Exception {
        Map<?, ?> perms = section("permissions");
        assertEquals(
                Set.of(
                        "stonyperms.admin",
                        "stonyperms.write",
                        "stonyperms.use",
                        "stonyperms.info",
                        "stonyperms.check",
                        "stonyperms.search",
                        "stonyperms.verbose",
                        "stonyperms.tree",
                        "stonyperms.log",
                        "stonyperms.log.notify",
                        "stonyperms.group",
                        "stonyperms.user",
                        "stonyperms.track",
                        "stonyperms.listgroups",
                        "stonyperms.listtracks",
                        "stonyperms.sync",
                        "stonyperms.export",
                        "stonyperms.import",
                        "stonyperms.editor",
                        "stonyperms.applyedits",
                        "stonyperms.bulkupdate"),
                perms.keySet());
    }

    @Test
    void usageNamesTheCommandAndDeclaresSpAlias() throws Exception {
        Map<?, ?> command = (Map<?, ?>) section("commands").get("stonyperms");
        assertNotNull(command);
        String usage = String.valueOf(command.get("usage"));
        assertTrue(usage.startsWith("/stonyperms "), usage);
        assertEquals(java.util.List.of("sp"), command.get("aliases"),
                "Paper registers /stonyperms with /sp alias in both standalone and bridge modes");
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
