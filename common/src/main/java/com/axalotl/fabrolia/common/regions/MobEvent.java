package com.axalotl.fabrolia.common.regions;

import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.gameevent.GameEvent;
import net.minecraft.world.phys.Vec3;

/** Only this event inherits its source's vibration flags. A listener may immediately emit a different event. */
public record MobEvent(ServerLevel level, Holder<GameEvent> event, Vec3 point, GameEvent.Context context,
                       boolean spectator, boolean careful, boolean dampens) implements Runnable {
    private static final ScopedValue<MobEvent> CURRENT = ScopedValue.newInstance();

    public static void record(ServerLevel level, Holder<GameEvent> event, Vec3 point, GameEvent.Context context) {
        Entity source = context.sourceEntity();
        MobTurn.record(new MobEvent(level, event, point, context, source != null && source.isSpectator(),
                source != null && source.isSteppingCarefully(), source != null && source.dampensVibrations()));
    }

    public static MobEvent replay(GameEvent.Context context) {
        if (!CURRENT.isBound()) return null;
        MobEvent current = CURRENT.get();
        return current.context == context ? current : null;
    }

    @Override public void run() {
        ScopedValue.where(CURRENT, this).run(() -> level.gameEvent(event, point, context));
    }
}
