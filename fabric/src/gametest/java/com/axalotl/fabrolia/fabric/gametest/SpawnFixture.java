package com.axalotl.fabrolia.fabric.gametest;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Mob;

import java.util.function.Consumer;

/** Scope the test mod's deterministic inputs and injected failures to one synchronous spawn call. */
public final class SpawnFixture {
    private static final ScopedValue<SpawnFixture> CURRENT = ScopedValue.newInstance();

    public final ServerLevel level;
    public final BlockPos position;
    public final Consumer<Mob> beforeFinalize;
    private boolean packChosen;

    public SpawnFixture(ServerLevel level, BlockPos position, Consumer<Mob> beforeFinalize) {
        this.level = level;
        this.position = position;
        this.beforeFinalize = beforeFinalize;
    }

    /** One deterministic pack: its spawn-table entry supplies one candidate. */
    public float packSizeSeed() {
        if (packChosen) return 0.0f;
        packChosen = true;
        return 0.5f;
    }

    public static SpawnFixture current() {
        return CURRENT.isBound() ? CURRENT.get() : null;
    }

    public void run(Runnable spawn) {
        ScopedValue.where(CURRENT, this).run(spawn);
    }
}
