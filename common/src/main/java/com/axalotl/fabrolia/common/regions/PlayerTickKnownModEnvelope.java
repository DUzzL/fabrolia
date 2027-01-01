package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.platform.PlatformUtils;
import net.minecraft.server.level.ServerPlayer;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;

/**
 * Fail-closed idle probes for known external player-tick injectors (Carpet, FSit) absent from the
 * common compile classpath; unknown or potentially non-local work keeps the player on Main.
 */
final class PlayerTickKnownModEnvelope {

    private PlayerTickKnownModEnvelope() {}

    private interface Probe {
        boolean idle(ServerPlayer player);
    }

    private static final Probe CARPET = carpetProbe();
    private static final Probe FSIT = fsitProbe();

    static boolean idleForAsync(ServerPlayer player, IslandPlayerTurnSession.PlayerKind kind) {
        return FSIT.idle(player)
                && (kind == IslandPlayerTurnSession.PlayerKind.CARPET || CARPET.idle(player));
    }

    private static Probe carpetProbe() {
        ClassLoader loader = ServerPlayer.class.getClassLoader();
        try {
            Class<?> playerInterface = Class.forName(
                    "carpet.fakes.ServerPlayerInterface", false, loader);
            Class<?> actionPackClass = Class.forName(
                    "carpet.helpers.EntityPlayerActionPack", false, loader);
            Method getActionPack = playerInterface.getMethod("getActionPack");
            Field actions = field(actionPackClass, "actions");
            Field currentBlock = field(actionPackClass, "currentBlock");
            Field itemUseCooldown = field(actionPackClass, "itemUseCooldown");
            Class<?> actionClass = Class.forName(actionPackClass.getName() + "$Action", false, loader);
            Field done = field(actionClass, "done");
            Field next = field(actionClass, "next");
            Field limit = field(actionClass, "limit");
            Field continuous = field(actionClass, "isContinuous");
            return player -> {
                if (!playerInterface.isInstance(player)) return true;
                try {
                    Object pack = getActionPack.invoke(player);
                    if (pack == null || pack.getClass() != actionPackClass) return false;
                    // Without a vehicle, onUpdate's movement controls only write the player's input.
                    // Mining state and cooldowns aren't consumed at all without their action.
                    Map<?, ?> pending = (Map<?, ?>) actions.get(pack);
                    if (pending.isEmpty()) return true;
                    // A successful attack may retry USE in the same turn. Don't predict combinations.
                    if (pending.size() != 1) return false;
                    var entry = pending.entrySet().iterator().next();
                    Object action = entry.getValue();
                    if (action.getClass() != actionClass) return false;
                    return done.getBoolean(action) || localAction(((Enum<?>) entry.getKey()).name(),
                            next.getInt(action), limit.getInt(action), currentBlock.get(pack) != null,
                            continuous.getBoolean(action), itemUseCooldown.getInt(pack));
                } catch (ReflectiveOperationException | RuntimeException failure) {
                    return false;
                }
            };
        } catch (ClassNotFoundException absent) {
            return player -> modAbsent("carpet");
        } catch (ReflectiveOperationException | LinkageError | RuntimeException incompatible) {
            return player -> false;
        }
    }

    /** Action.tick decrements next first. Even a waiting action can run inactiveTick. */
    static boolean localAction(String type, int next, int limit, boolean mining, boolean continuous, int cooldown) {
        return switch (type) {
            case "ATTACK" -> next > 1 && !mining; // inactiveTick aborts a pending block break
            case "DROP_ITEM", "DROP_STACK", "SWAP_HANDS" -> next > 1;
            case "JUMP" -> next > 1 || limit != 1; // only a one-shot can fire the elytra event
            // Inactive use can release an item (even one just started by packet replay). Only
            // uninterrupted use on cooldown does nothing but decrement the player's own timer.
            case "USE" -> next == 1 && continuous && limit == -1 && cooldown > 0;
            default -> false;
        };
    }

    private static Probe fsitProbe() {
        ClassLoader loader = ServerPlayer.class.getClassLoader();
        try {
            Class<?> poseHolder = Class.forName(
                    "dev.rvbsm.fsit.api.FSitPoseHolder", false, loader);
            Method getPose = poseHolder.getMethod("fsit$getPose");
            Field lastSentPose = field(ServerPlayer.class, "fsit$lastSentPose");
            Field sneakTrigger = field(ServerPlayer.class, "fsit$sneakTriggerTime");
            Field lastShift = field(ServerPlayer.class, "fsit$lastShiftKeyDown");
            Field attached = field(ServerPlayer.class, "fsit$attachedEntity");
            Field pendingRider = field(ServerPlayer.class, "fsit$pendingRider");
            return player -> {
                if (!poseHolder.isInstance(player)) return true;
                try {
                    return PlayerTickKnownModPoseState.idle(
                                    getPose.invoke(player), lastSentPose.get(player))
                            && PlayerTickKnownModPoseState.localSneak(
                                    sneakTrigger.getInt(player), lastShift.getBoolean(player))
                            && attached.get(player) == null
                            && pendingRider.get(player) == null;
                } catch (ReflectiveOperationException | RuntimeException failure) {
                    return false;
                }
            };
        } catch (ClassNotFoundException absent) {
            return player -> modAbsent("fsit");
        } catch (ReflectiveOperationException | LinkageError | RuntimeException incompatible) {
            return player -> false;
        }
    }

    private static Field field(Class<?> owner, String name) throws NoSuchFieldException {
        Field field = owner.getDeclaredField(name);
        if (!field.trySetAccessible()) {
            throw new IllegalStateException("cannot inspect " + owner.getName() + "." + name);
        }
        return field;
    }

    private static boolean modAbsent(String id) {
        try {
            return !PlatformUtils.isModLoaded(id);
        } catch (RuntimeException platformFailure) {
            return false;
        }
    }

}

/** MC-free value predicate kept separate so the valid fresh-player state is unit-testable. */
final class PlayerTickKnownModPoseState {

    private PlayerTickKnownModPoseState() {}

    /**
     * FSit initialises the current pose to STANDING, while its last-sent pose remains
     * null until the first pose packet. That unsent baseline is idle; a non-standing
     * current or previously sent pose remains fail-closed.
     */
    static boolean idle(Object currentPose, Object lastSentPose) {
        return enumName(currentPose).equals("STANDING")
                && (lastSentPose == null || enumName(lastSentPose).equals("STANDING"));
    }

    // sneakWindow decrements the timer before testing it. Only a second release can
    // start a pose. Don't predict the current input: packet replay can still change it.
    static boolean localSneak(int window, boolean previouslyDown) {
        return !previouslyDown || window <= 1;
    }

    private static String enumName(Object value) {
        if (value instanceof Enum<?> e) return e.name();
        throw new ClassCastException("expected enum pose, got "
                + (value == null ? "null" : value.getClass().getName()));
    }
}
