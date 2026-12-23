package com.axalotl.fabrolia.common.platform;

/** The loader for tests that ask which mods are there: none. {@link PlatformUtils} finds it as a service. */
public final class TestModPlatform implements ModPlatform {
    @Override
    public void saveConfig() {
        throw new UnsupportedOperationException("tests do not write the config");
    }

    @Override
    public void reloadConfig() {
        throw new UnsupportedOperationException("tests do not read the config");
    }

    @Override
    public boolean isModLoaded(String id) {
        return false;
    }
}
