package dev.stonyperms.fabric;

import com.mojang.brigadier.tree.ArgumentCommandNode;
import com.mojang.brigadier.tree.CommandNode;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.SerializableArgument;
import net.minecraft.commands.suggestions.CustomSuggestion;
import net.minecraft.server.permissions.PermissionProviderCheck;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies every node in the Fabric Brigadier command tree satisfies Minecraft 26.4.1's
 * strict runtime checks (PermissionProviderCheck / Fabric PermissionPredicates,
 * SerializableArgument wrappers, and CustomSuggestion wrappers) without needing a server boot.
 */
class FabricCommandTreeTest {

    private static final Predicate<?> DEFAULT_PREDICATE = Commands.literal("test").getRequirement();

    @Test
    void stonypermsAndSpCommandTreesPassMc2641Validation() {
        for (String label : new String[]{"stonyperms", "sp"}) {
            CommandNode<CommandSourceStack> root = StonyPermsFabricMod.buildCommandTree(label).build();
            assertFalse(root.getChildren().isEmpty());
            validateSubtree(root);
        }
    }

    @Test
    void literalRequirementsUseFineGrainedNodes() {
        assertEquals(List.of("stonyperms.info", "stonyperms.write"),
                StonyPermsFabricMod.requiredNodesFor("info", false));
        assertEquals(List.of("stonyperms.check", "stonyperms.write"),
                StonyPermsFabricMod.requiredNodesFor("check", false));
        assertEquals(List.of("stonyperms.creategroup", "stonyperms.group", "stonyperms.write"),
                StonyPermsFabricMod.requiredNodesFor("creategroup", true));
        assertEquals(List.of("stonyperms.sync"),
                StonyPermsFabricMod.requiredNodesFor("reload", false));
        assertEquals(List.of("stonyperms.user", "stonyperms.write"),
                StonyPermsFabricMod.requiredNodesFor("user", false));
    }

    private static void validateSubtree(CommandNode<CommandSourceStack> node) {
        Predicate<CommandSourceStack> req = node.getRequirement();
        if (req != null && req != DEFAULT_PREDICATE) {
            String className = req.getClass().getName();
            assertTrue(
                    req instanceof PermissionProviderCheck<?>
                            || className.startsWith("net.fabricmc.fabric.impl.permission."),
                    "Requirement on '" + node.getName() + "' must be PermissionProviderCheck or Fabric PermissionPredicate, got: " + className);
        }
        if (node instanceof ArgumentCommandNode<CommandSourceStack, ?> arg) {
            assertDoesNotThrow(
                    () -> SerializableArgument.castOrThrow(arg.getType()),
                    "Invalid argument type on command node: " + arg.getName());
            if (arg.getCustomSuggestions() != null) {
                assertDoesNotThrow(
                        () -> CustomSuggestion.castOrThrow(arg.getCustomSuggestions()),
                        "Invalid suggestion provider on command node: " + arg.getName());
            }
        }
        for (CommandNode<CommandSourceStack> child : node.getChildren()) {
            validateSubtree(child);
        }
    }
}
