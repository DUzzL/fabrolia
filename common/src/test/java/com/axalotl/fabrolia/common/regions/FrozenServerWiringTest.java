package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;

import static com.axalotl.fabrolia.common.testsupport.TestSources.commonRegionsSource;
import static com.axalotl.fabrolia.common.testsupport.TestSources.commonSource;
import static com.axalotl.fabrolia.common.testsupport.TestSources.section;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * /tick freeze: island units run no body while the server is frozen (IslandTickUnit), but
 * vanilla's frozen tick still ticks players and publishes and pairs every tracker. Main
 * takes both over.
 */
class FrozenServerWiringTest {

    @Test
    void frozenServerTicksIslandPlayersOnMain() throws Exception {
        String a5 = commonRegionsSource("AsyncIslandPlayerTicks.java");
        String eligible = section(a5, "private static boolean eligible(ServerPlayer player, ServerLevel level,",
                "private static boolean islandVenueAvailable(");
        assertTrue(eligible.contains("if (level.tickRateManager().isFrozen()"),
                "no player is eligible for its island while the server is frozen, steps included");

        String v2 = commonRegionsSource("RegionalPlayerEntityTicksV2.java");
        String handOff = section(v2, "public static void handOffPlayersWhileFrozen(",
                "private static void quiesceIslandsAndClear(");
        int frozen = handOff.indexOf("server.tickRateManager().isFrozen()");
        int owned = handOff.indexOf("AsyncIslandPlayerTicks.anyIslandOwnsPlayer(server)", frozen);
        int clear = handOff.indexOf("quiesceIslandsAndClear(server, true, () -> {});", owned);
        int land = handOff.indexOf("AsyncIslandPlayerTicks.landFrozenHandoffs(server);", clear);
        assertTrue(frozen > 0 && owned > frozen && clear > owned && land > clear,
                "a frozen server hands the island-owned players to Main through the gate's quiesced clear"
                        + " and has them before the tick's bodies");

        String rs = commonRegionsSource("RegionizedServer.java");
        String pass = section(rs, "public void tickGlobalEntitiesInVanillaOrder(", "void tickWhileFrozen(");
        int gate = pass.indexOf("boolean frozen = asyncActive && !level.tickRateManager().runsNormally();");
        int empty = pass.indexOf("if (!frozen && !hasGlobalDomainEntities()) return;", gate);
        int list = pass.indexOf("for (Entity entity : snapshot) {", empty);
        int tick = pass.indexOf("tickWhileFrozen(entity, consumer);", list);
        int region = pass.indexOf("fabrolia$getRegionKey()", tick);
        assertTrue(gate > 0 && empty > gate && list > empty && tick > list && region > tick,
                "without units Main walks vanilla's whole list, islands included");
        // A vehicle whose rider keeps its transfer waiting left in an earlier tick, and its departure ends with its tick.
        String held = section(rs, "void tickWhileFrozen(", "\n    }\n");
        int skipped = held.indexOf("|| waitsForNetherSide(entity)");
        int ticked = held.indexOf("consumer.accept(entity);", skipped);
        assertTrue(skipped > 0 && ticked > skipped
                && held.indexOf("NetherPortalTransfers.completeTickLocalDeparture(entity);", ticked) > ticked);
        int skippedToo = pass.indexOf("if (waitsForNetherSide(entity)) continue;", tick);
        assertTrue(skippedToo > tick && skippedToo < region
                && pass.contains("NetherPortalTransfers.completeTickLocalDeparture(entity);"));
        assertTrue(section(rs, "private static boolean waitsForNetherSide(", "\n    }\n")
                .contains("|| isPortalPending(entity.getVehicle())"), "a rider would get the ticks of the wait on top");
        assertTrue(section(commonSource("mixin/world/ServerLevelMixin.java"), "private static void fabrolia$tickFlatSerialEntity(",
                "entity.checkDespawn();").contains("|| fabrolia$waitsForNetherSide(entity)) return;"));
        String setEnabled = section(v2, "public static boolean setEnabled(", "public static void handOffPlayersWhileFrozen(");
        assertTrue(setEnabled.contains("quiesceIslandsAndClear(server, !value, () -> enabled = value);"),
                "the operator gate and the freeze share one transition");

        String mixin = commonSource("mixin/server/MinecraftServerMixin.java");
        int wrapper = mixin.indexOf("private void fabrolia$regionalPlayerServerPhase(");
        int call = mixin.indexOf("RegionalPlayerEntityTicksV2.handOffPlayersWhileFrozen(self);", wrapper);
        int begin = mixin.indexOf("RegionalPlayerEntityTicksV2.beginServerTick(self);", wrapper);
        int original = mixin.indexOf("original.call(haveTime);", wrapper);
        assertTrue(wrapper > 0 && call > wrapper && begin > call && original > begin,
                "the handoff runs at the head of tickChildren, before its phase and any level tick");
    }

    @Test
    void frozenServerFlushesIslandTrackersBeforeVanillasPass() throws Exception {
        String level = commonSource("mixin/world/ServerLevelMixin.java");
        String send = section(level, "private void fabrolia$admitEntityTrackingSend(", "@WrapOperation");
        int flush = send.indexOf("runtime.publishFrozenIslandTracking();");
        int vanilla = send.indexOf("original.call(instance);", flush);
        assertTrue(flush > 0 && vanilla > flush, "the islands' flush comes right before vanilla's pass");

        String rs = commonRegionsSource("RegionizedServer.java");
        String body = section(rs, "public void publishFrozenIslandTracking() {", "\n    }\n");
        int gate = body.indexOf("if (!asyncActive || level.tickRateManager().runsNormally()) return;");
        int claim = body.indexOf("!IslandCommands.tryMainClaim(island, \"frozenTracking\")", gate);
        int run = body.indexOf("IslandEntityTracking.flushFrozen(this, island);", claim);
        int release = body.indexOf("IslandCommands.mainRelease(island);", run);
        assertTrue(gate > 0 && claim > gate && run > claim && release > run,
                "only a frozen server (no step) flushes, each island under one non-blocking claim");
        assertTrue(body.contains("island.submitQueued.get()"), "a queued unit keeps its own tail");

        String tracking = commonRegionsSource("IslandEntityTracking.java");
        String frozen = section(tracking, "static void flushFrozen(", "private static final class OwnedCells");
        assertTrue(frozen.contains("instanceof ServerPlayer")
                        && frozen.contains("publishCurrent(runtime, island, tracker, owned);"),
                "players are on Main while frozen; every other tracker takes the tail's revalidated path");
    }
}
