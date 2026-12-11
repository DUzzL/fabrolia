package com.axalotl.fabrolia.common.platform;

import net.minecraft.commands.CommandSourceStack;

import java.util.function.Predicate;

public class PlatformPermission {

    /** The same check as the command node's requirement ({@link #require}). */
    public static boolean check(CommandSourceStack source, String node, int level) {
        return require(node, level).test(source);
    }

    public static Predicate<CommandSourceStack> require(String node, int level) {
        return PlatformUtils.commandRequirement(node, level);
    }
}