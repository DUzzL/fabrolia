package com.axalotl.fabrolia.common.regions;

/**
 * Listener-lane entry not decoded from a client (Main/command/chat continuations and routed player mutations),
 * exempt from vanilla's decoded-packet {@code PacketProcessor} gates ({@code shouldHandleMessage}, shutdown close).
 */
interface InProcessListenerPacket {
}
