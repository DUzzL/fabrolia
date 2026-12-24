package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.ParallelProcessor;
import com.axalotl.fabrolia.common.mixin.entity.EntityLevelCallbackAccessor;
import com.axalotl.fabrolia.common.testsupport.TestAsm;
import com.axalotl.fabrolia.common.testsupport.TestSources;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.dedicated.DedicatedPlayerList;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.PlayerList;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.animal.pig.Pig;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.entity.EntityInLevelCallback;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.FieldInsnNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static com.axalotl.fabrolia.common.testsupport.TestSources.section;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.field;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.set;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.unsafe;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@link ForeignEntityEffects}: effects on an entity that another island ticks, such as a shooter who left. */
final class ForeignEntityEffectsTest {

    @Test
    void anIslandChangesOnlyItsOwnEntities() throws Exception {
        onWorkerOfHome(true, (home, other) -> {
            assertFalse(ForeignEntityEffects.isForeign(pig(home, 3)), "its own cell");
            assertTrue(ForeignEntityEffects.isForeign(pig(home, 8 * 20 + 3)), "another island of the level");
            assertTrue(ForeignEntityEffects.isForeign(pig(home, 8 * 40)), "no island: Main may tick it");
            assertTrue(ForeignEntityEffects.isForeign(pig(other, 3)), "the same cell in another dimension");
            assertTrue(ForeignEntityEffects.eitherForeign(pig(home, 3), pig(other, 3)), "a ride changes both");
            assertFalse(ForeignEntityEffects.eitherForeign(pig(home, 3), null));

            boolean[] ran = new boolean[1];
            assertTrue(ForeignEntityEffects.apply(pig(home, 3), "test", () -> ran[0] = true));
            assertTrue(ran[0], "vanilla's place in the tick and its result");
            ran[0] = false;
            Throwable refused = null;
            try {
                ForeignEntityEffects.apply(pig(home, 8 * 20 + 3), "test", () -> ran[0] = true);
            } catch (IllegalStateException noPool) {
                refused = noPool;
            }
            assertFalse(ran[0], "never on this worker");
            assertEquals("main-only task rejected: no live worker pool", refused == null ? null : refused.getMessage(),
                    "a helper that cannot park hands the effect to Main");
        });
    }

    @Test
    void theLockstepPassKeepsVanillasCall() throws Exception {
        onWorkerOfHome(false, (home, other) -> {
            assertFalse(ForeignEntityEffects.isForeign(pig(home, 8 * 20 + 3)));
            assertFalse(ForeignEntityEffects.isForeign(pig(other, 3)));
        });
    }

    /** A machine of a mod acts with a fake player, which no level has published, wherever the mod has put it. */
    @Test
    void theFakePlayerOfAMachineIsNoForeignEntity() throws Exception {
        MinecraftServer server = (MinecraftServer) unsafe().allocateInstance(TestDedicatedServer.class);
        PlayerList list = (PlayerList) unsafe().allocateInstance(DedicatedPlayerList.class);
        Map<UUID, ServerPlayer> online = new HashMap<>();
        set(PlayerList.class, list, "playersByUUID", online);
        set(MinecraftServer.class, server, "playerList", list);
        Object previous = field(ParallelProcessor.class, "server").get(null);
        set(ParallelProcessor.class, null, "server", server);
        try {
            onWorkerOfHome(true, (home, other) -> {
                UUID id = UUID.randomUUID();
                ServerPlayer player = (ServerPlayer) unsafe().allocateInstance(UnpublishedPlayer.class);
                set(Entity.class, player, "level", home);
                set(Entity.class, player, "chunkPosition", new ChunkPos(8 * 20 + 3, 0));
                set(Entity.class, player, "uuid", id);
                assertFalse(ForeignEntityEffects.isForeign(player));
                online.put(id, player);
                assertTrue(ForeignEntityEffects.isForeign(player), "a real player between two levels is Main's");
            });
        } finally {
            set(ParallelProcessor.class, null, "server", previous);
        }
    }

    private static final class UnpublishedPlayer extends ServerPlayer implements EntityLevelCallbackAccessor {
        private UnpublishedPlayer() { super(null, null, null, null); }
        @Override public EntityInLevelCallback fabrolia$getLevelCallback() { return EntityInLevelCallback.NULL; }
    }

    /** {@link IslandMainCallTest} runs the park itself. */
    @Test
    void everyWayToChangeAnotherIslandsEntityAsksForMain() throws Exception {
        String apply = section(TestSources.fabroliaSource("common/regions/ForeignEntityEffects.java"),
                "public static boolean apply(", "public static boolean isForeign(");
        assertTrue(apply.contains("IslandMainCall.call(label, effect::getAsBoolean, () -> false)"));

        String mixins = TestSources.resourceOrThrow("fabrolia.common.mixins.json");
        assertTrue(mixins.contains("\"entity.EnchantmentMixin\""));
        assertTrue(TestSources.fabroliaSource("common/mixin/entity/EnchantmentMixin.java")
                .contains("ForeignEntityEffects.apply(target,"));
        String player = TestSources.fabroliaSource("common/mixin/server/ServerPlayerMixin.java");
        String living = TestSources.fabroliaSource("common/mixin/entity/LivingEntityMixin.java");
        assertTrue(section(player, "private boolean fabrolia$damageFromAnotherIsland(", "\n    }\n")
                        .contains("ForeignEntityEffects.apply("),
                "a mod's answer to a hit reaches the same shooter without an enchantment");
        assertForeignRoute(living, "boolean fabrolia$damageFromAnotherIsland(");
        assertForeignRoute(living, "void fabrolia$equipFromAnotherIsland(");
        for (String wrap : List.of("boolean fabrolia$gameModeFromAnotherIsland(", "ServerPlayer fabrolia$teleportPlayer(",
                "void fabrolia$publishNetherCameraLink(", "boolean fabrolia$publishMountedCamera(",
                "OptionalInt fabrolia$openMenuWhereItsBlockIsHeld(", "void fabrolia$closeMenuFromAnotherIsland(",
                "void fabrolia$experienceFromAnotherIsland(", "int fabrolia$recipesFromAnotherIsland(")) {
            assertForeignRoute(player, wrap);
        }
        String entity = TestSources.fabroliaSource("common/mixin/entity/EntityMixin.java");
        for (String wrap : List.of("Entity fabrolia$teleportOnMain(", "void fabrolia$moveOnMain(",
                "void setRemoved(", "boolean startRiding(")) {
            assertForeignRoute(entity, wrap);
        }
    }

    /** Two threads that change the count of one stack lose an item or make one too many. */
    @Test
    void everyChangeOfAPlayersItemsAsksForMain() throws Exception {
        String inventory = TestSources.fabroliaSource("common/mixin/entity/InventoryMixin.java");
        assertTrue(TestSources.resourceOrThrow("fabrolia.common.mixins.json").contains("\"entity.InventoryMixin\""));
        // DistantItemsTest runs the two ways themselves.
        for (String wrap : inventory.split("@WrapMethod\\(", -1)) {
            if (wrap.startsWith("method")) {
                assertTrue(wrap.contains("DistantItems.change") && wrap.contains("(this.player,"), wrap);
            }
        }
        for (String slot : List.of("setItem(I", "setSelectedItem(", "removeItem(II", "removeItemNoUpdate(")) {
            assertTrue(section(inventory, "@WrapMethod(method = \"" + slot, "\n    }\n").contains("DistantItems.changeSlot("), slot);
        }
        // The changes that code of other mods makes on Main are the same ones.
        String onMain = TestSources.fabroliaSource("common/mixin/modwork/InventoryMixin.java");
        var methods = java.util.regex.Pattern.compile("\"([a-zA-Z]+\\([^\"]*?\\)[^\"]+)\"").matcher(onMain);
        int found = 0;
        while (methods.find()) {
            found++;
            assertTrue(inventory.replace("\"\n            + \"", "").contains(methods.group(1)), methods.group(1));
        }
        assertEquals(11, found);
    }

    /** {@code setPos} has no hook of its own, because it runs for every move of every entity. */
    @Test
    void twoIslandsCannotChangeTheSectionOfOneEntityAtOnce() throws Exception {
        String move = section(TestSources.fabroliaSource("common/mixin/server/PersistentEntitySectionManagerCallbackMixin.java"),
                "private void fabrolia$onMove(", "long sectionKey = this.currentSectionKey;");
        assertTrue(move.contains("} else if (SectionPos.asLong(this.entity.blockPosition()) == this.currentSectionKey) {\n"
                + "            original.call();\n        } else {"), "a move inside the section takes no lock");
        assertTrue(move.contains("synchronized (FabroliaLocks.entityLock(this)) {\n                original.call();"));
        // The other thread can write its position between that check and vanilla's own.
        String mixin = TestSources.fabroliaSource("common/mixin/server/PersistentEntitySectionManagerCallbackMixin.java");
        assertTrue(mixin.contains("opcode = Opcodes.GETFIELD, ordinal = 0,"));
        assertTrue(mixin.contains("|| Thread.holdsLock(FabroliaLocks.entityLock(this)) ? key : section;"));
        int compares = -1;
        for (var insn : TestAsm.method(TestAsm.readClass("net/minecraft/world/level/entity/PersistentEntitySectionManager$Callback"),
                "onMove", "()V").instructions) {
            if (compares < 0 && insn instanceof FieldInsnNode field && field.name.equals("currentSectionKey")) {
                compares = field.getNext().getOpcode();
            }
        }
        assertEquals(Opcodes.LCMP, compares, "vanilla's first look at the key decides about the move");
    }

    private static void assertForeignRoute(String source, String wrap) {
        String body = section(source, wrap, "\n    }\n");
        assertTrue((body.contains("oreign(") || body.contains("isOutOfReach(")) && body.contains("IslandMainCall."), wrap);
    }

    interface Body {
        void run(ServerLevel home, ServerLevel other) throws Exception;
    }

    @SuppressWarnings("unchecked")
    static void onWorkerOfHome(boolean asyncLive, Body body) throws Exception {
        TickDomainsProductionPathTest.bootstrapMinecraft();
        ServerLevel home = TickDomainsProductionPathTest.TestLevel.alloc();
        ServerLevel other = TickDomainsProductionPathTest.TestLevel.alloc();
        RegionizedServer runtime = new RegionizedServer(home, new RegionGrid(3));
        RegionizedServer otherRuntime = new RegionizedServer(other, new RegionGrid(3));
        IslandRegistry.PIsland own = island(home, 1L);
        Long2ObjectOpenHashMap<EpochDomain> cells = new Long2ObjectOpenHashMap<>();
        cells.put(runtime.regionizer().grid.keyFor(0, 0), own.domain);
        cells.put(runtime.regionizer().grid.keyFor(8 * 20, 0), island(home, 2L).domain);
        set(RegionizedServer.class, runtime, "cellDomainSnapshot", cells);
        Long2ObjectOpenHashMap<EpochDomain> otherCells = new Long2ObjectOpenHashMap<>();
        otherCells.put(runtime.regionizer().grid.keyFor(0, 0), island(other, 1L).domain);
        set(RegionizedServer.class, otherRuntime, "cellDomainSnapshot", otherCells);

        Map<ServerLevel, RegionizedServer> levels =
                (Map<ServerLevel, RegionizedServer>) field(RegionScheduler.class, "PER_LEVEL").get(null);
        boolean live = field(RegionScheduler.class, "asyncLive").getBoolean(null);
        boolean active = field(RegionScheduler.class, "active").getBoolean(null);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        try {
            levels.put(home, runtime);
            levels.put(other, otherRuntime);
            field(RegionScheduler.class, "active").setBoolean(null, true);
            field(RegionScheduler.class, "asyncLive").setBoolean(null, asyncLive);
            RegionWorkerThread worker = new RegionWorkerThread(() -> {
                try {
                    body.run(home, other);
                } catch (Throwable thrown) {
                    failure.set(thrown);
                }
            }, "foreign-effect-test-worker");
            worker.currentDomain = own.domain;
            worker.start();
            worker.join(10_000);
            assertFalse(worker.isAlive());
        } finally {
            levels.remove(home);
            levels.remove(other);
            field(RegionScheduler.class, "asyncLive").setBoolean(null, live);
            field(RegionScheduler.class, "active").setBoolean(null, active);
        }
        assertNull(failure.get(), () -> String.valueOf(failure.get()));
    }

    private static IslandRegistry.PIsland island(ServerLevel level, long id) {
        IslandRegistry.PIsland island = new IslandRegistry.PIsland(id, 100L);
        island.level = level;
        return island;
    }

    private static Entity pig(ServerLevel level, int chunkX) throws Exception {
        Entity pig = (Entity) unsafe().allocateInstance(Pig.class);
        set(Entity.class, pig, "level", level);
        set(Entity.class, pig, "chunkPosition", new ChunkPos(chunkX, 0));
        return pig;
    }
}
