package com.axalotl.fabrolia.fabric.platform;

import com.axalotl.fabrolia.common.regions.FailStops;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.network.protocol.Packet;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import net.minecraft.server.network.ServerGamePacketListenerImpl;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.Collection;

/** Optional Polymer 0.19 hooks. Core and virtual entities can be installed independently. */
final class PolymerTracking {
    static final boolean CORE = FabricLoader.getInstance().isModLoaded("polymer-core");
    static final boolean VIRTUAL = FabricLoader.getInstance().isModLoaded("polymer-virtual-entity");

    private PolymerTracking() {}

    // Resolve only on first use, after Minecraft and the installed modules have initialized.
    private static final class Core {
        static final MethodHandle SEND_EXTRA;
        static {
            try {
                SEND_EXTRA = MethodHandles.publicLookup().findStatic(
                        Class.forName("eu.pb4.polymer.core.impl.networking.PacketPatcher"), "sendExtra",
                        MethodType.methodType(void.class, ServerCommonPacketListenerImpl.class, Packet.class));
            } catch (ReflectiveOperationException failure) {
                throw new ExceptionInInitializerError(failure);
            }
        }
    }

    private static final class Virtual {
        static final MethodHandle HOLDERS, START, STOP;
        static {
            try {
                var lookup = MethodHandles.publicLookup();
                var holder = Class.forName("eu.pb4.polymer.virtualentity.impl.HolderAttachmentHolder");
                var attachment = Class.forName("eu.pb4.polymer.virtualentity.api.attachment.HolderAttachment");
                HOLDERS = lookup.findVirtual(holder, "polymerVE$getHolders", MethodType.methodType(Collection.class));
                var signature = MethodType.methodType(void.class, ServerGamePacketListenerImpl.class);
                START = lookup.findVirtual(attachment, "startWatching", signature);
                STOP = lookup.findVirtual(attachment, "stopWatching", signature);
            } catch (ReflectiveOperationException failure) {
                throw new ExceptionInInitializerError(failure);
            }
        }
    }

    static void sent(ServerGamePacketListenerImpl listener, Packet<?> packet, Object chunk) {
        try {
            if (CORE) Core.SEND_EXTRA.invoke(listener, packet);
            if (VIRTUAL) watch(chunk, listener, Virtual.START);
        } catch (Throwable failure) {
            FailStops.<RuntimeException>rethrow(failure);
        }
    }

    static void removed(ServerGamePacketListenerImpl listener, Object entity) {
        try {
            if (VIRTUAL) watch(entity, listener, Virtual.STOP);
        } catch (Throwable failure) {
            FailStops.<RuntimeException>rethrow(failure);
        }
    }

    private static void watch(Object owner, ServerGamePacketListenerImpl listener, MethodHandle action) throws Throwable {
        for (Object attachment : (Collection<?>) Virtual.HOLDERS.invoke(owner)) {
            action.invoke(attachment, listener);
        }
    }
}
