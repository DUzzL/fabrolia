package com.axalotl.fabrolia.common.platform;

import net.minecraft.commands.CommandSourceStack;

import java.lang.reflect.Field;

/**
 * The loader platform for tests that build Fabrolia's command tree without a loader. Command
 * requirements are built at registration from {@link PlatformUtils#commandRequirement}, which
 * needs a platform; this one keeps the interface's vanilla-level requirement.
 */
public final class TestMinecraftPlatform implements MinecraftPlatform {
    private TestMinecraftPlatform() {
    }

    @Override
    public boolean hasPermission(CommandSourceStack source, String node, int level) {
        throw new AssertionError("permission checks go through the node requirement");
    }

    /** Installs this platform unless a platform is already installed. */
    public static synchronized void install() {
        try {
            Field field = PlatformUtils.class.getDeclaredField("minecraftPlatform");
            field.setAccessible(true);
            if (field.get(null) == null) {
                field.set(null, new TestMinecraftPlatform());
            }
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }
}
