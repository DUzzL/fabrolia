package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.ParallelProcessor;
import com.axalotl.fabrolia.common.testsupport.TestSources;
import com.mojang.brigadier.StringReader;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.selector.EntitySelector;
import net.minecraft.commands.arguments.selector.EntitySelectorParser;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.Marker;
import net.minecraft.world.flag.FeatureFlagSet;
import net.minecraft.world.flag.FeatureFlags;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;

import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.allocate;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.set;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.setUnchecked;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Who runs the per-tick functions for what vanilla's selectors find although nobody ticks it. */
@Isolated
class RestingEntitiesTest {

    private static final Predicate<Entity> ALL = e -> true;
    /** The x of a block in the second island (region cell 20). */
    private static final double FAR = 20 * (16 << RegionGrid.DEFAULT_SHIFT) + 8.5;

    private RegionPreparationRoutedCommandTest.Fixture f;
    private FunctionPartition island;
    private FunctionPartition other;

    @BeforeEach
    void open() throws Exception {
        FunctionPlanFixture.bootstrap();
        f = new RegionPreparationRoutedCommandTest.Fixture(TestLevel.class, 1, new long[]{20L});
        Long2ObjectOpenHashMap<EpochDomain> domains = new Long2ObjectOpenHashMap<>();
        domains.put(0L, f.island.domain);
        domains.put(20L, f.extra.getFirst().domain);
        setUnchecked(RegionizedServer.class, f.runtime, "cellDomainSnapshot", domains);
        island = FunctionPartition.island(f.runtime, f.island, ALL);
        other = FunctionPartition.island(f.runtime, f.extra.getFirst(), ALL);
    }

    @AfterEach
    void close() throws Exception {
        RestingEntities.clearLevel(f.level);
        f.close();
    }

    private Mob rest(double x) {
        Mob mob = new Mob(f.level);
        mob.setPos(x, 0, 8.5);
        RestingEntities.update(f.level, mob, true);
        return mob;
    }

    @Test
    void whitespaceBeforeNegationDoesNotExcludeUntaggedEntities() throws Exception {
        var plan = new FunctionPlanFixture().tag("minecraft:tick", "p:read")
                .function("p:read", "execute as @e[tag=\t!ready] run tag @s add seen").plan();
        var line = plan.tickRoots.getFirst().lines().getFirst();
        Mob untagged = rest(8.5);
        rest(10).addTag("ready");
        var pass = island.open(1, false);
        assertTrue(pass.maySelect(line));
        assertEquals(List.of(untagged), pass.select(line.fanOut(), source(), line.requiredTag()));
    }

    @Test
    void candidateHintsFollowChangesBetweenLinesWithoutChangingThePass() throws Exception {
        FunctionPlan plan = new FunctionPlanFixture().tag("minecraft:tick", "p:read")
                .function("p:read", "execute as @e[tag=ready] run tag @s add seen",
                        "execute as @e[type=arrow] run tag @s add projectile").plan();
        var tag = plan.tickRoots.getFirst().lines().getFirst();
        var arrows = plan.tickRoots.getFirst().lines().getLast();
        Mob a = rest(8.5), b = rest(10);
        var pass = island.open(1, false);
        assertFalse(pass.maySelect(tag));
        assertFalse(pass.maySelect(arrows));
        assertEquals(List.of(), pass.select(tag.fanOut(), source(), tag.requiredTag()));
        a.entityTags().addAll(List.of("ready", "second"));
        b.addTag("ready");
        assertTrue(pass.maySelect(tag));
        assertEquals(List.of(a, b), pass.select(tag.fanOut(), source(), tag.requiredTag()));
        a.removeTag("ready");
        set(Entity.class, b, "type", EntityTypes.ARROW);
        assertTrue(pass.maySelect(arrows));
        assertEquals(List.of(b), pass.select(arrows.fanOut(), source(), arrows.requiredTag()));
        Mob born = rest(12);
        born.addTag("ready");
        pass.adopt(List.of(born));
        assertEquals(List.of(b, born), pass.select(tag.fanOut(), source(), tag.requiredTag()));
        b.setPos(FAR, 0, 8.5);
        RestingEntities.update(f.level, b, true);
        assertEquals(List.of(born), pass.select(tag.fanOut(), source(), tag.requiredTag()));
        assertEquals(List.of(), pass.select(arrows.fanOut(), source(), arrows.requiredTag()));
        assertEquals(List.of(), other.open(2, false).entities, "not again in the same logical tick");
    }

    @Test
    void theIslandOfItsChunkRunsThemAtEveryHead() {
        Mob here = rest(8.5), there = rest(FAR);

        assertEquals(List.of(here), island.open(1, false).entities);
        f.island.domain.unitGameTime++;
        assertEquals(List.of(here), island.open(2, false).entities, "nobody ticks it: every head takes it");
        assertEquals(List.of(there), other.open(3, false).entities);
        assertTrue(island.owns(here));
        assertFalse(island.owns(there));
        assertTrue(FunctionPartition.island(f.runtime, f.island, e -> false).open(4, false).isEmpty(),
                "no line can ask for it");
    }

    @Test
    void theHeadOfAWholeTickLeavesThemOutOnce() {
        Mob mob = rest(8.5);
        island.open(1, false);

        assertEquals(FunctionPassMark.Claim.NEW, mob.fabrolia$claimRestingPass(-8), "Main ran the functions of this tick");
        f.island.domain.unitGameTime++;
        assertTrue(island.open(2, false).isEmpty());
        f.island.domain.unitGameTime++;
        assertEquals(List.of(mob), island.open(3, false).entities);
    }

    @Test
    void aRestingTransferDoesNotRepeatTheSameLogicalHead() {
        Mob mob = rest(8.5);
        f.island.domain.unitGameTime = 41;
        assertEquals(List.of(mob), island.open(1, false).entities);

        mob.setPos(FAR, 0, 8.5);
        RestingEntities.update(f.level, mob, true);
        f.extra.getFirst().domain.unitGameTime = 41;
        assertTrue(other.open(2, false).isEmpty(), "already served on the source island");
        f.extra.getFirst().domain.unitGameTime = 42;
        assertEquals(List.of(mob), other.open(3, false).entities);
    }

    @Test
    void wakingInTheDestinationDoesNotRepeatTheHead() {
        Mob mob = rest(8.5);
        f.island.domain.unitGameTime = 41;
        assertEquals(List.of(mob), island.open(1, false).entities);

        mob.setPos(FAR, 0, 8.5);
        RestingEntities.update(f.level, mob, false);
        Region destination = f.runtime.regionizer().regionForGridKey(20L);
        destination.domain = f.extra.getFirst().domain;
        destination.domain.unitGameTime = 41;
        mob.fabrolia$setRegionKey(20L);
        destination.entities.add(mob);
        assertTrue(other.open(2, false).isEmpty(), "waking doesn't undo the pass");
        assertFalse(mob.fabrolia$functionPassOwed(), "Main must not recover it either");
        mob.fabrolia$functionPassTick();
        destination.domain.unitGameTime = 42;
        assertEquals(List.of(mob), other.open(3, false).entities);
    }

    @Test
    void theyAreFiledWhereTheyStand() {
        Mob mob = rest(8.5);
        mob.setPos(FAR, 0, 8.5);
        RestingEntities.update(f.level, mob, true);
        assertTrue(island.open(1, false).isEmpty());
        assertEquals(List.of(mob), other.open(2, false).entities);

        RestingEntities.update(f.level, mob, false);
        assertTrue(other.open(3, false).isEmpty());
        assertFalse(RestingEntities.holds(mob));
        assertEquals(FunctionPassMark.Claim.NEW, mob.fabrolia$claimFunctionPass(4), "it ticks now and owes its next pass");
    }

    @Test
    void oneThatTicksAgainInAWholeTickIsLeftOutOnceToo() {
        Mob mob = rest(8.5);
        mob.fabrolia$claimRestingPass(-8);
        RestingEntities.update(f.level, mob, false);
        assertEquals(FunctionPassMark.Claim.TAKEN, mob.fabrolia$claimFunctionPass(5));
    }

    @Test
    void aJoiningPlayerCanRecoverItsFirstPassButANewbornMobCannot() throws Exception {
        Player player = allocate(Player.class);
        set(Entity.class, player, "level", f.level);
        set(Entity.class, player, "passengers", com.google.common.collect.ImmutableList.of());
        player.lease = new EntityTickLease();
        player.mark = FunctionPassMark.newMark(player);
        FunctionPartition recovery = FunctionPartition.mainSyncTree(player, null);
        assertEquals(List.of(player), recovery.open(1, false).players);
        assertTrue(recovery.open(2, false).isEmpty(), "no second pass before the first turn");
        Mob mob = new Mob(f.level);
        FunctionPartition newborn = FunctionPartition.mainSyncTree(mob, null);
        assertTrue(newborn.open(3, false).isEmpty());
        mob.fabrolia$functionPassTick();
        assertEquals(List.of(mob), newborn.open(4, false).entities);
    }

    /** Vanilla's {@code @a} walks the player list; with a place it walks the players of the level. */
    @Test
    void aRemovedPlayerIsFoundByAllPlayersWithoutAPlace() throws Exception {
        Player player = allocate(Player.class);
        set(Entity.class, player, "level", f.level);
        set(Entity.class, player, "removalReason", Entity.RemovalReason.KILLED);
        player.mark = FunctionPassMark.newMark(player);
        set(Entity.class, player, "chunkPosition", new ChunkPos(500, 500));

        FunctionPartition.Pass pass = FunctionPartition.removedPlayer(player, null).open(1, false);
        assertEquals(List.of(player), pass.select(selector("@a"), source()));
        assertEquals(List.of(), pass.select(selector("@a[x=8000,y=0,z=8000,distance=..100]"), source()));
        assertEquals(List.of(), pass.select(selector("@e"), source()));
        assertTrue(FunctionPartition.mainSyncTree(new Mob(f.level), null).open(2, false)
                .select(selector("@a"), source()).isEmpty());
    }

    /** Vanilla's four callbacks change what a selector finds and what ticks; a move can change the cell alone. */
    @Test
    void theEntityManagerFilesThem() throws Exception {
        String manager = TestSources.commonSource("mixin/server/PersistentEntitySectionManagerMixin.java");
        for (String callback : List.of("fabrolia$onStartTracking(", "fabrolia$onStopTicking(", "fabrolia$restingEntityMoved(")) {
            assertTrue(body(manager, callback).contains("fabrolia$updateResting(level, entity)"), callback);
        }
        for (String callback : List.of("fabrolia$onStartTicking(", "fabrolia$onStopTracking(")) {
            assertTrue(body(manager, callback).contains("RestingEntities.update(level, entity, false)"), callback);
        }
        assertTrue(body(TestSources.commonSource("mixin/server/PersistentEntitySectionManagerCallbackMixin.java"),
                "void fabrolia$onMove(").contains("manager.fabrolia$restingEntityMoved(moved)"));
    }

    private static String body(String source, String method) {
        return TestSources.section(source, method, "\n    }\n");
    }

    private static EntitySelector selector(String text) throws Exception {
        return new EntitySelectorParser(new StringReader(text), true).parse();
    }

    private CommandSourceStack source() {
        return new CommandSourceStack(CommandSource.NULL, Vec3.ZERO, Vec2.ZERO, f.level,
                PermissionSet.ALL_PERMISSIONS, Component.literal("Server"), f.server);
    }

    private static final class Mob extends Marker
            implements RestingEntities.Rests, FunctionPassMark, RegionKeyed, ParallelProcessor.TickGuard, FunctionTags.Access {
        private final AtomicLong mark = FunctionPassMark.newMark(this);
        private final EntityTickLease lease = new EntityTickLease();
        private RestingEntities.Spot spot;
        private long restingHead = Long.MIN_VALUE;
        private long key = NO_REGION;

        Mob(ServerLevel level) {
            super(EntityTypes.MARKER, level);
            setUnchecked(Entity.class, this, "tags", new FunctionTags());
        }

        @Override public boolean fabrolia$mayMatch(EntityType<?> exact, long requiredTag) {
            return (exact == null || getType() == exact) && ((FunctionTags) entityTags()).mayContain(requiredTag);
        }

        @Override public long fabrolia$restingHead() { return restingHead; }
        @Override public void fabrolia$restingHead(long tick) { restingHead = tick; }
        @Override public RestingEntities.Spot fabrolia$restingSpot() { return spot; }
        @Override public void fabrolia$restingSpot(RestingEntities.Spot spot) { this.spot = spot; }
        @Override public Claim fabrolia$claimFunctionPass(long id) { return FunctionPassMark.claim(mark, id); }
        @Override public Claim fabrolia$claimRestingPass(long id) { return FunctionPassMark.claimResting(mark, id); }
        @Override public void fabrolia$restingEnds() { FunctionPassMark.restingEnds(mark); }
        @Override public void fabrolia$functionPassTick() { restingHead = Long.MIN_VALUE; mark.set(OWED); }
        @Override public boolean fabrolia$functionPassOwed() { return mark.get() == OWED; }
        @Override public long fabrolia$visibleOrder() { return getId(); }
        @Override public void fabrolia$visibleOrder(long number) {}
        @Override public long fabrolia$getRegionKey() { return key; }
        @Override public void fabrolia$setRegionKey(long key) { this.key = key; }
        @Override public boolean fabrolia$tryMarkRegionTick(long token) { return true; }
        @Override public boolean fabrolia$carryRegionTickMark(long from, long to) { return false; }
        @Override public EntityTickLease fabrolia$tickLease() { return lease; }
        @Override public byte fabrolia$getSyncCache() { return 0; }
        @Override public void fabrolia$setSyncCache(byte v) {}
    }

    private static final class Player extends ServerPlayer implements FunctionPassMark, ParallelProcessor.TickGuard {
        private AtomicLong mark;
        private EntityTickLease lease;

        private Player() { super(null, null, null, null); }

        @Override public EntityTickLease fabrolia$tickLease() { return lease; }
        @Override public byte fabrolia$getSyncCache() { return 0; }
        @Override public void fabrolia$setSyncCache(byte v) {}
        @Override public Claim fabrolia$claimFunctionPass(long id) { return FunctionPassMark.claim(mark, id); }
        @Override public Claim fabrolia$claimRestingPass(long id) { return Claim.NEW; }
        @Override public void fabrolia$restingEnds() {}
        @Override public void fabrolia$functionPassTick() {}
        @Override public boolean fabrolia$functionPassOwed() { return mark.get() == OWED; }
        @Override public long fabrolia$visibleOrder() { return 0L; }
        @Override public void fabrolia$visibleOrder(long number) {}
    }

    private static final class TestLevel extends ServerLevel {
        private int nextId;

        private TestLevel() { super(null, null, null, null, null, null, List.of(), false); }

        @Override public long getGameTime() { return 10L; }
        @Override public GameRules getGameRules() { return null; }
        @Override public FeatureFlagSet enabledFeatures() { return FeatureFlags.VANILLA_SET; }
        @Override public int getNextEntityId() { return ++nextId; }
    }
}
