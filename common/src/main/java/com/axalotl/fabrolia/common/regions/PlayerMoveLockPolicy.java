package com.axalotl.fabrolia.common.regions;

/** Pure admission rule for ChunkMap's player-position transaction. */
public final class PlayerMoveLockPolicy {

    private PlayerMoveLockPolicy() {}

    /** True when vanilla's move body mutates player/ticket membership (section or ignored state changed). */
    public static boolean requiresGlobalTransaction(
            long previousSection, long currentSection,
            boolean previouslyIgnored, boolean shouldIgnore) {
        return previousSection != currentSection || previouslyIgnored != shouldIgnore;
    }
}
