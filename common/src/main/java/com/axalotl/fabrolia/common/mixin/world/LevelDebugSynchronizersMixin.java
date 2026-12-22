package com.axalotl.fabrolia.common.mixin.world;

import com.axalotl.fabrolia.common.regions.DebugSynchronizersAccess;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.debug.DebugSubscription;
import net.minecraft.util.debug.LevelDebugSynchronizers;
import net.minecraft.util.debug.ServerDebugSubscribers;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

import java.util.Map;

/**
 * Islands add and remove the sources of vanilla's debug renderers while Main polls them. The collections
 * are concurrent ({@link TrackingDebugSynchronizerMixin}); this tells Main when its tick also reads the
 * mobs and blocks behind them.
 */
@Mixin(LevelDebugSynchronizers.class)
public abstract class LevelDebugSynchronizersMixin implements DebugSynchronizersAccess {

    @Shadow @Final private ServerLevel level;
    @Shadow @Final private Map<DebugSubscription<?>, ?> sourceSynchronizers;
    /** Changes only while all islands rest. */
    @Shadow private boolean sleeping;

    @Override
    public boolean fabrolia$awake() {
        return !this.sleeping;
    }

    @Override
    public boolean fabrolia$readsWorldNext(ServerDebugSubscribers subscribers) {
        boolean sleeps = subscribers.enabledSubscriptions().isEmpty();
        // The change registers everything that is loaded, or forgets it.
        if (sleeps != this.sleeping) return true;
        if (sleeps) return false;
        // A chart of the server's tick time has no sources in the world.
        for (ServerPlayer player : this.level.players()) {
            for (DebugSubscription<?> subscription : player.debugSubscriptions()) {
                if (this.sourceSynchronizers.containsKey(subscription)) return true;
            }
        }
        return false;
    }
}
