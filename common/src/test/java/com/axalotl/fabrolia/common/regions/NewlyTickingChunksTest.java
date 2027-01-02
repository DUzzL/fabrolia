package com.axalotl.fabrolia.common.regions;

import it.unimi.dsi.fastutil.longs.LongArrayList;
import org.junit.jupiter.api.Test;

import com.axalotl.fabrolia.common.testsupport.TestSources;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * FIX11 26.4, owner question 11: a block entity of a chunk that has just started ticking ticks first in the tick
 * whose block-entity phase sees the chunk ticking in vanilla. The tick numbers follow the NeoForge probe 1.3.0
 * run c (report 4.2): the chunk attached between ticks 705 and 706, its entities became loaded in the entity
 * management of tick 706 (after the level's block-entity phase), and vanilla ticks its block entities from 707.
 */
final class NewlyTickingChunksTest {
    private static final long CHUNK = NewlyTickingChunks.key(16, 0);
    private static final long OTHER = NewlyTickingChunks.key(17, 1);

    @Test
    void aChangeAfterTheLevelsBlockEntitySlotIsSeenFromTheNextTick() {
        NewlyTickingChunks chunks = new NewlyTickingChunks(null);
        chunks.mainSlot(706, Long.MAX_VALUE);
        chunks.entered(CHUNK, 706);                 // entity management of 706, or between ticks 706 and 707
        long held = NewlyTickingChunks.HELD.sum();
        assertFalse(chunks.ticksAt(CHUNK, 706), "the island's pass of 706, run after Main's tail of 706, waits");
        assertEquals(held + 1, NewlyTickingChunks.HELD.sum());
        assertTrue(chunks.ticksAt(CHUNK, 707), "vanilla's block-entity phase of 707 sees the chunk ticking");
        assertTrue(chunks.ticksAt(CHUNK, 900));
    }

    @Test
    void aChangeBeforeTheLevelsBlockEntitySlotIsSeenInThatTick() {
        NewlyTickingChunks chunks = new NewlyTickingChunks(null);
        chunks.mainSlot(705, Long.MAX_VALUE);
        chunks.entered(CHUNK, 706);                 // chunk source tick of 706, before the slot of 706
        assertFalse(chunks.ticksAt(CHUNK, 705), "an island that is behind does not tick it before 706 either");
        assertTrue(chunks.ticksAt(CHUNK, 706));
    }

    @Test
    void chunksWithoutAStampTickAsBefore() {
        NewlyTickingChunks chunks = new NewlyTickingChunks(null);
        assertTrue(chunks.ticksAt(CHUNK, 1), "no stamps at all");
        chunks.mainSlot(706, Long.MAX_VALUE);
        chunks.entered(CHUNK, 706);
        assertTrue(chunks.ticksAt(OTHER, 706), "another chunk is not held back");
    }

    @Test
    void anIslandFarBehindDoesNotWaitForMainsTick() {
        NewlyTickingChunks chunks = new NewlyTickingChunks(null);
        chunks.entered(CHUNK, 100);
        chunks.entered(OTHER, 100);
        assertFalse(chunks.ticksAt(CHUNK, 96));
        assertFalse(chunks.schedTicksAt(CHUNK, 96));
        assertTrue(chunks.ticksAt(OTHER, 95));
        assertTrue(chunks.schedTicksAt(OTHER, 95));
        assertTrue(chunks.ticksAt(OTHER, 96), "once it ticks, it keeps ticking");
        assertTrue(chunks.schedTicksAt(OTHER, 96));
    }

    @Test
    void bothPhasesOfAChunkStartTogether() {
        NewlyTickingChunks chunks = new NewlyTickingChunks(null);
        chunks.schedSlot(100);
        chunks.entered(CHUNK, 100);                 // block entities from 100, scheduled ticks from 101
        chunks.entered(OTHER, 100);
        assertFalse(chunks.schedTicksAt(CHUNK, 96), "four ticks behind: neither phase starts");
        assertFalse(chunks.ticksAt(CHUNK, 96));
        assertFalse(chunks.schedTicksAt(OTHER, 95), "five ticks behind: block entities first, like vanilla");
        assertTrue(chunks.ticksAt(OTHER, 95));
        assertTrue(chunks.schedTicksAt(OTHER, 96));
        assertTrue(chunks.ticksAt(OTHER, 97));
    }

    @Test
    void aChunkThatTicksIsNotHeldAgainInASlowerIsland() {
        NewlyTickingChunks chunks = new NewlyTickingChunks(null);
        chunks.entered(CHUNK, 100);
        assertTrue(chunks.ticksAt(CHUNK, 100));
        assertTrue(chunks.ticksAt(CHUNK, 98), "merged into an island two ticks behind");
        assertTrue(chunks.schedTicksAt(CHUNK, 98));
        chunks.entered(OTHER, 100);
        assertTrue(chunks.ticksAt(OTHER, 95), "five ticks behind: it starts at once");
        assertTrue(chunks.ticksAt(OTHER, 93), "merged into an island that is even further behind");
    }

    @Test
    void theNewestStampOfAChunkCounts() {
        NewlyTickingChunks chunks = new NewlyTickingChunks(null);
        chunks.mainSlot(705, Long.MAX_VALUE);
        chunks.entered(CHUNK, 706);                 // simulation level enters block ticking: 706
        chunks.mainSlot(706, Long.MAX_VALUE);
        chunks.entered(CHUNK, 706);                 // entities loaded after the slot: 707
        assertFalse(chunks.ticksAt(CHUNK, 706));
        assertTrue(chunks.ticksAt(CHUNK, 707));
    }

    @Test
    void aStampIsDroppedOnceEveryIslandOfTheLevelIsPastIt() {
        NewlyTickingChunks chunks = new NewlyTickingChunks(null);
        chunks.mainSlot(706, Long.MAX_VALUE);
        chunks.entered(CHUNK, 706);                 // 707
        chunks.mainSlot(709, 706);                  // an island still has to run its unit of 706
        chunks.entered(OTHER, 709);                 // 710
        long pruned = NewlyTickingChunks.PRUNED.sum();
        chunks.mainSlot(710, 706);                  // an island still has to run its unit of 706
        assertEquals(2, chunks.size(), "an island behind the stamp still needs it");
        chunks.mainSlot(711, 707);
        assertEquals(1, chunks.size());
        assertEquals(pruned + 1, NewlyTickingChunks.PRUNED.sum());
        assertTrue(chunks.ticksAt(CHUNK, 707));
        chunks.mainSlot(712, Long.MAX_VALUE);       // no island: Main's own tick bounds it
        assertEquals(0, chunks.size());
    }

    @Test
    void stampsOutliveAStallButNotAnIslandThatStaysBehind() {
        NewlyTickingChunks chunks = new NewlyTickingChunks(null);
        chunks.entered(CHUNK, 100);
        chunks.mainSlot(1_299, 99);
        assertFalse(chunks.ticksAt(CHUNK, 99), "an island that only stalled still waits for the chunk's first tick");
        assertFalse(chunks.schedTicksAt(CHUNK, 99));
        chunks.mainSlot(1_300, 99);
        assertEquals(0, chunks.size());
    }

    /**
     * FIX11 26.4 step 6, probe run c (report 4.7): a chunk reloaded from disk into an existing island attached at
     * 703; its entities became loaded in the entity management of 704, after the level's scheduled-tick phase of
     * 704, and vanilla ran its first scheduled tick at 705 (+2).
     */
    @Test
    void scheduledTicksSeeAChangeAfterTheirSlotFromTheNextTick() {
        NewlyTickingChunks chunks = new NewlyTickingChunks(null);
        chunks.schedSlot(704);
        chunks.mainSlot(704, Long.MAX_VALUE);
        chunks.entered(CHUNK, 704);                 // entity management of 704
        long held = NewlyTickingChunks.SCHED_HELD.sum();
        assertFalse(chunks.schedTicksAt(CHUNK, 704), "the island's lane of 704, run after Main's tail of 704, refuses");
        assertEquals(held + 1, NewlyTickingChunks.SCHED_HELD.sum());
        assertTrue(chunks.schedTicksAt(CHUNK, 705), "vanilla's scheduled-tick phase of 705 collects it");
        assertTrue(chunks.schedTicksAt(OTHER, 704), "another chunk is not refused");
    }

    @Test
    void theChunkSourceTickComesAfterTheScheduledSlotAndBeforeTheBlockEntitySlot() {
        NewlyTickingChunks chunks = new NewlyTickingChunks(null);
        chunks.mainSlot(705, Long.MAX_VALUE);       // block-entity slot of 705 done
        chunks.schedSlot(706);                      // scheduled-tick slot of 706 done
        chunks.entered(CHUNK, 706);                 // simulation level in the chunk source tick of 706
        assertTrue(chunks.ticksAt(CHUNK, 706), "the block-entity phase of 706 sees it");
        assertFalse(chunks.schedTicksAt(CHUNK, 706), "the scheduled-tick phase of 706 ran before it");
        assertTrue(chunks.schedTicksAt(CHUNK, 707));
    }

    @Test
    void aChangeBeforeTheScheduledSlotIsSeenInThatTick() {
        NewlyTickingChunks chunks = new NewlyTickingChunks(null);
        chunks.schedSlot(705);
        chunks.entered(CHUNK, 706);                 // another level's tick of 706, before this level's slot
        assertFalse(chunks.schedTicksAt(CHUNK, 705));
        assertTrue(chunks.schedTicksAt(CHUNK, 706));
        assertTrue(new NewlyTickingChunks(null).schedTicksAt(CHUNK, 1), "no stamps at all");
    }

    @Test
    void aStampIsDroppedAfterItsLaterPhase() {
        NewlyTickingChunks chunks = new NewlyTickingChunks(null);
        chunks.schedSlot(706);
        chunks.entered(CHUNK, 706);                 // block entities from 706, scheduled ticks from 707
        chunks.mainSlot(708, 706);                  // an island still has to run its unit of 706
        assertEquals(1, chunks.size());
        chunks.mainSlot(709, 707);
        assertEquals(0, chunks.size());
    }

    @Test
    void theScheduledLanesRefuseAStampedChunkLikeVanillaAndNeverHold() throws Exception {
        String level = TestSources.commonSource("mixin/world/ServerLevelMixin.java");
        int wrap = level.indexOf("private <T> void fabrolia$islandScheduledTicks(");
        int mark = level.indexOf("com.axalotl.fabrolia.common.regions.NewlyTickingChunks.atSchedSlot(this.getLevel());", wrap);
        int slot = level.indexOf(".slotPartitionedAsync(", wrap);
        assertTrue(wrap > 0 && mark > wrap && slot > mark, "Main marks its scheduled-tick slot before the lanes run");

        String ticks = TestSources.commonSource("regions/IslandScheduledTicks.java");
        int prepare = ticks.indexOf("private static <T> void prepareBlockSlice(");
        int exact = ticks.indexOf("boolean exact = tickCheck.test(chunkPos);", prepare);
        int refuse = ticks.indexOf("if (exact && stamps != null && !stamps.schedTicksAt(chunkPos, gameTime)) {", exact);
        int refused = ticks.indexOf("lane.prepared.add(new PreparedChunk<>(chunkPos, container, peek, false));\n"
                + "                continue;", refuse);
        int admit = ticks.indexOf("if (exact) {", refuse);
        assertTrue(prepare > 0 && exact > prepare && refuse > exact && refused > refuse && admit > refused,
                "block lane: a stamped chunk is refused before it can be admitted");
        assertFalse(ticks.substring(refuse, admit).contains("markHold"), "the refusal never holds the unit");

        int slice = ticks.indexOf("BiConsumer<BlockPos, T> ticker,\n"
                + "                                     NewlyTickingChunks stamps) {");
        int sliceCheck = ticks.indexOf("boolean exact = tickCheck.test(chunkPos)\n"
                + "                        && (stamps == null || stamps.schedTicksAt(chunkPos, gameTime));", slice);
        assertTrue(slice > 0 && sliceCheck > slice, "fluid lane: the stamp joins vanilla's refusal");
        assertTrue(ticks.contains("runSlice(access, due, unitTime, budget, tickerRaw, NewlyTickingChunks.ofOrNull(rs.level));"),
                "the island's vanilla lane reads its level's stamps");
        assertTrue(ticks.contains("runSlice(access, dueChunks, gameTime, budget, ticker, null);"),
                "Main's ownerless lane reads vanilla's inputs only");
    }

    @Test
    void thePublishedViewReportsOnlyChunksThatEnterTheLevelSet() {
        CompletedChunkLevels.Builder builder = new CompletedChunkLevels.Builder((byte) 33);
        java.util.function.IntPredicate blockTicking = level -> level <= 32;
        long a = CompletedChunkLevels.pack(16, 0);
        long b = CompletedChunkLevels.pack(17, 1);
        long far = CompletedChunkLevels.pack(-400, 900);
        LongArrayList entered = new LongArrayList();

        builder.set(a, (byte) 31);
        builder.publish(blockTicking, entered::add);
        assertEquals(LongArrayList.of(a), entered, "an absent page counts as the default level");

        entered.clear();
        builder.set(a, (byte) 30);                  // stays inside
        builder.set(b, (byte) 33);                  // stays outside (default)
        builder.set(far, (byte) 34);                // outside
        builder.publish(blockTicking, entered::add);
        assertTrue(entered.isEmpty(), "no chunk entered");

        entered.clear();
        builder.set(a, (byte) 33);                  // leaves: never reported
        builder.set(far, (byte) 32);                // enters
        CompletedChunkLevels view = builder.publish(blockTicking, entered::add);
        assertEquals(LongArrayList.of(far), entered);
        assertEquals(32, view.get(far));
        assertEquals(33, view.get(a));
    }

    @Test
    void theHooksStampBeforeTheChangeIsVisibleAndTheGateReadsAfterVanilla() throws Exception {
        String tracker = TestSources.commonSource("mixin/server/SimulationChunkTrackerMixin.java");
        assertTrue(tracker.contains("this.fabrolia$completedView = stamps == null ? live.publish()\n"
                        + "                : live.publish(net.minecraft.server.level.ChunkLevel::isBlockTicking, stamps::entered);"),
                "the simulation view is published after its entering chunks are stamped");

        String manager = TestSources.commonSource("mixin/server/PersistentEntitySectionManagerMixin.java");
        int wrap = manager.indexOf("@com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation(method = \"processPendingLoads\"");
        int stamp = manager.indexOf("if (stamps != null && map.get(chunkKey) != status) stamps.entered(chunkKey);", wrap);
        int put = manager.indexOf("return original.call(map, chunkKey, status);", stamp);
        assertTrue(wrap > 0 && stamp > wrap && put > stamp, "entities loaded: stamped before the status is put");

        String level = TestSources.commonSource("mixin/world/ServerLevelMixin.java");
        assertTrue(level.contains(".fabrolia$setNewlyTickingChunks(com.axalotl.fabrolia.common.regions.NewlyTickingChunks.of(this.getLevel()));"),
                "the level hands its stamps to its entity manager");

        String chunkMap = TestSources.commonSource("mixin/server/ChunkMapMixin.java");
        int create = chunkMap.indexOf("fabrolia$newlyTicking = new com.axalotl.fabrolia.common.regions.NewlyTickingChunks(this.level);");
        int bind = chunkMap.indexOf(".fabrolia$setChunkMap((ChunkMap) (Object) this);", create);
        assertTrue(create > 0 && bind > create, "the stamps exist before the tracker can publish to them");

        String chunk = TestSources.commonSource("mixin/world/LevelChunkMixin.java");
        int gate = chunk.indexOf("@com.llamalad7.mixinextras.injector.ModifyReturnValue(method = \"isTicking(Lnet/minecraft/core/BlockPos;)Z\"");
        int read = chunk.indexOf("return com.axalotl.fabrolia.common.regions.NewlyTickingChunks.ticksAt(serverLevel, ChunkPos.pack(pos));", gate);
        assertTrue(gate > 0 && read > gate, "the stamp is read after vanilla's own inputs, and only when they say ticking");

        String slot = TestSources.commonSource("mixin/world/LevelMixin.java");
        int mark = slot.indexOf("com.axalotl.fabrolia.common.regions.NewlyTickingChunks.atMainSlot(serverLevel);");
        int tick = slot.indexOf(".tickPartitioned((Level) (Object) this)", mark);
        assertTrue(mark > 0 && tick > mark, "Main marks its block-entity slot before it ticks");
    }
}
