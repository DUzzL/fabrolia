package com.axalotl.fabrolia.common.mixin.server;

import com.axalotl.fabrolia.common.regions.GameTestTickerAccess;
import net.minecraft.gametest.framework.GameTestInfo;
import net.minecraft.gametest.framework.GameTestRunner;
import net.minecraft.gametest.framework.GameTestTicker;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

import java.util.Collection;

/**
 * Active game tests mutate live chunks, ticks and entities on Main. Checking both fields avoids
 * fencing after a run completes (vanilla leaves {@code runner} set once {@code testInfos} empties).
 */
@Mixin(GameTestTicker.class)
public abstract class GameTestTickerMixin implements GameTestTickerAccess {

    @Shadow private @Nullable GameTestRunner runner;
    @Shadow @Final private Collection<GameTestInfo> testInfos;

    @Override
    public boolean fabrolia$hasRunningTests() {
        return this.runner != null && !this.testInfos.isEmpty();
    }
}
