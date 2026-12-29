package dev.stonyperms.fabric;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.SemanticVersion;
import net.fabricmc.loader.api.metadata.version.VersionPredicate;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarInputStream;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Guards the single-jar Fabric + Quilt Loader compatibility contract:
 * only public Fabric Loader/Fabric API types are referenced, no {@code quilt.mod.json}
 * shadows {@code fabric.mod.json}, the loader constraint accepts Quilt Loader's
 * reported {@code fabricloader} version, and Loom's Jar-in-Jar entries stay intact.
 */
class QuiltCompatibilityTest {

    private static final Path MAIN_SOURCES = Path.of("src/main/java");
    private static final Path MAIN_RESOURCES = Path.of("src/main/resources");

    @Test
    void mainSourcesUseOnlyPublicFabricApis() throws IOException {
        List<String> violations = new ArrayList<>();
        try (Stream<Path> files = Files.walk(MAIN_SOURCES)) {
            for (Path file : files.filter(path -> path.toString().endsWith(".java")).toList()) {
                String source = Files.readString(file, StandardCharsets.UTF_8);
                for (String forbidden : List.of("net.fabricmc.loader.impl", "net.fabricmc.fabric.impl")) {
                    if (source.contains(forbidden)) {
                        violations.add(file + " references " + forbidden);
                    }
                }
                Matcher imports = Pattern.compile("import\\s+(net\\.fabricmc\\.loader\\.[^;]+);").matcher(source);
                while (imports.find()) {
                    String imported = imports.group(1);
                    if (!imported.startsWith("net.fabricmc.loader.api.")) {
                        violations.add(file + " imports non-public API " + imported);
                    }
                }
            }
        }
        assertTrue(violations.isEmpty(), () -> "Forbidden Fabric internals found:\n" + String.join("\n", violations));
    }

    @Test
    void fabricModJsonDeclaresQuiltCompatibleMetadata() throws Exception {
        Path fabricMod = MAIN_RESOURCES.resolve("fabric.mod.json");
        assertTrue(Files.isRegularFile(fabricMod), "missing fabric.mod.json");

        JsonObject root = JsonParser.parseString(Files.readString(fabricMod, StandardCharsets.UTF_8)).getAsJsonObject();
        assertEquals(1, root.get("schemaVersion").getAsInt());
        assertEquals("stonyperms", root.get("id").getAsString());
        assertEquals("${version}", root.get("version").getAsString());
        assertEquals("server", root.get("environment").getAsString());
        assertEquals("dev.stonyperms.fabric.StonyPermsFabricMod",
                root.getAsJsonObject("entrypoints").getAsJsonArray("main").get(0).getAsString());

        JsonObject depends = root.getAsJsonObject("depends");
        assertEquals("~26.4", depends.get("minecraft").getAsString());
        assertEquals(">=25", depends.get("java").getAsString());
        assertEquals("*", depends.get("fabric-api").getAsString());
        assertEquals(">=0.7.2", depends.get("fabric-permissions-api-v0").getAsString());

        String loaderConstraint = depends.get("fabricloader").getAsString();
        VersionPredicate loaderPredicate = VersionPredicate.parse(loaderConstraint);
        // Quilt Loader's Fabric compatibility layer reports fabricloader 0.19.5 (Quilt Loader 0.30+).
        assertTrue(loaderPredicate.test(SemanticVersion.parse("0.19.5")),
                "fabricloader constraint '" + loaderConstraint + "' must accept Quilt Loader's 0.19.5");
        assertTrue(loaderPredicate.test(SemanticVersion.parse("0.20.1")),
                "fabricloader constraint '" + loaderConstraint + "' must accept Fabric Loader 0.20.1");
        assertFalse(loaderPredicate.test(SemanticVersion.parse("0.18.3")),
                "fabricloader constraint '" + loaderConstraint + "' must still require the 0.18.4 minimum");

        VersionPredicate minecraftPredicate = VersionPredicate.parse(depends.get("minecraft").getAsString());
        assertTrue(minecraftPredicate.test(SemanticVersion.parse("26.4.1")),
                "minecraft constraint must accept 26.4.1");
        assertFalse(minecraftPredicate.test(SemanticVersion.parse("26.3")),
                "minecraft constraint must reject 26.3 (lacks 26.4 PermissionPredicates.custom)");

        assertFalse(Files.exists(MAIN_RESOURCES.resolve("quilt.mod.json")),
                "quilt.mod.json must not coexist with fabric.mod.json: Quilt Loader would ignore "
                        + "fabric.mod.json and Loom's generated Jar-in-Jar list");
    }

    @Test
    void assembledJarKeepsFabricMetadataAndLoomJarInJar() throws Exception {
        String jarPath = System.getProperty("stonyperms.fabric.jar");
        assertNotNull(jarPath, "test task must pass stonyperms.fabric.jar");

        Set<String> expectedNestedJars = Set.of(
                "core-", "fabric-permissions-api-0.7.2.jar", "re2j-1.8.jar", "HikariCP-7.1.0.jar",
                "sqlite-jdbc-3.54.1.0.jar", "mariadb-java-client-4.0.0.jar", "postgresql-42.7.14.jar");

        try (JarFile jar = new JarFile(jarPath)) {
            assertNull(jar.getEntry("quilt.mod.json"), "assembled jar must not ship quilt.mod.json");
            JarEntry fabricModEntry = jar.getJarEntry("fabric.mod.json");
            assertNotNull(fabricModEntry, "assembled jar must ship fabric.mod.json");

            JsonObject meta;
            try (var reader = new InputStreamReader(jar.getInputStream(fabricModEntry), StandardCharsets.UTF_8)) {
                meta = JsonParser.parseReader(reader).getAsJsonObject();
            }
            assertFalse(meta.get("version").getAsString().contains("${version}"),
                    "project version placeholder must be expanded in the assembled jar");
            assertEquals("1", meta.get("schemaVersion").getAsString());
            VersionPredicate loaderPredicate =
                    VersionPredicate.parse(meta.getAsJsonObject("depends").get("fabricloader").getAsString());
            assertTrue(loaderPredicate.test(SemanticVersion.parse("0.19.5")),
                    "assembled metadata must accept Quilt Loader's fabricloader version");

            JsonArray jars = meta.getAsJsonArray("jars");
            assertNotNull(jars, "Loom must inject Jar-in-Jar entries into fabric.mod.json");
            assertEquals(expectedNestedJars.size(), jars.size(), "unexpected Jar-in-Jar count");

            List<String> nestedPaths = new ArrayList<>();
            for (var element : jars) {
                String path = element.getAsJsonObject().get("file").getAsString();
                assertTrue(path.startsWith("META-INF/jars/"), "unexpected nested jar path: " + path);
                JarEntry entry = jar.getJarEntry(path);
                assertNotNull(entry, "fabric.mod.json lists missing nested jar " + path);
                nestedPaths.add(path);

                boolean hasOwnMetadata = false;
                try (JarInputStream nested = new JarInputStream(jar.getInputStream(entry))) {
                    for (JarEntry inner = nested.getNextJarEntry(); inner != null; inner = nested.getNextJarEntry()) {
                        if ("fabric.mod.json".equals(inner.getName())) {
                            hasOwnMetadata = true;
                            break;
                        }
                    }
                }
                assertTrue(hasOwnMetadata, "nested jar " + path + " must carry fabric.mod.json for Quilt Loader");
            }
            for (String expected : expectedNestedJars) {
                boolean found = expected.endsWith(".jar")
                        ? nestedPaths.stream().anyMatch(path -> path.endsWith("/" + expected))
                        : nestedPaths.stream().anyMatch(path -> path.contains("/" + expected));
                assertTrue(found, "missing expected nested jar '" + expected + "' in " + nestedPaths);
            }
        }
    }

    @Test
    void detectsQuiltVersusFabricLoader() {
        FabricLoader quilt = mock(FabricLoader.class);
        when(quilt.isModLoaded(FabricRuntime.QUILT_LOADER_MOD_ID)).thenReturn(true);
        assertEquals(FabricRuntime.LOADER_QUILT, FabricRuntime.detectLoaderName(quilt));

        FabricLoader fabric = mock(FabricLoader.class);
        when(fabric.isModLoaded(FabricRuntime.QUILT_LOADER_MOD_ID)).thenReturn(false);
        assertEquals(FabricRuntime.LOADER_FABRIC, FabricRuntime.detectLoaderName(fabric));

        assertEquals(FabricRuntime.LOADER_FABRIC, FabricRuntime.detectLoaderName(null));
    }

    @Test
    void statusReportsDetectedLoaderName() {
        FabricConfig config = new FabricConfig(
                URI.create("http://127.0.0.1:8737"), "read-token-0123456789", "", "smp",
                30, 300, true, true, true, false, "", false, 1000L, 30_000L, false, 1500, 2500);

        try (FabricRuntime quilt = new FabricRuntime(
                config, LoggerFactory.getLogger("test"), FabricRuntime.LOADER_QUILT)) {
            assertEquals("Quilt", quilt.loaderName());
            String plain = dev.stonyperms.core.cmd.CommandPlatform.stripLegacyCodes(quilt.status());
            assertTrue(plain.contains("Platform: Quilt"), plain);
        }
        try (FabricRuntime fabric = new FabricRuntime(config, LoggerFactory.getLogger("test"))) {
            assertEquals("Fabric", fabric.loaderName());
            String plain = dev.stonyperms.core.cmd.CommandPlatform.stripLegacyCodes(fabric.status());
            assertTrue(plain.contains("Platform: Fabric"), plain);
        }
    }
}
