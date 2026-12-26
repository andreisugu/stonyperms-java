package dev.stonyperms.neoforge;

import net.neoforged.neoforge.common.ModConfigSpec;
import net.neoforged.neoforge.server.permission.handler.DefaultPermissionHandler;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class NeoForgeHandlerActivationTest {

    @Test
    @SuppressWarnings("unchecked")
    void autoActivatesWhenSetToDefaultHandler() {
        ModConfigSpec.ConfigValue<String> value = mock(ModConfigSpec.ConfigValue.class);
        when(value.get()).thenReturn(DefaultPermissionHandler.IDENTIFIER.toString());

        assertTrue(StonyPermsNeoForgeMod.autoActivatePermissionHandler(value));
        verify(value).set(StonyPermsPermissionHandler.IDENTIFIER.toString());
    }

    @Test
    @SuppressWarnings("unchecked")
    void preservesExplicitThirdPartyOrExistingHandler() {
        ModConfigSpec.ConfigValue<String> thirdParty = mock(ModConfigSpec.ConfigValue.class);
        when(thirdParty.get()).thenReturn("otherperm:handler");

        assertFalse(StonyPermsNeoForgeMod.autoActivatePermissionHandler(thirdParty));
        verify(thirdParty, never()).set(StonyPermsPermissionHandler.IDENTIFIER.toString());

        ModConfigSpec.ConfigValue<String> alreadyActive = mock(ModConfigSpec.ConfigValue.class);
        when(alreadyActive.get()).thenReturn(StonyPermsPermissionHandler.IDENTIFIER.toString());

        assertFalse(StonyPermsNeoForgeMod.autoActivatePermissionHandler(alreadyActive));
        verify(alreadyActive, never()).set(StonyPermsPermissionHandler.IDENTIFIER.toString());
    }

    @Test
    @SuppressWarnings("unchecked")
    void handlesUnloadedSpecWithoutThrowing() {
        ModConfigSpec.ConfigValue<String> unloaded = mock(ModConfigSpec.ConfigValue.class);
        when(unloaded.get()).thenThrow(new IllegalStateException("spec not loaded"));

        assertFalse(StonyPermsNeoForgeMod.autoActivatePermissionHandler(unloaded));
        assertFalse(StonyPermsNeoForgeMod.autoActivatePermissionHandler(null));
    }
}
