package com.axalotl.fabrolia.common.mixin;

import com.axalotl.fabrolia.common.mixin.server.GameTestTickerMixin;
import com.axalotl.fabrolia.common.testsupport.TestSources;
import com.axalotl.fabrolia.common.testsupport.TestUnsafe;
import net.minecraft.gametest.framework.GameTestInfo;
import net.minecraft.gametest.framework.GameTestRunner;
import net.minecraft.gametest.framework.GameTestTicker;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Active game tests mutate live chunks and entities on Main; idle or completed runs must not fence. */
class GameTestTickerFenceTest {

    @Test
    void onlyLiveTestsWithARunnerNeedTheFence() throws Exception {
        Ticker ticker = new Ticker();
        CopyOnWriteArrayList<GameTestInfo> infos = new CopyOnWriteArrayList<>();
        field(ticker, "testInfos", infos);
        field(ticker, "runner", null);

        assertFalse(ticker.fabrolia$hasRunningTests(), "no runner and no tests");

        GameTestInfo info = TestUnsafe.allocate(GameTestInfo.class);
        infos.add(info);
        assertFalse(ticker.fabrolia$hasRunningTests(), "vanilla tick() is a no-op without a runner");

        GameTestRunner runner = TestUnsafe.allocate(GameTestRunner.class);
        field(ticker, "runner", runner);
        assertTrue(ticker.fabrolia$hasRunningTests(), "live test with runner must fence");

        infos.clear();
        assertFalse(ticker.fabrolia$hasRunningTests(),
                "completed run leaves runner set; empty testInfos must not keep fencing every tick");
    }

    @Test
    void minecraftServerTickFencesActiveGameTestsBeforePlainFallback() throws Exception {
        String hook = TestSources.section(
                TestSources.fabroliaSource("common/mixin/server/MinecraftServerMixin.java"),
                "private void fabrolia$admitGameTestTick(", "private void fabrolia$admitTickable(");
        int check = hook.indexOf("fabrolia$hasRunningTests()");
        int fence = hook.indexOf("runFencedMainMutation(");
        int plain = hook.indexOf("runSuccessBodyIfHealthy(");
        assertTrue(check >= 0 && check < fence && fence < plain, hook);

        try (InputStream in = GameTestTickerFenceTest.class.getClassLoader()
                .getResourceAsStream("fabrolia.common.mixins.json")) {
            assertNotNull(in);
            String mixinsJson = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(mixinsJson.contains("\"server.GameTestTickerMixin\""),
                    "GameTestTickerMixin must be registered");
        }
    }

    private static void field(Ticker ticker, String name, Object value) throws Exception {
        TestUnsafe.field(GameTestTicker.class, name);
        TestUnsafe.set(GameTestTickerMixin.class, ticker, name, value);
    }

    private static final class Ticker extends GameTestTickerMixin {
    }
}
