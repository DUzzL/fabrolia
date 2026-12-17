package com.axalotl.fabrolia.common.regions;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

/** Every vanilla management method is classified: the readers run unfenced, every other method fenced. */
class ManagementRpcFenceTest {
    @BeforeAll
    static void bootstrapMinecraft() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    /** Writers whose path does not end in a writer verb. */
    private static final Set<String> WRITER_PATHS = Set.of(
            "players/kick", "server/save", "server/stop", "server/system_message");

    private static boolean writesByName(String path) {
        return WRITER_PATHS.contains(path) || path.endsWith("/set") || path.endsWith("/add")
                || path.endsWith("/remove") || path.endsWith("/clear") || path.endsWith("/update");
    }

    @Test
    void everyVanillaMainThreadMethodIsClassifiedByWhatItDoes() {
        int readers = 0;
        int writers = 0;
        for (Identifier id : BuiltInRegistries.INCOMING_RPC_METHOD.keySet()) {
            var method = BuiltInRegistries.INCOMING_RPC_METHOD.getValue(id);
            if (!method.attributes().runOnMainThread()) continue;
            assertEquals("minecraft", id.getNamespace(), id.toString());
            boolean writes = writesByName(id.getPath());
            assertEquals(!writes, ManagementRpcFence.readOnly(id),
                    id + ": a new or renamed vanilla method needs a decision (reader or fenced)");
            if (writes) writers++;
            else readers++;
        }
        assertEquals(ManagementRpcFence.READ_ONLY.size(), readers,
                "every listed reader is a vanilla main-thread method");
        assertTrue(writers > 20, "writers found: " + writers);
    }

    @Test
    void aReaderKeepsItsBodyAndEveryOtherMethodIsWrapped() {
        Supplier<String> body = () -> "x";
        assertSame(body, ManagementRpcFence.wrap(Identifier.withDefaultNamespace("players"), body));
        assertSame(body, ManagementRpcFence.wrap(
                Identifier.withDefaultNamespace("serversettings/view_distance"), body));
        assertNotSame(body, ManagementRpcFence.wrap(
                Identifier.withDefaultNamespace("serversettings/view_distance/set"), body));
        assertNotSame(body, ManagementRpcFence.wrap(Identifier.withDefaultNamespace("operators/add"), body));
        assertNotSame(body, ManagementRpcFence.wrap(Identifier.fromNamespaceAndPath("somemod", "players"), body),
                "a mod's method is fenced even under a reader's path");
    }
}
