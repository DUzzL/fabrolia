package com.axalotl.fabrolia.common.regions;

/** Stackless control-flow signal: off-main chunk-packet build could not claim owner island; fall back to Main. */
public final class OwnerBusyException extends RuntimeException {

    public static final OwnerBusyException INSTANCE = new OwnerBusyException();

    private OwnerBusyException() {
        super("chunk packet build: owner island busy", null, false, false);
    }
}
