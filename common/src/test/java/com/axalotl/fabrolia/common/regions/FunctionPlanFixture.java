package com.axalotl.fabrolia.common.regions;

import com.mojang.serialization.Lifecycle;
import net.minecraft.advancements.Advancement;
import net.minecraft.advancements.AdvancementRequirements;
import net.minecraft.advancements.AdvancementRewards;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.storage.loot.LootTable;
import java.util.Optional;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;
import net.minecraft.SharedConstants;
import net.minecraft.commands.CommandBuildContext;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.functions.CommandFunction;
import net.minecraft.commands.functions.CommandParser;
import net.minecraft.server.ServerFunctionLibrary;
import net.minecraft.core.HolderLookup;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.RegistryOps;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.world.flag.FeatureFlags;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Real vanilla parse of datapack functions (the dedicated-server command tree
 * and {@code CommandFunction.fromLines}, exactly like a reload) plus a
 * {@link FunctionPlanner.Sources} over them. Predicates go through the 26.3
 * loot condition codec both ways, like the registry path at activation.
 */
final class FunctionPlanFixture implements FunctionPlanner.Sources {

    private static HolderLookup.Provider lookup;
    private static Commands commands;

    static Commands commandsForTest() {
        bootstrap();
        return commands;
    }

    static synchronized void bootstrap() {
        if (commands != null) return;
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        lookup = VanillaRegistries.createWorldLookup();
        // 26.4: ReloadableServerResources builds the commands without registries and
        // hands their ParseBox to the function library.
        commands = Commands.createVanilla(Commands.CommandSelection.DEDICATED,
                CommandBuildContext.simple(FeatureFlags.VANILLA_SET));
    }

    static CommandSourceStack compileSource() {
        return new CommandSourceStack(CommandSource.NULL, Vec3.ZERO, Vec2.ZERO, null,
                LevelBasedPermissionSet.GAMEMASTER, CommonComponents.EMPTY, null);
    }

    private final LinkedHashMap<Identifier, CommandFunction<CommandSourceStack>> functions = new LinkedHashMap<>();
    private final HashMap<Identifier, FunctionIR.Function> irs = new HashMap<>();
    private final HashMap<Identifier, List<Identifier>> tags = new HashMap<>();
    private final HashMap<String, JsonElement> predicates = new HashMap<>();
    private final LinkedHashMap<Identifier, Identifier> rewards = new LinkedHashMap<>();
    private final LinkedHashMap<Identifier, List<String>> enchantmentFunctions = new LinkedHashMap<>();

    /**
     * 26.4 resolves advancement and loot table arguments while it compiles a
     * function, against the reloaded registries the library gets
     * ({@code ReloadableServerRegistries.LoadResult.lookupWithUpdatedTags}). The
     * fixture stands in for the datapack: the world lookup plus the advancements,
     * loot tables and predicates a test declares ({@link #advancement},
     * {@link #lootTable}, {@link #predicate}). Like a reload, the functions compile
     * after those registries are complete (frozen), on first use of the fixture.
     */
    private final MappedRegistry<Advancement> advancements =
            new MappedRegistry<>(Registries.ADVANCEMENT, Lifecycle.stable());
    private final MappedRegistry<LootTable> lootTables =
            new MappedRegistry<>(Registries.LOOT_TABLE, Lifecycle.stable());
    private final MappedRegistry<LootItemCondition> predicateRegistry =
            new MappedRegistry<>(Registries.PREDICATE, Lifecycle.stable());
    private final LinkedHashMap<Identifier, List<String>> sources = new LinkedHashMap<>();
    private boolean compiled;
    private final CommandParser.Provider<CommandSourceStack> parsers;

    FunctionPlanFixture() {
        bootstrap();
        java.util.Set<ResourceKey<? extends Registry<?>>> datapack =
                java.util.Set.of(Registries.ADVANCEMENT, Registries.LOOT_TABLE, Registries.PREDICATE);
        HolderLookup.Provider reloaded = HolderLookup.Provider.create(java.util.stream.Stream.concat(
                lookup.listRegistries().filter(r -> !datapack.contains(r.key())),
                java.util.stream.Stream.of(advancements, lootTables, predicateRegistry)));
        // Vanilla's own CommandParser.Provider (ServerFunctionLibrary.parserProvider).
        ServerFunctionLibrary library = new ServerFunctionLibrary(LevelBasedPermissionSet.GAMEMASTER,
                reloaded, FeatureFlags.VANILLA_SET, commands.parseBox());
        try {
            java.lang.reflect.Field field = ServerFunctionLibrary.class.getDeclaredField("parserProvider");
            field.setAccessible(true);
            @SuppressWarnings("unchecked")
            CommandParser.Provider<CommandSourceStack> provider =
                    (CommandParser.Provider<CommandSourceStack>) field.get(library);
            parsers = provider;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    FunctionPlanFixture advancement(String id) {
        return advancement(id, AdvancementRewards.EMPTY);
    }

    FunctionPlanFixture advancement(String id, AdvancementRewards reward) {
        Registry.register(advancements, ResourceKey.create(Registries.ADVANCEMENT, Identifier.parse(id)),
                new Advancement(Optional.empty(), Optional.empty(), reward,
                        Map.of(), AdvancementRequirements.EMPTY, false));
        return this;
    }

    /** A datapack loot table that functions name (empty: plans never read it). */
    FunctionPlanFixture lootTable(String id) {
        Registry.register(lootTables, ResourceKey.create(Registries.LOOT_TABLE, Identifier.parse(id)),
                LootTable.EMPTY);
        return this;
    }

    FunctionPlanFixture function(String id, String... lines) {
        Identifier key = Identifier.parse(id);
        sources.put(key, Arrays.asList(lines));
        if (compiled) compile(key, sources.get(key));
        return this;
    }

    /** Completes the datapack registries once and compiles every declared function. */
    private FunctionPlanFixture compiled() {
        if (compiled) return this;
        compiled = true;
        for (MappedRegistry<?> registry : List.of(advancements, lootTables, predicateRegistry)) {
            registry.bindAllTagsToEmpty();
            registry.freeze();
        }
        sources.forEach(this::compile);
        return this;
    }

    private void compile(Identifier key, List<String> source) {
        CommandFunction<CommandSourceStack> fn = CommandFunction.fromLines(key, parsers, source);
        functions.put(key, fn);
        irs.put(key, FunctionIR.of(key, fn, source));
    }

    FunctionPlanFixture tag(String id, String... members) {
        ArrayList<Identifier> ids = new ArrayList<>();
        for (String m : members) ids.add(Identifier.parse(m));
        tags.put(Identifier.parse(id), ids);
        return this;
    }

    /** Pack JSON decoded and re-encoded by the loot condition codec. */
    FunctionPlanFixture predicate(String id, String packJson) {
        RegistryOps<JsonElement> ops = RegistryOps.create(JsonOps.INSTANCE, lookup);
        LootItemCondition condition = LootItemCondition.DIRECT_CODEC
                .parse(ops, JsonParser.parseString(packJson)).getOrThrow();
        predicates.put(id, LootItemCondition.DIRECT_CODEC.encodeStart(ops, condition).getOrThrow());
        Registry.register(predicateRegistry, ResourceKey.create(Registries.PREDICATE, Identifier.parse(id)),
                condition);
        return this;
    }

    /** The reward function of an advancement that no function names. */
    FunctionPlanFixture reward(String functionId) {
        return reward(functionId, functionId);
    }

    FunctionPlanFixture reward(String advancement, String functionId) {
        rewards.put(Identifier.parse(advancement), Identifier.parse(functionId));
        return this;
    }

    FunctionPlanFixture enchantmentFunction(String functionId, String site) {
        enchantmentFunctions.computeIfAbsent(Identifier.parse(functionId), k -> new ArrayList<>()).add(site);
        return this;
    }

    FunctionPlan plan() {
        return FunctionPlanner.build(compiled());
    }

    CommandFunction<CommandSourceStack> fn(String id) {
        return compiled().functions.get(Identifier.parse(id));
    }

    @Override
    public FunctionIR.Function ir(Identifier id) {
        return compiled().irs.get(id);
    }

    @Override
    public CommandFunction<CommandSourceStack> function(Identifier id) {
        return compiled().functions.get(id);
    }

    @Override
    public Iterable<Identifier> functionIds() {
        return compiled().functions.keySet();
    }

    @Override
    public List<Identifier> tag(Identifier id) {
        return tags.get(id);
    }

    int predicateLookups;

    @Override
    public JsonElement predicate(String id) {
        predicateLookups++;
        return predicates.get(id);
    }

    @Override
    public Map<Identifier, Identifier> rewards() {
        return rewards;
    }

    @Override
    public Map<Identifier, List<String>> enchantmentFunctions() {
        return enchantmentFunctions;
    }

    static Map<Integer, FunctionPlan.LineKind> kinds(FunctionPlan.RootPlan root) {
        LinkedHashMap<Integer, FunctionPlan.LineKind> out = new LinkedHashMap<>();
        for (FunctionPlan.LinePlan l : root.lines()) out.put(l.sourceLine(), l.kind());
        return out;
    }
}
