package com.axalotl.fabrolia.common.compat;

/**
 * ScalableLux holds each chunk with a ticket until its light is done. Tickets are the server thread's, so there it takes
 * changes in on that thread only. With C2ME they are not, and C2ME tells ScalableLux so.
 */
public final class ScalableLuxTickets {

    public static final boolean ON_ANY_THREAD = ask();

    private ScalableLuxTickets() {}

    private static boolean ask() {
        try {
            return (boolean) Class.forName("ca.spottedleaf.starlight.common.integration.v0.ChunkSystemHooks")
                    .getMethod("isTicketThreadSafe").invoke(null);
        } catch (ReflectiveOperationException | LinkageError unknown) {
            return false;   // no ScalableLux, or a version that keeps the answer elsewhere: the server thread is always right
        }
    }
}
