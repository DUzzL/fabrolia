package com.axalotl.fabrolia.common.mixin.utils;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class C2meManagedTicketsTest {
    @Test
    void publicPrimitiveTicketsStillNeedAConcurrentMap() {
        assertTrue(SynchronisePlugin.replaceManagedTickets(layout("Long2IntMap")));
    }

    @Test
    void customTicketsKeepTheMonitorSharedByReadersAndWriters() {
        assertFalse(SynchronisePlugin.replaceManagedTickets(layout("Long2ObjectOpenHashMap")));
    }

    @Test
    void anUnknownLayoutNamesTheFieldAndActualType() {
        var failure = assertThrows(IllegalStateException.class,
                () -> SynchronisePlugin.replaceManagedTickets(layout("Long2ObjectMap")));
        assertTrue(failure.getMessage().contains("managedTickets"));
        assertTrue(failure.getMessage().contains("Long2ObjectMap;"));
    }

    private static ClassNode layout(String mapType) {
        var node = new ClassNode();
        node.name = "com/ishland/c2me/rewrites/chunksystem/common/TheChunkSystem";
        node.fields.add(new FieldNode(Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL, "managedTickets",
                "Lit/unimi/dsi/fastutil/longs/" + mapType + ";", null, null));
        return node;
    }
}
