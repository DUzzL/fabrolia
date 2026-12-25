package com.axalotl.fabrolia.common.regions;

import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.functions.CommandFunction;
import net.minecraft.server.ServerFunctionManager;
import net.minecraft.core.component.TypedDataComponent;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.enchantment.ConditionalEffect;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.TargetedConditionalEffect;
import net.minecraft.world.item.enchantment.effects.AllOf;
import net.minecraft.world.item.enchantment.effects.RunFunction;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Routes vanilla enchantment {@code run_function} effects ({@code RunFunction.apply}) on workers:
 * owner-local functions run inline under their partition's ownership guards; others park the
 * exclusive coordinator and run on fenced Main with the island's clock bound (or defer to
 * {@link IslandMainCall} if the worker cannot park).
 */
public final class EnchantmentFunctionRouting {

    private EnchantmentFunctionRouting() {}

    public static void execute(ServerLevel level, ServerFunctionManager manager,
                               CommandFunction<CommandSourceStack> function, Runnable execute) {
        if (!(Thread.currentThread() instanceof RegionWorkerThread)
                || IslandFunctionScope.current() != null) {
            // Main fences as usual; inside an owner-local pass vanilla queues into its ExecutionContext.
            execute.run();
            return;
        }
        // Proof and owner-local run share one read lease so reload cannot swap the function; never park inside it.
        boolean ranOwnerLocal = FunctionAnalyzer.withExactOwnerLocalProof(manager, function, proven -> {
            if (proven) execute.run();
            return proven;
        });
        if (ranOwnerLocal) return;
        RegionizedServer runtime = RegionScheduler.forLevel(level);
        if (runtime == null || !runtime.asyncActive) {
            execute.run();
            return;
        }
        IslandRegistry.PIsland owner = IslandCommands.exclusiveCoordinatorIsland(level);
        if (owner == null) {
            IslandMainCall.run("an enchantment function", execute);
            return;
        }
        IslandCommands.routeFencedIslandBody(runtime, owner, "enchantment function " + function.id(), () -> {
            IslandFunctionScope.runUnscoped(execute);
            return true;
        });
    }

    /** Maps each {@code run_function} target to its "enchantment slot" sites for {@code /fabrolia functions plan}. */
    public static Map<Identifier, List<String>> functionSites(
            Iterable<? extends Map.Entry<Identifier, Enchantment>> enchantments) {
        LinkedHashMap<Identifier, List<String>> out = new LinkedHashMap<>();
        for (Map.Entry<Identifier, Enchantment> e : enchantments) {
            for (TypedDataComponent<?> component : e.getValue().effects()) {
                Identifier slot = BuiltInRegistries.ENCHANTMENT_EFFECT_COMPONENT_TYPE.getKey(component.type());
                String site = e.getKey() + " " + (slot == null ? "?" : slot.getPath());
                collectFunctions(component.value(), site, out);
            }
        }
        return out;
    }

    private static void collectFunctions(Object effect, String site, Map<Identifier, List<String>> out) {
        switch (effect) {
            case RunFunction run -> {
                List<String> sites = out.computeIfAbsent(run.function(), k -> new ArrayList<>());
                if (!sites.contains(site)) sites.add(site);
            }
            case List<?> list -> {
                for (Object element : list) collectFunctions(element, site, out);
            }
            case ConditionalEffect<?> conditional -> collectFunctions(conditional.effect(), site, out);
            case TargetedConditionalEffect<?> targeted -> collectFunctions(targeted.effect(), site, out);
            case AllOf.EntityEffects all -> collectFunctions(all.effects(), site, out);
            case AllOf.LocationBasedEffects all -> collectFunctions(all.effects(), site, out);
            case null, default -> { }
        }
    }
}
