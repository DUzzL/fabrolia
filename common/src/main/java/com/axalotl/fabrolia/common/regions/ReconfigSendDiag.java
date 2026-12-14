package com.axalotl.fabrolia.common.regions;

import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundStartConfigurationPacket;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Diagnostic (pre-5 reconfiguration): with {@code -Dfabrolia.diag.reconfigSends=true}, logs
 * the issuing thread and stack of every packet sent on a connection after an outbound switch
 * to the configuration protocol was requested (capped), to find the producers of packets that
 * reach the wire after vanilla's switch. Off by default; no behaviour change.
 */
public final class ReconfigSendDiag {
    public static final boolean ENABLED = Boolean.getBoolean("fabrolia.diag.reconfigSends");
    private static final Logger LOG = LoggerFactory.getLogger("Fabrolia-Diag");
    private static final AtomicInteger BUDGET = new AtomicInteger(60);
    private static final Map<Object, Boolean> SWITCHED = Collections.synchronizedMap(new WeakHashMap<>());

    private ReconfigSendDiag() {}

    public static void outboundSwitch(Object connection, ConnectionProtocol protocol) {
        SWITCHED.put(connection, protocol == ConnectionProtocol.CONFIGURATION);
        LOG.warn("[reconfig-diag] setupOutboundProtocol {} on {}", protocol, Thread.currentThread().getName());
    }

    public static void send(Object connection, Packet<?> packet) {
        // A null packet fails where vanilla fails it (the encoder), not in this diagnostic.
        if (packet == null) return;
        if (packet instanceof ClientboundStartConfigurationPacket) {
            LOG.warn("[reconfig-diag] start_configuration on {}", Thread.currentThread().getName());
            return;
        }
        // Game-protocol packets only: the configuration phase's own packets are expected after the switch.
        if (!Boolean.TRUE.equals(SWITCHED.get(connection))
                || !packet.getClass().getPackageName().endsWith(".protocol.game")
                || BUDGET.decrementAndGet() < 0) return;
        LOG.warn("[reconfig-diag] after switch: {} on {}", packet.type(), Thread.currentThread().getName(),
                new Throwable("issuer"));
    }

    /** A {@code switchToConfig} departure event (deferred behind a Nether transfer, or its body starting). */
    public static void departure(String what, Object player) {
        LOG.warn("[reconfig-diag] departure {} for {} on {}", what, player, Thread.currentThread().getName());
    }
}
