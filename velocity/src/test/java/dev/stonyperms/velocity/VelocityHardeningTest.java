package dev.stonyperms.velocity;

import com.velocitypowered.api.event.PostOrder;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.player.ServerConnectedEvent;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VelocityHardeningTest {

    @Test
    void listensToServerConnectedAtFirstOrderForEarlyContextUpdates() throws NoSuchMethodException {
        Method method = StonyPermsVelocityPlugin.class.getMethod("onServerConnected", ServerConnectedEvent.class);
        Subscribe sub = method.getAnnotation(Subscribe.class);
        assertNotNull(sub);
        assertEquals(PostOrder.FIRST, sub.order());
    }

    @Test
    void detectsConflictingProxyPermissionPlugins() {
        Set<String> loaded = Set.of("luckperms", "miniplaceholders");
        assertEquals(List.of("luckperms"), StonyPermsVelocityPlugin.detectConflictingPlugins(loaded::contains));
        assertTrue(StonyPermsVelocityPlugin.detectConflictingPlugins(Set.of("miniplaceholders")::contains).isEmpty());
    }
}
