package com.axalotl.fabrolia.common.utils;

import com.axalotl.fabrolia.common.regions.RegionWorkerThread;
import net.minecraft.world.level.Level;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * The sequence that random tick positions are taken from: {@code Level.randValue}, and one of its own for each region
 * worker.
 *
 * <p>Every draw follows from the one before, and the sequence is weak: the layer of a position says much about the layer
 * of the next one. With one sequence for all islands, the island that takes the next draw is the one whose last random
 * tick was over first, and that depends on the layer it hit. Some layers of a section got five percent more ticks than
 * in vanilla and others two percent fewer.
 */
public final class RandomTickSequence {

    private RandomTickSequence() {
    }

    public static int last(Level level) {
        return Thread.currentThread() instanceof RegionWorkerThread worker ? worker.randomTickValue : level.randValue;
    }

    public static void advance(Level level, int value) {
        if (Thread.currentThread() instanceof RegionWorkerThread worker) {
            worker.randomTickValue = value;
        } else {
            level.randValue = value;
        }
    }

    /**
     * Leads every use of the field in the finished level classes here, also those that other mods add. Lithium draws in
     * two methods of its own. A class of its own, because {@code Level} is still being loaded when this runs.
     */
    public static final class Transform {

        private static final String LEVEL = "net/minecraft/world/level/Level";
        private static final String SEQUENCE = "com/axalotl/fabrolia/common/utils/RandomTickSequence";

        private Transform() {
        }

        /** Returns the number of uses that were changed. */
        public static int apply(ClassNode levelClass) {
            int changed = 0;
            for (MethodNode method : levelClass.methods) {
                if (method.name.equals("<init>")) continue;
                for (AbstractInsnNode node : method.instructions) {
                    if (!(node instanceof FieldInsnNode use) || !use.name.equals("randValue") || !use.desc.equals("I")) {
                        continue;
                    }
                    method.instructions.set(use, use.getOpcode() == Opcodes.GETFIELD
                            ? new MethodInsnNode(Opcodes.INVOKESTATIC, SEQUENCE, "last", "(L" + LEVEL + ";)I", false)
                            : new MethodInsnNode(Opcodes.INVOKESTATIC, SEQUENCE, "advance", "(L" + LEVEL + ";I)V", false));
                    changed++;
                }
            }
            return changed;
        }
    }
}
