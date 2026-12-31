package dev.stonyperms.neoforge;

import com.mojang.brigadier.tree.ArgumentCommandNode;
import com.mojang.brigadier.tree.CommandNode;
import net.minecraft.commands.CommandBox;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.SerializableArgument;
import net.minecraft.commands.suggestions.CustomSuggestion;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * Verifies every node in the NeoForge Brigadier command tree satisfies Minecraft 26.4.1's
 * strict runtime checks (CommandBox predicates, SerializableArgument wrappers, and
 * CustomSuggestion wrappers) without needing to boot a full server.
 */
class NeoForgeCommandTreeTest {

    @Test
    void stonypermsAndSpCommandTreesPassMc2641Validation() {
        for (String label : new String[]{"stonyperms", "sp"}) {
            CommandNode<CommandSourceStack> root = StonyPermsNeoForgeMod.buildCommandTree(label).build();
            assertFalse(root.getChildren().isEmpty());
            validateSubtree(root);
        }
    }

    @Test
    void literalRequirementsUseFineGrainedNodes() {
        assertEquals(List.of("stonyperms.info", "stonyperms.write"),
                StonyPermsNeoForgeMod.requiredNodesFor("info", false));
        assertEquals(List.of("stonyperms.check", "stonyperms.write"),
                StonyPermsNeoForgeMod.requiredNodesFor("check", false));
        assertEquals(List.of("stonyperms.creategroup", "stonyperms.group", "stonyperms.write"),
                StonyPermsNeoForgeMod.requiredNodesFor("creategroup", true));
        assertEquals(List.of("stonyperms.sync"),
                StonyPermsNeoForgeMod.requiredNodesFor("reload", false));
        assertEquals(List.of("stonyperms.user", "stonyperms.write"),
                StonyPermsNeoForgeMod.requiredNodesFor("user", false));
    }

    private static void validateSubtree(CommandNode<CommandSourceStack> node) {
        if (node.getRequirement() != null) {
            assertDoesNotThrow(
                    () -> CommandBox.convertNodePermissionCheck(node.getRequirement()),
                    "Invalid requirement predicate on command node: " + node.getName());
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
