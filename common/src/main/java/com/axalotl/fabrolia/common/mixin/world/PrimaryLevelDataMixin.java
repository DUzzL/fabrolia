package com.axalotl.fabrolia.common.mixin.world;

import com.axalotl.fabrolia.common.regions.IslandClock;
import com.axalotl.fabrolia.common.regions.RawGameTime;
import net.minecraft.world.level.storage.PrimaryLevelData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

/**
 * Routes {@code getGameTime()} through the island logical clock when executing in an island context;
 * non-island callers (main, IO, saves) read {@code this.gameTime} directly.
 * {@code DerivedLevelData} delegates here, covering all dimensions with one hook.
 */
@Mixin(PrimaryLevelData.class)
public abstract class PrimaryLevelDataMixin implements RawGameTime {

    @Shadow private long gameTime;

    /**
     * @author Fabrolia
     * @reason Route game-time reads through the active island clock without injector callback overhead.
     */
    @Overwrite
    public long getGameTime() {
        long island = IslandClock.gameTime();
        return island >= 0 ? island : this.gameTime;
    }

    /** Raw counter regardless of execution context (used by clock-domain rebasing). */
    @Override
    public long fabrolia$rawGameTime() {
        return this.gameTime;
    }
}
