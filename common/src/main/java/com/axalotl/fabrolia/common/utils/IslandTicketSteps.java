package com.axalotl.fabrolia.common.utils;

/**
 * Island-tick ticket expiry ({@code TicketStorageMixin}): how many decrements a
 * purge pass owes a ticket of an island that is behind the wall clock. One per
 * island tick since the previous pass, measured only against a memo from the
 * directly preceding wall tick: an island may go minutes without a timed
 * ticket (its memo is then stale), and counting all of those ticks at once
 * would expire a fresh ticket on its first pass.
 */
public final class IslandTicketSteps {

    private IslandTicketSteps() {}

    /**
     * @param seenWall wall time of the memo (0 = never)
     * @param seenL    island L in the memo
     * @param wall     wall time of this pass
     * @param l        island L now
     * @return decrements this pass owes (0 while the island stands still)
     */
    public static long steps(long seenWall, long seenL, long wall, long l) {
        if (seenWall == 0L || wall - seenWall != 1L || l < seenL) {
            return 1L; // no usable memo: one pass, one tick (vanilla's rule)
        }
        // Main and the island are not in phase: one pass can see 0 island ticks
        // and the next 2. More means Main stalled while the island ran; a ticket
        // renewed during those units (pearl renewals are routed to Main) must
        // not lose them all at once, so the pass owes at most 2. Deviation: a
        // ticket can outlive a Main stall by its length, never expire early.
        return Math.min(l - seenL, 2L);
    }

    /**
     * Whether a ticket must wait for its chunk to load before it ages, given that vanilla's
     * {@code canTicketExpire} said it may. Vanilla never ages such a ticket mid-load: its holder adds
     * the full-chunk future and each generation task as save dependencies, so it is not ready for
     * saving until the chunk is loaded. C2ME reports its holder ready between two status steps; a
     * one-tick {@code SPAWN_SEARCH} ticket then expired after two purges of a catch-up burst while its
     * chunk still loaded, and the joining player was dropped. The test is a no-op under vanilla's chunk
     * system (a pending full-chunk future means vanilla already said no).
     * <p>
     * Only a loading ticket waits: it holds its chunk at full level, so the load it waits for always
     * runs to its end (C2ME drives a holder at full level or below without a request, unlike its
     * deferred border levels). A ticket that only simulates would wait on a load nobody asked for.
     *
     * @param doesLoad            the ticket type loads its chunk ({@code TicketType.doesLoad})
     * @param canExpireIfUnloaded the ticket type may expire while its chunk is not loaded
     * @param ticketLevel         the ticket's level
     * @param fullChunkLevel      the level of a full chunk ({@code ChunkLevel.byStatus(FullChunkStatus.FULL)})
     * @return true if the ticket asks for a full chunk and so waits while that chunk loads
     */
    public static boolean waitsForLoad(boolean doesLoad, boolean canExpireIfUnloaded, int ticketLevel,
                                       int fullChunkLevel) {
        return doesLoad && !canExpireIfUnloaded && ticketLevel <= fullChunkLevel;
    }
}
