package com.axalotl.fabrolia.common.compat.mobs;

import net.minecraft.client.gui.screens.Screen;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.goal.Goal;
import net.minecraft.world.entity.monster.RangedAttackMob;
import net.minecraft.world.entity.player.Player;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.spongepowered.asm.mixin.Mixin;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static com.axalotl.fabrolia.common.compat.mobs.MobAnalysis.Kind.CLEAN;
import static com.axalotl.fabrolia.common.compat.mobs.MobAnalysisTest.writeJar;
import static org.junit.jupiter.api.Assertions.*;

/** A mob counts as clean only if nothing it reaches can change shared state, not if the change is unknown. */
class MobProofTest {
    abstract static class Base extends Mob {
        Base() { super(null, null); }
    }

    static final class State {
        static final State ONE = new State();
        static final Map<Integer, Integer> SEEN = new HashMap<>();
        static final Map<Integer, List<Integer>> GROUPS = new ConcurrentHashMap<>();
        static final List<int[]> BOXES = new ArrayList<>();
        static final CompoundTag TAG = new CompoundTag();
        static final Supplier<Map<Integer, Integer>> LATER = () -> SEEN;
        static final Optional<List<Integer>> MAYBE = Optional.of(new ArrayList<>());
        final Map<Integer, Integer> entries = new HashMap<>();
        static State get() { return ONE; }
        Map<Integer, Integer> entries() { return entries; }
        void enter(int id) { entries.put(id, id); }
        static void see(int id) { SEEN.put(id, id); }
        static void reset() { SEEN.clear(); }
    }

    static final class Shooter extends Base implements RangedAttackMob {
        @Override public void performRangedAttack(LivingEntity target, float power) { State.see(getId()); }
    }

    static final class Filter implements Predicate<Entity> {
        @Override public boolean test(Entity entity) { State.see(entity.getId()); return true; }
    }

    static final class Filtering extends Base {
        @Override public void tick() { level().getEntities(this, getBoundingBox(), new Filter()); }
    }

    static final class Counting extends Goal {
        private int turns;
        @Override public boolean canUse() { return true; }
        @Override public void tick() { turns++; State.see(turns); }
    }

    static final class SharedGoal extends Base {
        private static final Goal GOAL = new Counting();
        @Override protected void registerGoals() { goalSelector.addGoal(0, GOAL); }
    }

    static final class MadeGoal extends Base {
        @Override protected void registerGoals() {
            Supplier<Goal> make = Counting::new;
            goalSelector.addGoal(0, make.get());
        }
    }

    static final class Getters extends Base {
        @Override public void tick() { State.get().entries().put(getId(), 1); }
    }

    static final class Keeper extends Base {
        private final State state = State.ONE;
        @Override public void tick() { state.enter(getId()); }
    }

    static final class Grouped extends Base {
        @Override public void tick() { State.GROUPS.computeIfAbsent(0, k -> new ArrayList<>()).add(getId()); }
    }

    static final class Elements extends Base {
        @Override public void tick() { State.BOXES.forEach(box -> box[0]++); }
    }

    static final class Unbound extends Base {
        @Override public void tick() {
            Consumer<List<int[]>> clear = List::clear;
            clear.accept(State.BOXES);
        }
    }

    static final class Supplied extends Base {
        @Override public void tick() { State.LATER.get().put(getId(), 1); }
    }

    static final class Perhaps extends Base {
        @Override public void tick() { State.MAYBE.get().add(getId()); }
    }

    interface Raids { Map<Integer, Integer> raids(); }

    @Mixin(ServerLevel.class)
    static final class RaidsMixin implements Raids {
        private final Map<Integer, Integer> raids = new HashMap<>();
        @Override public Map<Integer, Integer> raids() { return raids; }
    }

    static final class Raider extends Base {
        @Override public void tick() { ((Raids) level()).raids().put(getId(), 1); }
    }

    static final class Tagged extends Base {
        @Override public void tick() { State.TAG.putInt("id", getId()); }
    }

    static final class Exposed extends Base {
        @Override public void tick() { State.SEEN.put(getId(), 1); }
    }

    @ParameterizedTest
    @ValueSource(classes = {Shooter.class, Filtering.class, SharedGoal.class, MadeGoal.class, Getters.class, Keeper.class,
            Grouped.class, Elements.class, Unbound.class, Tagged.class, Supplied.class, Perhaps.class, Raider.class})
    void aWayToSharedStateIsFound(Class<?> mob, @TempDir Path temp) throws Exception {
        var verdict = scan(temp, mob, State.class, Filter.class, Counting.class, Raids.class, RaidsMixin.class);
        assertNotEquals(CLEAN, verdict.kind(), verdict.toString());
        assertTrue(verdict.cooperative() || verdict.changes().toString().contains("see(") || verdict.changes().toString().contains("tick("),
                verdict.toString());
    }

    @Test void aProtectedMethodDoesNotProtectTheFieldItself(@TempDir Path temp) throws Exception {
        assertTrue(scan(temp, Exposed.class, State.class).cooperative());
    }

    static final class Pack extends Base {
        int helped;
        private void help(ServerLevel level, UUID friend) { ((Pack) level.getEntity(friend)).helped++; }
        void note(ServerLevel level, UUID friend) { help(level, friend); }
        @Override public void customServerAiStep(ServerLevel level) { note(level, getUUID()); }
    }

    static final class Nested extends Base {
        final List<Integer> log = new ArrayList<>();
        @Override public void customServerAiStep(ServerLevel level) { ((Nested) level.getEntity(getUUID())).log.add(getId()); }
    }

    static final class Field extends Base {
        @Override public void customServerAiStep(ServerLevel level) { level.getEntity(getUUID()).fallDistance = 0; }
    }

    @Test void aChangeToAnotherEntityRunsOnMainEvenIfTheCallerIsNear(@TempDir Path temp) throws Exception {
        var changes = scan(temp, Pack.class).changes();
        assertEquals(List.of("!help(Lnet/minecraft/server/level/ServerLevel;Ljava/util/UUID;)V"), changes.getFirst().fields());
        for (var type : List.of(Nested.class, Field.class)) {
            var verdict = scan(temp, type);
            assertTrue(verdict.main(), verdict.toString());
        }
    }

    static final class Library {
        private static final Map<Integer, Integer> counts = new HashMap<>();
        static void count(int id) { counts.merge(id, 1, Integer::sum); }
    }

    static final class Client extends Base {
        @Override public void tick() { Library.count(getId()); }
    }

    static final class Quiet extends Base {
        private static final Random RANDOM = new Random();
        private static final List<String> NAMES = List.of("carp", "koi");
        private static final Supplier<String> NAME = () -> "eel";
        private int next;
        @Override public void tick() { next = RANDOM.nextInt(NAMES.size()); NAMES.get(next); NAME.get(); }
    }

    @Test void stateOfAnotherModStaysOnMain(@TempDir Path temp) throws Exception {
        var library = temp.resolve("library.jar");
        var mobs = temp.resolve("mobs.jar");
        writeJar(library, Library.class);
        writeJar(mobs, Base.class, Quiet.class, Client.class);
        var report = MobAnalysis.scanPack(List.of(library, mobs), name -> name).get(mobs);
        var origin = Base.class.getProtectionDomain().getCodeSource().getLocation().toExternalForm();
        var policy = new MobAdmission(true, Set.of(), Map.of(origin, report));
        assertFalse(policy.admits(Client.class, Identifier.parse("pond:heron")));
        assertTrue(policy.admits(Quiet.class, Identifier.parse("pond:catfish")));
        assertEquals(CLEAN, report.mobs().get(Quiet.class.getName()).kind());
        assertNull(report.mobs().get(Quiet.class.getName()).refusal());
        assertFalse(policy.guards(Library.class.getName()));
    }

    static final class Bosses {
        static final List<Integer> ALIVE = new ArrayList<>();
        static void serverTick() { ALIVE.removeIf(id -> id < 0); }
    }

    static final class Minion extends Base {
        @Override public void tick() { if (Bosses.ALIVE.contains(getId())) heal(1); }
    }

    @Test void mainWaitsBeforeItChangesWhatACleanMobReads(@TempDir Path temp) throws Exception {
        var jar = temp.resolve("mob.jar");
        writeJar(jar, Base.class, Minion.class, Bosses.class);
        var origin = Base.class.getProtectionDomain().getCodeSource().getLocation().toExternalForm();
        var policy = new MobAdmission(true, Set.of(), Map.of(origin, MobAnalysis.scan(jar)));
        assertFalse(policy.guards(Bosses.class.getName()));
        assertEquals(MobAdmission.Way.CLEAN, policy.work(Minion.class, Identifier.parse("pond:minion")).way());
        assertTrue(policy.guards(Bosses.class.getName()));
    }

    static final class Window extends Screen {
        private static final int[] opened = new int[1];
        Window() { super(null); }
        @Override public void tick() { opened[0]++; }
        static void open() { new Window().tick(); }
    }

    static final class Pet extends Base {
        @Override protected InteractionResult mobInteract(Player player, InteractionHand hand) {
            if (level().isClientSide()) Window.open();
            return InteractionResult.SUCCESS;
        }
    }

    @Test void classesOfTheClientAreNotPartOfAServersMob(@TempDir Path temp) throws Exception {
        assertEquals(CLEAN, scan(temp, Pet.class, Window.class).kind());
    }

    static final class Locking extends Base {
        private static final Object LOCK = new Object();
        private int turns;
        @Override public void tick() { synchronized (LOCK) { turns++; } }
    }

    /** Main can wait for such a lock while its holder waits for Main. */
    @Test void aMobWithALockOfItsOwnStaysOnMain(@TempDir Path temp) throws Exception {
        assertTrue(scan(temp, Locking.class).main());
    }

    static final class Spawner extends Base {
        @Override public void tick() { Bosses.ALIVE.add(getId()); }
    }

    @Test void aMobDoesNotReadInParallelWhatAnotherMobChanges(@TempDir Path temp) throws Exception {
        assertTrue(scan(temp, Minion.class, Bosses.class, Spawner.class).cooperative());
    }

    static Stream<Class<?>> unsafe() { return mobs(UnsafeMobs.class); }

    static Stream<Class<?>> harmless() { return mobs(HarmlessMobs.class); }

    private static Stream<Class<?>> mobs(Class<?> group) { return Arrays.stream(group.getDeclaredClasses()).filter(Base.class::isAssignableFrom); }

    @ParameterizedTest
    @MethodSource("unsafe")
    void anUnsafeMobIsNeverClean(Class<?> mob, @TempDir Path temp) throws Exception {
        var verdict = scanGroup(temp, UnsafeMobs.class, mob);
        assertTrue(verdict.main() || verdict.cooperative() || !verdict.changes().isEmpty(), verdict.toString());
    }

    @ParameterizedTest
    @MethodSource("harmless")
    void aHarmlessMobStaysClean(Class<?> mob, @TempDir Path temp) throws Exception {
        var verdict = scanGroup(temp, HarmlessMobs.class, mob);
        assertEquals(MobAnalysis.Kind.CLEAN, verdict.kind(), verdict.toString());
        assertFalse(verdict.main() || verdict.cooperative(), verdict.toString());
    }

    private static MobAnalysis.Verdict scanGroup(Path temp, Class<?> group, Class<?> mob) throws Exception {
        return scan(temp, mob, Arrays.stream(group.getDeclaredClasses()).filter(type -> !Base.class.isAssignableFrom(type)).toArray(Class<?>[]::new));
    }

    private static MobAnalysis.Verdict scan(Path temp, Class<?> mob, Class<?>... helpers) throws Exception {
        var types = new ArrayList<>(List.of(helpers));
        types.add(Base.class);
        types.add(mob);
        var jar = temp.resolve(mob.getSimpleName() + ".jar");
        writeJar(jar, types.toArray(Class<?>[]::new));
        return MobAnalysis.scan(jar).mobs().get(mob.getName());
    }
}
