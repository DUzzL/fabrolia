package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.testsupport.TestSources;
import example.foreignmod.ForeignMod;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.protocol.common.custom.DiscardedPayload;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityEquipment;
import net.minecraft.world.entity.animal.pig.Pig;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.AABB;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import static com.axalotl.fabrolia.common.testsupport.TestSources.section;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.allocate;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.field;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.set;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@link ForeignMainWork}: which islands the code of other mods takes while Main runs it. */
@Isolated
final class ForeignMainWorkTest {

    private static final BlockPos NEAR = new BlockPos(5, 64, 5);
    private static final BlockPos FAR = new BlockPos(20 * 128 + 5, 64, 5);
    /** No island owns this cell. */
    private static final BlockPos NOBODY = new BlockPos(40 * 128 + 5, 64, 5);

    @BeforeAll
    static void bootstrapMinecraft() throws Exception {
        TickDomainsProductionPathTest.bootstrapMinecraft();
    }

    @Test
    void codeThatOnlyReadsRunsBesideTheIslands() throws Exception {
        onMain(f -> {
            f.window("reader", () -> {
                f.readsAround(NEAR);
                ForeignMainWork.readsBlockEntity(f.level, NEAR);
                ForeignMainWork.readsItems(f.player(NEAR));
                assertFalse(f.held(NEAR));
            });
            assertFalse(ForeignMainWork.known().contains("reader"));
        });
    }

    @Test
    void theFirstBlockWriteWaitsForItsIsland() throws Exception {
        onMain(f -> {
            Unit unit = f.unit(NEAR, 60);
            f.window("first block", () -> {
                assertFalse(unit.ended());
                ForeignMainWork.changesBlock(f.level, NEAR);
                assertTrue(unit.ended(), "two threads must never write one chunk section");
                assertTrue(f.held(NEAR), "held to the end of the window");
                ForeignMainWork.changesBlock(f.level, NOBODY);
                assertFalse(f.held(FAR));
            });
            assertFalse(f.held(NEAR));
            assertTrue(ForeignMainWork.known().contains("first block"));
        });
    }

    @Test
    void theFirstChangeOfAnEntityTakesOnlyAFreeIsland() throws Exception {
        onMain(f -> {
            Unit unit = f.unit(NEAR, 5_000);
            f.window("first entity", () -> {
                ForeignMainWork.changes(f.pig(NEAR));
                assertFalse(unit.ended(), "the look is over, waiting cannot save it");
                assertFalse(f.held(NEAR));
                ForeignMainWork.changes(f.pig(FAR));
                assertTrue(f.held(FAR));
            });
            assertFalse(f.held(FAR));
            unit.end();
        });
    }

    /** A transfer that fails restores the stack it saw. After a wait the island has long worked with the other one. */
    @Test
    void takingTheVeryFirstChangeBackDoesNotWait() throws Exception {
        onMain(f -> {
            Entity cart = f.pig(NEAR);
            Unit unit = f.unit(NEAR, 5_000);
            f.window("tries a cart", () -> {
                ForeignMainWork.changes(cart);
                ForeignMainWork.readsLoad(cart);
                ForeignMainWork.changes(cart);
                assertFalse(unit.ended());
            });
            f.window("tries a chest", () -> {
                BlockPos.MutableBlockPos chest = NEAR.mutable();
                ForeignMainWork.changesBlockEntity(f.level, chest);
                chest.move(1, 0, 0);
                ForeignMainWork.readsBlockEntity(f.level, NEAR);
                ForeignMainWork.changesBlockEntity(f.level, NEAR);
                assertFalse(unit.ended());
            });
            unit.end();
            Unit second = f.unit(NEAR, 60);
            f.window("tries two carts", () -> {
                ForeignMainWork.changes(cart);
                assertFalse(second.ended());
                ForeignMainWork.readsLoad(f.pig(NEAR));
                assertTrue(second.ended(), "the next look waits: from now on nothing happens between look and change");
                assertTrue(f.held(NEAR));
            });
            Unit third = f.unit(NEAR, 60);
            f.window("tries a cart", () -> {
                ForeignMainWork.changes(cart);
                assertTrue(third.ended(), "known code waits");
            });
        });
    }

    @Test
    void aChestAtTheSamePositionInAnotherLevelIsNotTheFirstUnownedChest() throws Exception {
        onMain(overworld -> {
            try (Fixture end = new Fixture()) {
                Unit busy = overworld.unit(NEAR, 5_000);
                var owner = end.island(NEAR);
                assertTrue(owner.tryClaimAutonomousWork());
                var finished = new CompletableFuture<Void>();
                var release = CompletableFuture.runAsync(() -> {
                    long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                    while (!owner.claimInterestAnnounced() && !finished.isDone() && System.nanoTime() < until) {
                        LockSupport.parkNanos(20_000);
                    }
                    owner.unitClaim.set(false);
                });
                try {
                    overworld.window("linked chests", () -> {
                        ForeignMainWork.changesBlockEntity(overworld.level, NEAR);
                        assertFalse(overworld.held(NEAR));
                        ForeignMainWork.readsBlockEntity(end.level, NEAR);
                        assertTrue(end.held(NEAR), "read must wait for the other chest");
                    });
                    assertFalse(end.held(NEAR));
                } finally {
                    finished.complete(null);
                    busy.end();
                    release.get(5, TimeUnit.SECONDS);
                }
            }
        });
    }

    @Test
    void knownCodeWaitsForTheIslandOfWhatItLooksAt() throws Exception {
        onMain(f -> {
            f.window("magnet", () -> ForeignMainWork.changes(f.pig(FAR)));
            Unit unit = f.unit(NEAR, 60);
            f.window("magnet", () -> {
                assertFalse(unit.ended());
                f.readsAround(NEAR);
                assertTrue(unit.ended());
                assertTrue(f.held(NEAR), "nothing happens between the look and the change");
            });
            f.window("magnet", () -> {
                ForeignMainWork.readsBlockEntity(f.level, NEAR);
                assertTrue(f.held(NEAR));
            });
            f.window("magnet", () -> {
                ForeignMainWork.readsItems(f.player(NEAR));
                assertTrue(f.held(NEAR));
            });
            f.window("magnet", () -> {
                ForeignMainWork.readsEntities(f.level, new AABB(-9_000, 0, -9_000, 9_000, 100, 9_000));
                assertFalse(f.held(NEAR), "a look at half the world stops no island");
            });
        });
    }

    @Test
    void codeOfEveryTickStartsWithTheIslandsOfItsLastPlaces() throws Exception {
        onMain(f -> {
            f.window("miner", () -> ForeignMainWork.changesBlock(f.level, NEAR));
            for (int run = 0; run < ForeignMainWork.KEEP_RUNS; run++) {
                f.window("miner", () -> assertTrue(f.held(NEAR)));
            }
            f.window("miner", () -> assertFalse(f.held(NEAR), "it has stopped working there"));
        });
    }

    @Test
    void aLevelThatIsGoneHasNoPlaces() throws Exception {
        onMain(f -> {
            f.window("dungeon", () -> ForeignMainWork.changesBlock(f.level, NEAR));
            ForeignMainWork.forget(TickDomainsProductionPathTest.TestLevel.alloc());
            f.window("dungeon", () -> assertTrue(f.held(NEAR)));
            ForeignMainWork.forget(f.level);
            f.window("dungeon", () -> assertFalse(f.held(NEAR)));
        });
        assertTrue(TestSources.fabroliaSource("common/regions/RegionScheduler.java").contains("ForeignMainWork.forget(level);"));
    }

    @Test
    void theTickOfAnotherLevelNeedsNoIslandOfThisOne() throws Exception {
        onMain(f -> {
            f.window("level listener", () -> ForeignMainWork.changesBlock(f.level, NEAR));
            ServerLevel other = TickDomainsProductionPathTest.TestLevel.alloc();
            ForeignMainWork.runEvent("level listener", other, () -> assertFalse(f.held(NEAR)));
            ForeignMainWork.runEvent("level listener", f.level, () -> assertTrue(f.held(NEAR)));
        });
    }

    @Test
    void aWindowInsideAnotherKeepsTheOuterOnesIslands() throws Exception {
        onMain(f -> f.window("outer", () -> {
            ForeignMainWork.changesBlock(f.level, NEAR);
            f.window("inner", () -> {
                ForeignMainWork.changesBlock(f.level, NEAR);
                ForeignMainWork.changesBlock(f.level, FAR);
                assertTrue(f.held(FAR));
            });
            assertFalse(f.held(FAR));
            assertTrue(f.held(NEAR));
        }));
    }

    @Test
    void whatMainDoesWhileTheCodeWaitsIsNotItsWork() throws Exception {
        onMain(f -> {
            f.window("waits for a chunk", () -> {
                Object wait = ForeignMainWork.enterWait();
                ForeignMainWork.changesBlock(f.level, NEAR);
                assertFalse(f.held(NEAR));
                Object task = ForeignMainWork.enterTask(new ForeignMod.Task(() -> { }));
                ForeignMainWork.changesBlock(f.level, FAR);
                assertTrue(f.held(FAR), "a task that runs meanwhile has its own window");
                ForeignMainWork.exit(task);
                assertFalse(f.held(FAR));
                ForeignMainWork.exit(wait);
                ForeignMainWork.exit(wait);
                assertNull(ForeignMainWork.enterTask(() -> { }), "a lambda of Fabrolia");
            });
            assertFalse(ForeignMainWork.known().contains("waits for a chunk"));
            assertNull(ForeignMainWork.enterWait(), "nobody waits");
        });
    }

    @Test
    void aTaskThatRunsAtOnceBelongsToItsCaller() throws Exception {
        onMain(f -> f.window("runs its task at once", () ->
                assertNull(ForeignMainWork.enterTask(new ForeignMod.Task(() -> { })))));
    }

    @Test
    void theCodesExceptionComesOutAndEndsTheWindow() throws Exception {
        onMain(f -> {
            IllegalArgumentException thrown = ForeignMod.exception("the mod's own");
            assertSame(thrown, assertThrows(IllegalArgumentException.class, () -> f.window("throws", () -> {
                ForeignMainWork.changesBlock(f.level, NEAR);
                throw thrown;
            })));
            assertFalse(f.held(NEAR));
            assertFalse(ForeignMainWork.open());
            assertEquals(0, thrown.getSuppressed().length);
        });
    }

    /** The calls that {@link com.axalotl.fabrolia.common.compat.ForeignTickHandlers} puts around a mixin handler. */
    @Test
    void aMixinHandlerHasItsOwnWindow() throws Exception {
        onMain(f -> {
            Object window = ForeignMainWork.enter(f.level, "foreign.Mixin.handler");
            ForeignMainWork.changesBlock(f.level, NEAR);
            ForeignMainWork.exit(window);
            assertFalse(f.held(NEAR));

            window = ForeignMainWork.enter(f.level, "foreign.Mixin.handler");
            assertTrue(f.held(NEAR), "it is known");
            IllegalArgumentException thrown = ForeignMod.exception("the mod's own");
            Object open = window;
            assertSame(thrown, assertThrows(IllegalArgumentException.class, () -> ForeignMainWork.exitAfter(thrown, open)));
            assertFalse(f.held(NEAR));
        });
        IllegalArgumentException thrown = ForeignMod.exception("without a window");
        assertSame(thrown, assertThrows(IllegalArgumentException.class, () -> ForeignMainWork.exitAfter(thrown, null)));
    }

    @Test
    void theSenderOfAPacketIsAtRest() throws Exception {
        onMain(f -> {
            ServerPlayer sender = f.player(NEAR);
            Entity pig = f.pig(NEAR);
            ForeignMod.Packet packet = new ForeignMod.Packet("zoo:sort");
            ForeignMainWork.runPacket(packet, sender, () -> {
                ForeignMainWork.changes(sender);
                assertFalse(f.held(NEAR));
                assertFalse(ForeignMainWork.known().contains("packet zoo:sort"));
                ForeignMainWork.changes(pig);
                assertTrue(f.held(NEAR));
            });
            assertTrue(ForeignMainWork.known().contains("packet zoo:sort"));
            ForeignMainWork.runPacket(new DiscardedPayload(Identifier.parse("zoo:unknown")), sender,
                    () -> assertFalse(ForeignMainWork.open()));
        });
    }

    @Test
    void aStackBelongsToThePlayerWhoseItemsWereRead() throws Exception {
        onMain(f -> {
            ServerPlayer player = f.player(NEAR);
            ItemStack stack = torches();
            player.getInventory().setItem(3, stack);
            f.window("shrinks a stack", () -> {
                ForeignMainWork.changesStack(stack);
                assertFalse(f.held(NEAR), "nobody's items were read");
                ForeignMainWork.readsItems(player);
                ForeignMainWork.changesStack(torches());
                assertFalse(f.held(NEAR), "another stack");
                ForeignMainWork.changesStack(stack);
                assertTrue(f.held(NEAR));
            });
        });
    }

    @Test
    void aLevelSaveInTheWindowLeavesItsIslandHeld() throws Exception {
        onMain(f -> f.window("saves", () -> {
            ForeignMainWork.changesBlock(f.level, NEAR);
            assertTrue(f.runtime.quiesceAllIslands());
            assertTrue(f.runtime.currentThreadHoldsAllClaims());
            assertTrue(f.island(FAR).unitClaim.get());
            f.runtime.releaseAllIslands();
            assertFalse(f.island(FAR).unitClaim.get());
            assertTrue(f.held(NEAR));
        }));
    }

    /** A command of the code changes the world where every island stands still. */
    @Test
    void aFenceTeachesNothing() throws Exception {
        onMain(f -> {
            f.window("runs a command", () -> {
                assertTrue(IslandCommands.quiesceAllExcept(null));
                ForeignMainWork.changesBlock(f.level, NEAR);
                IslandCommands.releaseAllExcept();
                assertFalse(f.held(NEAR));
            });
            assertFalse(ForeignMainWork.known().contains("runs a command"));
            assertTrue(IslandCommands.quiesceAllExcept(null));
            f.window("under a fence", () -> assertFalse(ForeignMainWork.open()));
            IslandCommands.releaseAllExcept();
        });
    }

    @Test
    void codeWhoseLockAnIslandNeedsNeverWaitsAgain() throws Exception {
        onMain(f -> {
            Object lock = new Object();
            CountDownLatch claimed = new CountDownLatch(1);
            IslandRegistry.PIsland near = f.island(NEAR);
            Thread unit = new Thread(() -> {
                assertTrue(near.unitClaim.compareAndSet(false, true));
                claimed.countDown();
                synchronized (lock) {
                    near.unitClaim.set(false);
                }
            }, "Fabrolia-Region-Worker-ForeignMainWorkTest");
            synchronized (lock) {
                unit.start();
                assertTrue(claimed.await(5, TimeUnit.SECONDS));
                f.window("synchronized storage", () -> {
                    ForeignMainWork.changesBlock(f.level, NEAR);
                    assertFalse(f.held(NEAR), "the island cannot end before the lock is free");
                });
            }
            unit.join(5_000);
            assertFalse(near.claimInterestAnnounced());
            assertTrue(ForeignMainWork.known().contains("synchronized storage (never waits: lock circle)"));
            f.window("synchronized storage", () -> {
                ForeignMainWork.changesBlock(f.level, NEAR);
                assertTrue(f.held(NEAR), "a free island costs no wait");
            });
        });
    }

    @Test
    void otherThreadsAndStoppedIslandsHaveNoWindow() throws Exception {
        onMain(f -> f.window("not this thread", () -> {
            Thread worker = new Thread(() -> {
                ForeignMainWork.changesBlock(f.level, NEAR);
                assertNull(ForeignMainWork.enterTask(new ForeignMod.Task(() -> { })));
                assertNull(ForeignMainWork.enterWait());
            });
            worker.start();
            worker.join(5_000);
            assertFalse(f.held(NEAR));
        }));
        ForeignMainWork.runEvent("islands off", null, () -> assertFalse(ForeignMainWork.open()));
    }

    /**
     * A pipe that runs at the end of the server tick and keeps its chest: it tries a move, puts the old stacks back
     * and never tells the level. A hopper of the island that took an item in between had it, and the chest too.
     */
    @Test
    void aMoveThatIsOnlyTriedOutTakesTheIslandOfTheChest() throws Exception {
        onMain(f -> {
            var chest = new net.minecraft.world.level.block.entity.ChestBlockEntity(NEAR,
                    net.minecraft.world.level.block.Blocks.CHEST.defaultBlockState());
            chest.setLevel(f.level);
            f.window("looks only", () -> {
                chest.getItem(0);
                assertFalse(f.held(NEAR));
            });
            assertFalse(ForeignMainWork.known().contains("looks only"));
            f.window("pipe", () -> containerHook("fabrolia$modChangesContainer", chest));
            assertTrue(ForeignMainWork.known().contains("pipe"));
            Unit unit = f.unit(NEAR, 60);
            f.window("pipe", () -> {
                containerHook("fabrolia$modLooksIntoContainer", chest);
                assertTrue(unit.ended() && f.held(NEAR), "from the look on, the chest is the pipe's");
            });
        });
        // Every vanilla container whose method does not go through this class's has a hook of its own.
        assertEquals(java.util.Set.of("AbstractFurnaceBlockEntity", "HopperBlockEntity"), containersWithTheirOwn("setItem"));
        assertEquals(java.util.Set.of("CrafterBlockEntity"), containersWithTheirOwn("getItem"));
        assertEquals(java.util.Set.of("HopperBlockEntity"), containersWithTheirOwn("removeItem"));
        assertEquals(java.util.Set.of(), containersWithTheirOwn("removeItemNoUpdate"));
        assertTrue(TestSources.fabroliaSource("common/mixin/modwork/CrafterBlockEntityReadMixin.java")
                .contains("ForeignMainWork.readsBlockEntity(this.level, this.worldPosition)"));
        assertTrue(TestSources.fabroliaSource("common/mixin/modwork/HopperBlockEntityTakeMixin.java")
                .contains("ForeignMainWork.changesBlockEntity(this.level, this.worldPosition)"));
    }

    /** Containers that are not of the base class of chests, hoppers and furnaces. */
    @Test
    void potsJukeboxesAndShelvesHaveHooksToo() throws Exception {
        java.util.Set<String> others = new java.util.TreeSet<>();
        Class<?> base = net.minecraft.world.level.block.entity.BaseContainerBlockEntity.class;
        try (var vanilla = new java.util.jar.JarFile(java.nio.file.Path.of(
                base.getProtectionDomain().getCodeSource().getLocation().toURI()).toFile())) {
            for (String name : vanilla.stream().map(java.util.jar.JarEntry::getName).toList()) {
                if (!name.startsWith("net/minecraft/world/level/block/entity/") || !name.endsWith(".class")) continue;
                Class<?> type = Class.forName(name.replace('/', '.').substring(0, name.length() - 6), false,
                        base.getClassLoader());
                if (net.minecraft.world.level.block.entity.BlockEntity.class.isAssignableFrom(type)
                        && net.minecraft.world.Container.class.isAssignableFrom(type) && !base.isAssignableFrom(type)) {
                    others.add(type.getSimpleName());
                }
            }
        }
        assertEquals(java.util.Set.of("ChiseledBookShelfBlockEntity", "DecoratedPotBlockEntity", "JukeboxBlockEntity",
                "ShelfBlockEntity"), others);
        String single = TestSources.fabroliaSource("common/mixin/modwork/SingleItemContainerMixin.java");
        assertTrue(single.contains("@Mixin(value = {DecoratedPotBlockEntity.class, JukeboxBlockEntity.class}, priority = 900)"));
        assertTrue(section(single, "method = \"getTheItem()", "\n    }\n").contains("ForeignMainWork.readsBlockEntity("));
        for (String write : new String[]{"splitTheItem(I)", "setTheItem("}) {
            assertTrue(section(single, "method = \"" + write, "\n    }\n").contains("ForeignMainWork.changesBlockEntity("), write);
        }
        String shelves = TestSources.fabroliaSource("common/mixin/modwork/ShelfContainerMixin.java");
        assertTrue(shelves.contains("@Mixin({ChiseledBookShelfBlockEntity.class, ShelfBlockEntity.class})"));
        assertTrue(section(shelves, "method = \"getItems()", "\n    }\n").contains("ForeignMainWork.readsBlockEntity("));
        String list = TestSources.fabroliaSource("common/mixin/modwork/ListBackedContainerMixin.java");
        for (String write : new String[]{"removeItem(II)", "removeItemNoUpdate(I)", "setItemNoUpdate(I", "clearContent()"}) {
            assertTrue(list.contains("\"" + write), write);
        }
        String books = TestSources.fabroliaSource("common/mixin/modwork/BookShelfContainerMixin.java");
        assertTrue(books.contains("\"removeItem(II)") && books.contains("\"setItem(I") && books.contains("require = 2"));
        String vehicles = TestSources.fabroliaSource("common/mixin/modwork/ContainerVehicleMixin.java");
        assertTrue(section(vehicles, "\"getChestVehicleItem(I)", "\n    }\n").contains("ForeignMainWork.readsLoad(vehicle)"));
        for (String write : new String[]{"removeChestVehicleItem(II)", "removeChestVehicleItemNoUpdate(I)",
                "setChestVehicleItem(I", "clearChestVehicleContent()"}) {
            assertTrue(section(vehicles, "\"" + write, "\n    }\n").contains("ForeignMainWork.changes(vehicle)"), write);
        }
    }

    /** Both loaders' item transfers write without a word to the level, and Fabric's ends vanilla's method early. */
    @Test
    void theHooksComeBeforeTheItemTransfersOfTheLoaders() throws Exception {
        for (String mixin : new String[]{"BookShelfContainer", "ContainerBlockEntity", "ContainerBlockEntityWrite",
                "ContainerVehicle", "ListBackedContainer", "SingleItemContainer"}) {
            assertTrue(TestSources.fabroliaSource("common/mixin/modwork/" + mixin + "Mixin.java")
                    .contains(", priority = 900)"), mixin);
        }
        String config = TestSources.repoSource("neoforge/src/main/resources/fabrolia.neoforge.mixins.json");
        String neoForge = "neoforge/src/main/java/com/axalotl/fabrolia/neoforge/mixin/modwork/";
        assertTrue(config.contains("\"modwork.ContainerTransactionMixin\"")
                && config.contains("\"modwork.EquipmentTransactionMixin\""));
        String containers = TestSources.repoSource(neoForge + "ContainerTransactionMixin.java");
        assertTrue(containers.contains("method = \"setItem(ILnet/minecraft/world/item/ItemStack;Z)V\"")
                && containers.contains("ForeignMainWork.changesBlockEntity(this.level, this.worldPosition)"));
        for (String type : new String[]{"AbstractFurnace", "BaseContainer", "ChiseledBookShelf", "Jukebox", "Shelf"}) {
            assertTrue(containers.contains(type + "BlockEntity.class"), type);
        }
        assertTrue(TestSources.repoSource(neoForge + "EquipmentTransactionMixin.java")
                .contains("ForeignMainWork.changes((LivingEntity) (Object) this)"));
    }

    private static java.util.Set<String> containersWithTheirOwn(String name) throws Exception {
        java.util.Set<String> own = new java.util.TreeSet<>();
        for (String type : new String[]{"AbstractFurnaceBlockEntity", "BarrelBlockEntity", "BrewingStandBlockEntity",
                "ChestBlockEntity", "CrafterBlockEntity", "DispenserBlockEntity", "HopperBlockEntity",
                "RandomizableContainerBlockEntity", "ShulkerBoxBlockEntity"}) {
            for (var method : com.axalotl.fabrolia.common.testsupport.TestAsm.readClass(
                    "net/minecraft/world/level/block/entity/" + type).methods) {
                if (!method.name.equals(name)) continue;
                boolean toSuper = java.util.stream.StreamSupport.stream(method.instructions.spliterator(), false)
                        .anyMatch(i -> i instanceof org.objectweb.asm.tree.MethodInsnNode call
                                && call.getOpcode() == org.objectweb.asm.Opcodes.INVOKESPECIAL && call.name.equals(name));
                if (!toSuper) own.add(type);
            }
        }
        return own;
    }

    /** Runs a hook as if it were merged into the chest. */
    private static void containerHook(String name, net.minecraft.world.level.block.entity.BlockEntity chest) throws Exception {
        String mixin = TestSources.fabroliaSource("common/mixin/modwork/ContainerBlockEntityMixin.java");
        String hook = section(mixin, "private int " + name + "(int slot) {", "return slot;");
        boolean look = hook.contains("ForeignMainWork.readsBlockEntity(this.level, this.worldPosition)");
        assertTrue(look || hook.contains("ForeignMainWork.changesBlockEntity(this.level, this.worldPosition)"), hook);
        if (look) ForeignMainWork.readsBlockEntity(chest.getLevel(), chest.getBlockPos());
        else ForeignMainWork.changesBlockEntity(chest.getLevel(), chest.getBlockPos());
    }

    /** The hooks only help where they run before vanilla looks, and outside Fabrolia's own locks. */
    @Test
    void everyHookComesFirst() throws Exception {
        String mixins = TestSources.resourceOrThrow("fabrolia.common.mixins.json");
        for (String mixin : new String[]{"BlockableEventLoop", "BookShelfContainer", "ContainerBlockEntity",
                "ContainerBlockEntityWrite", "ContainerVehicle", "CrafterBlockEntityRead", "Entity", "HopperBlockEntityTake", "Inventory",
                "ItemEntity", "ItemStack", "Level", "ListBackedContainer", "LivingEntity", "Player",
                "ServerPlayerGameMode", "ServerPlayer", "ShelfContainer", "SingleItemContainer"}) {
            assertTrue(mixins.contains("\"modwork." + mixin + "Mixin\""), mixin);
        }
        assertFirst("entity/EntityMixin", "private void setRemoved(", "ForeignMainWork.changes(self);");
        assertFirst("entity/ItemEntityMixin", "private boolean fabrolia$guardReservedDamage(", "ForeignMainWork.changes(");
        assertFirst("entity/ItemEntityMixin", "private void fabrolia$syncPlayerPickup(", "ForeignMainWork.changes(self);");
        assertFirst("entity/LivingEntityMixin", "private boolean fabrolia$damageFromAnotherIsland(", "ForeignMainWork.changes(this);");
        for (String effect : new String[]{"addEffect(", "removeEffect(", "removeAllEffects("}) {
            assertFirst("entity/LivingEntityMixin", "private boolean " + effect, "ForeignMainWork.changes(this);");
        }
        assertFirst("world/ServerLevelMixin", "ForeignMainWork.changesBlocksAround(", "ForeignMainWork.changesBlocksAround(");
        String detector = TestSources.fabroliaSource("common/regions/RegionAccessDetector.java");
        assertTrue(section(detector, "if (!(t instanceof RegionWorkerThread w)) {", "return false;")
                .contains("ForeignMainWork.changesBlock(level, pos);"), "every block write asks the detector");
        assertTrue(TestSources.fabroliaSource("common/regions/RegionScheduler.java").contains("ForeignMainWork.clear();"),
                "places name levels of the stopped server");
        assertTrue(TestSources.fabroliaSource("common/mixin/server/PlayerInteractionOwnerMixin.java")
                .contains("ForeignMainWork.runPacket(payload, this.player, handler)"));
    }

    private static void assertFirst(String mixin, String method, String hook) throws Exception {
        String source = TestSources.fabroliaSource("common/mixin/" + mixin + ".java");
        String body = section(source, method, "\n    }\n");
        int at = body.indexOf(hook);
        assertTrue(at >= 0, mixin + " " + method);
        int lock = body.indexOf("synchronized (");
        assertTrue(lock < 0 || at < lock, mixin + " " + method);
    }

    // ---- Fixture ----

    private interface Body {
        void run(Fixture f) throws Exception;
    }

    private interface Code {
        void run() throws Exception;
    }

    private static void onMain(Body body) throws Exception {
        try (Fixture f = new Fixture()) {
            body.run(f);
            assertFalse(ForeignMainWork.open());
            assertFalse(f.island(NEAR).unitClaim.get());
            assertFalse(f.island(FAR).unitClaim.get());
        }
    }

    /** The test thread is Main of a running server with two islands. */
    private static final class Fixture implements AutoCloseable {
        private static final RegionGrid GRID = new RegionGrid(RegionGrid.DEFAULT_SHIFT);
        private final Object previousGrid = field(RegionScheduler.class, "grid").get(null);
        private final boolean previousLive = field(RegionScheduler.class, "asyncLive").getBoolean(null);
        private final RegionPreparationRoutedCommandTest.Fixture server =
                new RegionPreparationRoutedCommandTest.Fixture(ServerLevel.class, 1, new long[]{cell(FAR)});
        final ServerLevel level = server.level;
        final RegionizedServer runtime = server.runtime;

        Fixture() throws Exception {
            Long2ObjectOpenHashMap<EpochDomain> cells = new Long2ObjectOpenHashMap<>();
            cells.put(cell(NEAR), server.island.domain);
            cells.put(cell(FAR), server.extra.getFirst().domain);
            set(RegionizedServer.class, runtime, "cellDomainSnapshot", cells);
            set(RegionizedServer.class, runtime, "quiescedIslands", new java.util.ArrayList<>());
            set(RegionScheduler.class, null, "grid", GRID);
            set(RegionScheduler.class, null, "asyncLive", true);
            server.pool.start();
        }

        /** Like a listener that runs every tick. */
        void window(String name, Code code) {
            ForeignMainWork.runEvent(name, null, () -> {
                try {
                    code.run();
                } catch (RuntimeException | Error thrown) {
                    throw thrown;
                } catch (Exception checked) {
                    throw new AssertionError(checked);
                }
            });
        }

        IslandRegistry.PIsland island(BlockPos pos) {
            return pos == NEAR ? server.island : server.extra.getFirst();
        }

        boolean held(BlockPos pos) {
            boolean held = IslandCommands.mainHolds(island(pos));
            assertEquals(held, island(pos).unitClaim.get() && island(pos).claimHolder == Thread.currentThread());
            return held;
        }

        /** A tick of the island that lasts {@code millis}. */
        Unit unit(BlockPos pos, long millis) {
            assertTrue(island(pos).unitClaim.compareAndSet(false, true));
            Unit unit = new Unit(island(pos), millis);
            unit.thread.start();
            return unit;
        }

        void readsAround(BlockPos pos) {
            ForeignMainWork.readsEntities(level, new AABB(pos).inflate(8));
        }

        Entity pig(BlockPos pos) throws Exception {
            TestPig pig = allocate(TestPig.class);
            set(Entity.class, pig, "level", level);
            pig.key = cell(pos);
            return pig;
        }

        ServerPlayer player(BlockPos pos) throws Exception {
            TestPlayer player = allocate(TestPlayer.class);
            player.localLevel = level;
            player.key = cell(pos);
            set(Player.class, player, "inventory", new Inventory(player, new EntityEquipment()));
            return player;
        }

        static long cell(BlockPos pos) {
            return GRID.keyFor(pos.getX() >> 4, pos.getZ() >> 4);
        }

        @Override
        public void close() throws Exception {
            ForeignMainWork.clear();
            set(RegionScheduler.class, null, "asyncLive", previousLive);
            set(RegionScheduler.class, null, "grid", previousGrid);
            server.close();
        }
    }

    private static ItemStack torches() {
        return new ItemStack(new Holder.Direct<>(Items.TORCH,
                DataComponentMap.builder().set(DataComponents.MAX_STACK_SIZE, 64).build()), 5);
    }

    private static final class Unit {
        private final CountDownLatch over = new CountDownLatch(1);
        private final Thread thread;
        private volatile boolean ended;

        private Unit(IslandRegistry.PIsland island, long millis) {
            thread = new Thread(() -> {
                try {
                    over.await(millis, TimeUnit.MILLISECONDS);
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                }
                ended = true;
                island.unitClaim.set(false);
            }, "a running unit");
        }

        boolean ended() {
            return ended;
        }

        void end() throws InterruptedException {
            over.countDown();
            thread.join(5_000);
        }
    }

    private static final class TestPig extends Pig implements RegionKeyed {
        long key;
        private TestPig() { super(null, null); }
        @Override public long fabrolia$getRegionKey() { return key; }
        @Override public void fabrolia$setRegionKey(long key) { this.key = key; }
        @Override public boolean fabrolia$tryMarkRegionTick(long token) { throw new AssertionError("no tick"); }
        @Override public boolean fabrolia$carryRegionTickMark(long from, long to) { throw new AssertionError("no move"); }
    }

    private static final class TestPlayer extends ServerPlayer implements RegionKeyed {
        ServerLevel localLevel;
        long key;
        private TestPlayer() { super(null, null, null, null); }
        @Override public ServerLevel level() { return localLevel; }
        @Override public long fabrolia$getRegionKey() { return key; }
        @Override public void fabrolia$setRegionKey(long key) { this.key = key; }
        @Override public boolean fabrolia$tryMarkRegionTick(long token) { throw new AssertionError("no tick"); }
        @Override public boolean fabrolia$carryRegionTickMark(long from, long to) { throw new AssertionError("no move"); }
    }
}
