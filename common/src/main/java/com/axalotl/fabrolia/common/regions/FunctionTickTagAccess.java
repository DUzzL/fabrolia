package com.axalotl.fabrolia.common.regions;

/**
 * Duck interface merged onto ServerFunctionManager. 26.4 made
 * {@code ServerFunctionManager.execute} static, so its fence handler reads the
 * manager's Main-confined tick-tag marker through the server's manager.
 */
public interface FunctionTickTagAccess {

    /** True while the manager's {@code tick()} body runs (clean Main root). */
    boolean fabrolia$inTickTag();
}
