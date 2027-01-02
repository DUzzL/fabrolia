package com.axalotl.fabrolia.common.regions;

import com.google.gson.JsonElement;
import com.mojang.serialization.JsonOps;
import net.minecraft.advancements.AdvancementHolder;
import net.minecraft.commands.CacheableFunction;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.functions.CommandFunction;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.RegistryOps;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerFunctionLibrary;
import net.minecraft.server.ServerFunctionManager;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Function source analysis and reload transaction. Candidate-library analyses accumulate in a
 * reload-local {@link ReloadStage}, seal into an immutable {@link Prepared} snapshot after vanilla
 * applies the library, and activate with {@link FunctionPlan} under the same write lock as
 * {@link ServerFunctionManager}'s library swap so failed reloads never leak metadata. Building the
 * plan consumes the staged {@link FunctionIR}.
 */
public final class FunctionAnalyzer {

    private FunctionAnalyzer() {}

    public enum Kind { PURE_LOCAL_REL, PURE_LOCAL_ABS, ROUTED }

    public enum Exactness { EXACT, ABSENT, STALE }

    /** {@code minX..maxZ} are meaningful only for {@code PURE_LOCAL_ABS}. */
    public record Analysis(Kind kind, int maxRelRadius, int minX, int minZ, int maxX, int maxZ) {}

    /** Runs while the fair live-generation read lock is held. */
    @FunctionalInterface
    public interface ExactAnalysisAction<T> {
        T run(Exactness exactness, Analysis analysis);
    }

    private record Staged(CommandFunction<?> function, Analysis analysis, FunctionIR.Function ir) {}

    private record ActiveEntry(CommandFunction<CommandSourceStack> function, Analysis analysis) {}

    /** Reload-local staging table written concurrently by parse tasks. */
    public static final class ReloadStage {
        private final ConcurrentHashMap<Identifier, Staged> analyzed = new ConcurrentHashMap<>();
        private final AtomicReference<Throwable> firstFailure = new AtomicReference<>();

        private ReloadStage() {}
    }

    /** Immutable snapshot attached to one candidate library, plus one-shot {@link FunctionIR} for planning. */
    public static final class Prepared {
        private final Map<Identifier, ActiveEntry> entries;
        private Map<Identifier, FunctionIR.Function> irs;

        private Prepared(Map<Identifier, ActiveEntry> entries, Map<Identifier, FunctionIR.Function> irs) {
            this.entries = entries;
            this.irs = irs;
        }

        /** Everything for one plan. Only macros keep their text for the next one; plain functions are read again. */
        synchronized Map<Identifier, FunctionIR.Function> takeIrs(
                Map<Identifier, CommandFunction<CommandSourceStack>> functions) {
            HashMap<Identifier, FunctionIR.Function> taken = new HashMap<>(irs);
            functions.forEach((id, fn) -> {
                ActiveEntry entry = entries.get(id);
                if (entry != null && entry.function() == fn && !taken.containsKey(id)) {
                    taken.put(id, FunctionIR.of(id, fn, List.of()));
                }
            });
            irs = new HashMap<>(taken);
            irs.values().removeIf(ir -> !ir.macro());
            return taken;
        }
    }

    private static final Prepared EMPTY = new Prepared(Map.of(), Map.of());

    /** Fair so queued reload writers are not starved by local-function readers. */
    private static final ReentrantReadWriteLock LIVE_GENERATION = new ReentrantReadWriteLock(true);

    private static final ScopedValue<ReloadStage> CURRENT_RELOAD = ScopedValue.newInstance();

    private static volatile Prepared ACTIVE = EMPTY;
    private static volatile FunctionPlan PLAN = FunctionPlan.EMPTY;
    private static final Set<String> COMMAND_BLOCK_TIMERS = ConcurrentHashMap.newKeySet();
    private static volatile int plannedTimers;
    private static final Pattern CB_SCHEDULE = Pattern.compile(
            "(?:^/?|\\srun\\s+)schedule\\s+function\\s+(#?[a-z0-9_.-]+(?::[a-z0-9_./-]+)?)\\s+([0-9]+(?:\\.[0-9]+)?)([dst]?)(?:\\s|$)");

    /** Records a {@code schedule function <id> <=1t} from a command block so the next tick replans. */
    public static void noteCommandBlockCommand(String command) {
        if (command == null || !command.contains("schedule")) return;
        String target = oneTickScheduleTarget(command);
        if (target != null) COMMAND_BLOCK_TIMERS.add(target);
    }

    public static boolean replanNeeded() { return COMMAND_BLOCK_TIMERS.size() != plannedTimers; }

    public static void resetCommandBlockTimers() {
        COMMAND_BLOCK_TIMERS.clear();
        plannedTimers = 0;
    }

    static Set<String> commandBlockTimers() {
        return COMMAND_BLOCK_TIMERS.isEmpty() ? Set.of() : Set.copyOf(COMMAND_BLOCK_TIMERS);
    }

    static String oneTickScheduleTarget(String command) {
        Matcher m = CB_SCHEDULE.matcher(command.trim());
        if (!m.find()) return null;
        int factor = switch (m.group(3)) { case "d" -> 24000; case "s" -> 20; default -> 1; };
        if (Math.round(Double.parseDouble(m.group(2)) * factor) > 1L) return null;
        boolean tag = m.group(1).startsWith("#");
        Identifier id = Identifier.tryParse(tag ? m.group(1).substring(1) : m.group(1));
        return id == null ? null : tag ? "#" + id : id.toString();
    }

    public static ReloadStage beginReload() {
        return new ReloadStage();
    }

    public static Prepared emptyPrepared() {
        return EMPTY;
    }

    public static <T, X extends Throwable> T withReloadStage(
            ReloadStage stage, ScopedValue.CallableOp<? extends T, X> body) throws X {
        return ScopedValue.where(CURRENT_RELOAD, Objects.requireNonNull(stage, "stage")).call(body);
    }

    /** Binds reload preparation tasks to their exact stage so concurrent reloads stay isolated. */
    public static Executor scopedReloadExecutor(ReloadStage stage, Executor executor) {
        ReloadStage exactStage = Objects.requireNonNull(stage, "stage");
        Executor delegate = Objects.requireNonNull(executor, "executor");
        return task -> delegate.execute(() -> ScopedValue.where(CURRENT_RELOAD, exactStage).run(task));
    }

    public static ReloadStage currentReloadStage() {
        if (!CURRENT_RELOAD.isBound()) {
            throw new IllegalStateException("function parse escaped its reload preparation scope");
        }
        return CURRENT_RELOAD.get();
    }

    /** Called only after vanilla {@code CommandFunction.fromLines} returns. */
    public static void analyzeInto(ReloadStage stage, Identifier id,
                                   CommandFunction<?> function, List<String> lines) {
        Objects.requireNonNull(stage, "stage");
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(function, "function");
        Analysis analysis = analyze(lines);
        FunctionIR.Function ir = FunctionIR.of(id, function, lines);
        stage.analyzed.put(id, new Staged(function, analysis, ir));
    }

    /** Record the first analyzer failure so {@link #seal} rethrows it instead of omitting the function. */
    public static void recordFailure(ReloadStage stage, Throwable failure) {
        Objects.requireNonNull(stage, "stage");
        Objects.requireNonNull(failure, "failure");
        stage.firstFailure.compareAndSet(null, failure);
    }

    /** Seals only functions matching vanilla's applied candidate map by reference identity. */
    public static Prepared seal(ReloadStage stage,
                                Map<Identifier, CommandFunction<CommandSourceStack>> functions) {
        Objects.requireNonNull(stage, "stage");
        Objects.requireNonNull(functions, "functions");
        Throwable failure = stage.firstFailure.get();
        if (failure != null) {
            return FailStops.<Prepared, RuntimeException>rethrowValue(failure);
        }

        HashMap<Identifier, ActiveEntry> sealed = new HashMap<>(functions.size());
        HashMap<Identifier, FunctionIR.Function> irs = new HashMap<>(functions.size());
        functions.forEach((id, function) -> {
            Staged staged = stage.analyzed.get(id);
            if (staged == null || staged.function() != function) return;
            sealed.put(id, new ActiveEntry(function, staged.analysis()));
            irs.put(id, staged.ir());
        });
        return sealed.isEmpty() ? EMPTY : new Prepared(Map.copyOf(sealed), Map.copyOf(irs));
    }

    /**
     * Builds the generation's {@link FunctionPlan} against the already-swapped reloadable registries; runs before the
     * write lock.
     */
    public static FunctionPlan plan(Prepared prepared, ServerFunctionLibrary library, MinecraftServer server) {
        Set<String> externalTimers = commandBlockTimers();
        FunctionPlan plan = FunctionPlanner.build(
                new LibrarySources(prepared, prepared.takeIrs(library.getFunctions()), library, server, externalTimers));
        plannedTimers = externalTimers.size();
        return plan;
    }

    public static void activateInitial(Prepared prepared, FunctionPlan plan) {
        Prepared next = Objects.requireNonNull(prepared, "prepared");
        FunctionPlan nextPlan = Objects.requireNonNull(plan, "plan");
        Lock write = LIVE_GENERATION.writeLock();
        write.lock();
        try {
            ACTIVE = next;
            PLAN = nextPlan;
        } finally {
            write.unlock();
        }
    }

    /** Live reload commit: swaps vanilla's library and publishes {@code ACTIVE}/{@code PLAN} under one write lock. */
    public static void replaceAndActivate(Prepared prepared, FunctionPlan plan, Runnable vanillaReplace) {
        Prepared next = Objects.requireNonNull(prepared, "prepared");
        FunctionPlan nextPlan = Objects.requireNonNull(plan, "plan");
        Runnable replace = Objects.requireNonNull(vanillaReplace, "vanillaReplace");
        Lock write = LIVE_GENERATION.writeLock();
        write.lock();
        try {
            replace.run();
            ACTIVE = next;
            PLAN = nextPlan;
        } finally {
            write.unlock();
        }
    }

    public static FunctionPlan plan() {
        return PLAN;
    }

    @FunctionalInterface
    public interface ExactProofAction<T> {
        T run(boolean proven);
    }

    static boolean leasedByCurrentThread() {
        return LIVE_GENERATION.getReadHoldCount() > 0;
    }

    /**
     * Checks owner-local proof and runs {@code action} under one read lease so reload cannot swap the library mid-body.
     */
    public static <T> T withExactOwnerLocalProof(ServerFunctionManager manager,
                                                 CommandFunction<CommandSourceStack> function,
                                                 ExactProofAction<T> action) {
        Lock read = LIVE_GENERATION.readLock();
        read.lock();
        try {
            boolean proven = PLAN.ownerLocal(function)
                    && manager.get(function.id()).orElse(null) == function;
            return action.run(proven);
        } finally {
            read.unlock();
        }
    }

    /** Resolves and consumes an analysis under one read lease; local execution must happen inside {@code action}. */
    public static <T> T withExactCurrentAnalysis(ServerFunctionManager manager, Identifier id,
                                                 ExactAnalysisAction<T> action) {
        Objects.requireNonNull(manager, "manager");
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(action, "action");
        Lock read = LIVE_GENERATION.readLock();
        read.lock();
        try {
            ActiveEntry entry = ACTIVE.entries.get(id);
            CommandFunction<CommandSourceStack> current = manager.get(id).orElse(null);
            if (entry == null) {
                return action.run(Exactness.ABSENT, null);
            }
            if (entry.function() != current) {
                return action.run(Exactness.STALE, null);
            }
            return action.run(Exactness.EXACT, entry.analysis());
        } finally {
            read.unlock();
        }
    }

    /** Test/compatibility read; routing code must use {@link #withExactCurrentAnalysis}. */
    public static Analysis analysisOf(Identifier id) {
        Lock read = LIVE_GENERATION.readLock();
        read.lock();
        try {
            ActiveEntry entry = ACTIVE.entries.get(id);
            return entry == null ? null : entry.analysis();
        } finally {
            read.unlock();
        }
    }

    public static int registered() {
        Lock read = LIVE_GENERATION.readLock();
        read.lock();
        try {
            return ACTIVE.entries.size();
        } finally {
            read.unlock();
        }
    }

    /** Conservative reset: every function falls back to the fenced path. */
    public static void clear() {
        Lock write = LIVE_GENERATION.writeLock();
        write.lock();
        try {
            ACTIVE = EMPTY;
            PLAN = FunctionPlan.EMPTY;
            resetCommandBlockTimers();
        } finally {
            write.unlock();
        }
    }

    private static final class LibrarySources implements FunctionPlanner.Sources {
        private final Prepared prepared;
        private final Map<Identifier, FunctionIR.Function> irs;
        private final ServerFunctionLibrary library;
        private final MinecraftServer server;
        private final Set<String> externalTimers;
        private final Set<Identifier> tags = new HashSet<>();
        private final HashMap<String, JsonElement> predicates = new HashMap<>();
        private Map<Identifier, Identifier> rewards;
        private RegistryOps<JsonElement> ops;

        LibrarySources(Prepared prepared, Map<Identifier, FunctionIR.Function> irs,
                       ServerFunctionLibrary library, MinecraftServer server, Set<String> externalTimers) {
            this.prepared = prepared;
            this.irs = irs;
            this.library = library;
            this.server = server;
            this.externalTimers = externalTimers;
            library.getAvailableTags().forEach(tags::add);
        }

        @Override
        public Set<String> externalOneTickTimers() {
            return externalTimers;
        }

        @Override
        public FunctionIR.Function ir(Identifier id) {
            ActiveEntry entry = prepared.entries.get(id);
            if (entry == null) return null;
            return library.getFunction(id).orElse(null) == entry.function() ? irs.get(id) : null;
        }

        @Override
        public CommandFunction<CommandSourceStack> function(Identifier id) {
            return library.getFunction(id).orElse(null);
        }

        @Override
        public Iterable<Identifier> functionIds() {
            return library.getFunctions().keySet();
        }

        @Override
        public List<Identifier> tag(Identifier id) {
            if (!tags.contains(id)) return null;
            List<CommandFunction<CommandSourceStack>> members = library.getTag(id).orElse(List.of());
            ArrayList<Identifier> out = new ArrayList<>(members.size());
            for (CommandFunction<CommandSourceStack> f : members) out.add(f.id());
            return out;
        }

        @Override
        public JsonElement predicate(String id) {
            if (predicates.containsKey(id)) return predicates.get(id);
            Identifier key = Identifier.tryParse(id);
            JsonElement json = null;
            if (key != null) {
                if (ops == null) ops = RegistryOps.create(JsonOps.INSTANCE, server.registryAccess());
                json = server.reloadableRegistries().lookup().lookup(Registries.PREDICATE)
                        .flatMap(lookup -> lookup.get(ResourceKey.create(Registries.PREDICATE, key)))
                        .flatMap(holder -> LootItemCondition.DIRECT_CODEC
                                .encodeStart(ops, holder.value()).result())
                        .orElse(null);
            }
            predicates.put(id, json);
            return json;
        }

        @Override
        public Map<Identifier, List<String>> enchantmentFunctions() {
            var registry = server.registryAccess().lookup(Registries.ENCHANTMENT);
            if (registry.isEmpty()) return Map.of();
            ArrayList<Map.Entry<Identifier, Enchantment>> entries = new ArrayList<>();
            registry.get().listElements().forEach(holder ->
                    entries.add(Map.entry(holder.key().identifier(), holder.value())));
            return EnchantmentFunctionRouting.functionSites(entries);
        }

        @Override
        public Map<Identifier, Identifier> rewards() {
            if (rewards != null) return rewards;
            rewards = new LinkedHashMap<>();
            for (AdvancementHolder holder : server.getAdvancements().getAllAdvancements()) {
                holder.value().rewards().function().map(CacheableFunction::getId)
                        .ifPresent(function -> rewards.put(holder.id(), function));
            }
            return rewards;
        }
    }

    /** Total source classifier: every expected miss becomes ROUTED. */
    static Analysis analyze(List<String> lines) {
        boolean anyRel = false, anyAbs = false, routed = false;
        int radius = 0;
        int minX = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty() || line.charAt(0) == '#') continue;
            if (line.charAt(0) == '$' || line.indexOf('@') >= 0) {
                routed = true;
                break;
            }
            String[] tok = line.split("\\s+");
            int[][] triples = localTriples(tok);
            if (triples == null) {
                routed = true;
                break;
            }
            for (int[] t : triples) {
                String xs = tok[t[0]], ys = tok[t[0] + 1], zs = tok[t[0] + 2];
                Boolean rel = tripleKind(xs, ys, zs);
                if (rel == null) {
                    routed = true;
                    break;
                }
                if (rel) {
                    anyRel = true;
                    radius = Math.max(radius,
                            Math.max(relOff(xs), Math.max(relOff(ys), relOff(zs))));
                    if (radius > 64) {
                        routed = true;
                        break;
                    }
                } else {
                    anyAbs = true;
                    int x = (int) Double.parseDouble(xs);
                    int z = (int) Double.parseDouble(zs);
                    minX = Math.min(minX, x);
                    maxX = Math.max(maxX, x);
                    minZ = Math.min(minZ, z);
                    maxZ = Math.max(maxZ, z);
                }
            }
            if (routed) break;
            if (anyRel && anyAbs) {
                routed = true;
                break;
            }
        }
        if (routed || (!anyRel && !anyAbs)) {
            return new Analysis(Kind.ROUTED, 0, 0, 0, 0, 0);
        }
        if (anyRel) {
            return new Analysis(Kind.PURE_LOCAL_REL, radius, 0, 0, 0, 0);
        }
        return new Analysis(Kind.PURE_LOCAL_ABS, 0, minX, minZ, maxX, maxZ);
    }

    /** Coordinate-triple token indices for the local allowlist, or null. */
    private static int[][] localTriples(String[] tok) {
        if (tok.length == 0) return null;
        return switch (tok[0]) {
            case "setblock" -> tok.length >= 4 ? new int[][]{{1}} : null;
            case "fill" -> tok.length >= 7 ? new int[][]{{1}, {4}} : null;
            // clone's destination extends by the source dimensions; the
            // coordinate-triple bounds are not a proof of that footprint.
            case "clone" -> null;
            case "summon" -> tok.length == 2
                    ? new int[0][] : tok.length >= 5 ? new int[][]{{2}} : null;
            case "data" -> tok.length >= 6 && "block".equals(tok[2])
                    && IslandCommands.dataReadsOnlyTarget(tok)
                    ? new int[][]{{3}} : null;
            case "particle" -> tok.length >= 5 ? new int[][]{{2}} : null;
            default -> null;
        };
    }

    /** true = all-relative, false = all-absolute, null = mixed/^/unparsable. */
    private static Boolean tripleKind(String x, String y, String z) {
        int rel = 0, abs = 0;
        for (String s : new String[]{x, y, z}) {
            if (s.isEmpty() || s.charAt(0) == '^') return null;
            if (s.charAt(0) == '~') {
                rel++;
            } else {
                try {
                    Double.parseDouble(s);
                } catch (NumberFormatException expected) {
                    return null;
                }
                abs++;
            }
        }
        return rel == 3 ? Boolean.TRUE : abs == 3 ? Boolean.FALSE : null;
    }

    private static int relOff(String s) {
        if (s.charAt(0) != '~' || s.length() == 1) return 0;
        try {
            return (int) Math.ceil(Math.abs(Double.parseDouble(s.substring(1))));
        } catch (NumberFormatException expected) {
            return 65;
        }
    }
}
