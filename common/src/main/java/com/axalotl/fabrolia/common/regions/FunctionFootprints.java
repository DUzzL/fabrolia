package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.regions.FunctionFootprint.Key;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.minecraft.commands.arguments.MessageArgument;
import net.minecraft.core.UUIDUtil;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.contents.NbtContents;
import net.minecraft.network.chat.contents.ScoreContents;
import net.minecraft.network.chat.contents.SelectorContents;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.network.chat.contents.data.BlockDataSource;
import net.minecraft.network.chat.contents.data.EntityDataSource;
import net.minecraft.network.chat.contents.data.StorageDataSource;
import net.minecraft.resources.Identifier;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.axalotl.fabrolia.common.regions.FunctionFootprint.*;

/**
 * Collects the {@link FunctionFootprint} of functions and of single root lines, calls included. It errs towards more:
 * a macro, a command of another mod or an unknown condition touches everything.
 */
final class FunctionFootprints {

    /** An entity or a block this close to an entity is on its island: the cells of two islands never touch. */
    private static final int SAME_ISLAND = 128;
    /** These lead to another command: a stage of their own, and the next one has no name. */
    private static final Set<String> ALIASES = Set.of("tp", "xp", "tell", "w", "tm");

    /**
     * Where a command runs: the type of {@code @s} ({@code *}: any), and whether {@code @s} and the position are on
     * the island of the entity the root line runs for.
     */
    private record Place(String type, boolean self, boolean here) {
        static final Place MAIN = new Place(ANY, false, false);
    }

    private record Call(Identifier function, Place place) {}

    /** One line or function without its calls. */
    private static final class Own {
        final FunctionFootprint touched = new FunctionFootprint();
        final Set<Call> calls = new LinkedHashSet<>();
    }

    /** In the text of a macro: a tag for somebody, a call, a command that is a variable itself, another {@code @s}. */
    private static final Pattern MACRO_TAG = Pattern.compile("\\btag (.+?) add (\\S+)"),
            MACRO_CALL = Pattern.compile("\\bfunction (\\S+)"),
            MACRO_COMMAND = Pattern.compile("^\\$\\$\\(|\\brun \\$\\("),
            MACRO_SELF = Pattern.compile("\\b(as|on|summon) "),
            OF_MOBS = Pattern.compile("\\btype=(?!!|#|\\$|(minecraft:)?player\\b)");

    private final FunctionPlanner.Sources sources;
    private final Map<Call, Own> known = new HashMap<>();
    private Set<Key> scratch;

    FunctionFootprints(FunctionPlanner.Sources sources) {
        this.sources = sources;
    }

    /** The function as Main runs it. */
    FunctionFootprint of(Identifier function) {
        Own own = new Own();
        own.calls.add(new Call(function, Place.MAIN));
        return withCalls(own);
    }

    /** The conditions of one root line, its command, and all together. */
    record RootLine(List<FunctionFootprint> conditions, FunctionFootprint command, FunctionFootprint whole) {
        private static final Key BLOCK = new Key(BLOCKS, ANY);

        /**
         * Vanilla takes one condition after the other for all entities, and then runs the command for the first of
         * them. An island that comes later must not find what a later part has changed already. A condition can change
         * something as well: a called function, a summon. What one and the same part does for several entities hangs on
         * their order alone.
         *
         * @return what stands against running the line island by island, or null
         */
        String dependsOnItself(Set<Key> scratch) {
            // The blocks beside an entity are not those at a fixed place, and code nobody can look into says nothing.
            Set<Key> ignored = new HashSet<>(scratch);
            ignored.add(BLOCK);
            ignored.add(Key.EVERYTHING);
            for (int i = 0; i < conditions.size(); i++) {
                FunctionFootprint condition = conditions.get(i);
                if (sameBlocks(condition, command)) return "it changes blocks that both its condition and its command use";
                String why = condition.farDependsOn(command, ignored);
                if (why != null) return "its condition " + why + " its command";
                why = command.farDependsOn(condition, ignored);
                if (why != null) return "its command " + why + " its condition";
                for (FunctionFootprint later : conditions.subList(i + 1, conditions.size())) {
                    if (sameBlocks(condition, later)) return "it changes blocks that two of its conditions use";
                    why = later.farDependsOn(condition, ignored);
                    if (why == null) why = condition.farDependsOn(later, ignored);
                    if (why != null) return "its condition " + why + " its conditions";
                }
            }
            return null;
        }

        private static boolean sameBlocks(FunctionFootprint a, FunctionFootprint b) {
            boolean changes = a.farWrites.contains(BLOCK), others = b.farWrites.contains(BLOCK);
            return changes && (others || b.farReads.contains(BLOCK)) || others && a.farReads.contains(BLOCK);
        }
    }

    /** One root line, run for the entities its stage {@code fanOut} selects. */
    RootLine of(FunctionIR.Line line, int fanOut) {
        List<Own> conditions = new ArrayList<>();
        Supplier<Own> condition = () -> {
            conditions.add(new Own());
            return conditions.getLast();
        };
        Own command = new Own();
        List<FunctionIR.Stage> stages = line.stages();
        Place place = Place.MAIN;
        for (int i = 0; i < fanOut; i++) place = modifier(stages.get(i), place, condition.get());
        // The entity itself is what the head runs the line for.
        Place entity = select(stages.get(fanOut).arg("targets").text(), new Place(ANY, true, true), condition.get().touched, true);
        stages(stages, fanOut + 1, new Place(entity.type, true, false), condition, command);
        List<FunctionFootprint> first = new ArrayList<>();
        for (Own own : conditions) first.add(withCalls(own));
        FunctionFootprint second = withCalls(command), whole = new FunctionFootprint();
        first.forEach(whole::addAll);
        whole.addAll(second);
        return new RootLine(first, second, whole);
    }

    private FunctionFootprint withCalls(Own root) {
        FunctionFootprint all = new FunctionFootprint();
        all.addAll(root.touched);
        Set<Call> seen = new HashSet<>(root.calls);
        ArrayDeque<Call> open = new ArrayDeque<>(root.calls);
        while (!open.isEmpty()) {
            Own own = own(open.poll());
            all.addAll(own.touched);
            for (Call call : own.calls) if (seen.add(call)) open.add(call);
        }
        return all;
    }

    private Own own(Call call) {
        Own own = known.get(call);
        if (own != null) return own;
        Own one = new Own();
        FunctionIR.Function ir = sources.ir(call.function);
        if (ir == null || ir.macro()) {
            one.touched.everything();
            if (ir != null && given != null) macro(ir.text(), call.place, one);
        } else {
            for (FunctionIR.Line line : ir.lines()) stages(line.stages(), 0, call.place, () -> one, one);
        }
        known.put(call, one);
        reached.add(call.function);
        return one;
    }

    /** What the text of a macro tells about the tags that it gives to players, and the functions that it calls. */
    private void macro(List<String> text, Place at, Own own) {
        for (String line : text) {
            boolean same = !MACRO_SELF.matcher(line).find();
            if (MACRO_COMMAND.matcher(line).find()) given.add(ANY);
            Matcher tag = MACRO_TAG.matcher(line);
            if (tag.find() && (same && tag.group(1).startsWith("@s") ? at.type.equals(ANY) || at.type.equals(PLAYER)
                    : !OF_MOBS.matcher(tag.group(1)).find())) {
                given.add(tag.group(2).contains("$(") ? ANY : tag.group(2));
            }
            for (Matcher call = MACRO_CALL.matcher(line); call.find(); ) {
                String name = call.group(1);
                int open = name.indexOf("$(");
                if (open < 0) {
                    call(name, same ? at : Place.MAIN, own);
                    continue;
                }
                String known = name.startsWith("#") || name.lastIndexOf(':', open) < 0 ? "" : name.substring(0, open);
                for (Identifier id : sources.functionIds()) {
                    if (id.toString().startsWith(known)) own.calls.add(new Call(id, same ? at : Place.MAIN));
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // Scratch scores
    // ------------------------------------------------------------------

    /**
     * Scores of fake players that no function takes over from an earlier one: wherever one is read, the same run has
     * set it before. Many packs calculate with the same few of them everywhere; no order hangs on them.
     */
    Set<Key> scratch() {
        if (scratch != null) return scratch;
        Map<Identifier, List<Step>> functions = new HashMap<>();
        Set<Identifier> called = new HashSet<>();
        for (Identifier id : sources.functionIds()) {
            FunctionIR.Function ir = sources.ir(id);
            if (ir == null || ir.macro()) continue;
            List<Step> steps = new ArrayList<>();
            for (FunctionIR.Line line : ir.lines()) {
                Step step = new Step(line, this);
                steps.add(step);
                called.addAll(step.calls);
            }
            functions.put(id, steps);
        }
        Map<Identifier, Set<Key>> sets = new HashMap<>();
        for (Identifier id : functions.keySet()) sets(id, functions, sets);
        Map<Identifier, Set<Key>> takesOver = new HashMap<>();
        for (boolean changed = true; changed; ) {
            changed = false;
            for (Map.Entry<Identifier, List<Step>> function : functions.entrySet()) {
                Set<Key> open = takesOver.computeIfAbsent(function.getKey(), k -> new HashSet<>());
                Set<Key> done = new HashSet<>();
                for (Step step : function.getValue()) {
                    for (Key key : step.reads) if (!done.contains(key)) changed |= open.add(key);
                    for (Identifier callee : step.calls) {
                        for (Key key : takesOver.getOrDefault(callee, Set.of())) {
                            if (!done.contains(key)) changed |= open.add(key);
                        }
                    }
                    step.addSets(done, sets);
                }
            }
        }
        Set<Key> out = new HashSet<>();
        for (List<Step> steps : functions.values()) for (Step step : steps) out.addAll(step.writes);
        // Whatever starts a function starts it with the scores as they are.
        for (Map.Entry<Identifier, Set<Key>> e : takesOver.entrySet()) {
            if (!called.contains(e.getKey()) || startedByItself(e.getKey())) out.removeAll(e.getValue());
        }
        return scratch = out;
    }

    private Set<Identifier> started;

    private boolean startedByItself(Identifier id) {
        if (started == null) {
            started = new HashSet<>(sources.rewards().values());
            started.addAll(sources.enchantmentFunctions().keySet());
            for (String tag : new String[]{"tick", "load"}) {
                List<Identifier> members = sources.tag(Identifier.withDefaultNamespace(tag));
                if (members != null) started.addAll(members);
            }
            for (Identifier function : sources.functionIds()) {
                FunctionIR.Function ir = sources.ir(function);
                if (ir == null) continue;
                for (FunctionIR.Line line : ir.lines()) {
                    for (FunctionPlanner.Timer timer : FunctionPlanner.timers(line)) {
                        started.addAll(FunctionPlanner.members(sources, timer.target()));
                    }
                }
            }
        }
        return started.contains(id);
    }

    /** The scores a function has set in any case when it is through. */
    private static Set<Key> sets(Identifier id, Map<Identifier, List<Step>> functions, Map<Identifier, Set<Key>> known) {
        Set<Key> out = known.get(id);
        if (out != null) return out;
        known.put(id, Set.of());        // a cycle promises nothing
        out = new HashSet<>();
        for (Step step : functions.getOrDefault(id, List.of())) {
            if (step.mayReturn) break;
            if (step.unconditional) for (Identifier callee : step.calls) sets(callee, functions, known);
            step.addSets(out, known);
        }
        known.put(id, out);
        return out;
    }

    /** One line as {@link #scratch} sees it. */
    private static final class Step {
        final Set<Key> reads = new HashSet<>();
        final Set<Key> writes = new HashSet<>();
        final Set<Key> sets = new HashSet<>();
        final List<Identifier> calls = new ArrayList<>();
        final boolean unconditional;
        final boolean mayReturn;

        Step(FunctionIR.Line line, FunctionFootprints footprints) {
            Own own = new Own();
            footprints.stages(line.stages(), 0, Place.MAIN, () -> own, own);
            for (Key key : own.touched.reads) if (key.family().equals(FAKE)) reads.add(key);
            for (Key key : own.touched.writes) if (key.family().equals(FAKE)) writes.add(key);
            for (Call call : own.calls) calls.add(call.function);
            boolean always = true, returns = false;
            for (FunctionIR.Stage stage : line.stages()) {
                returns |= stage.head().equals("return");
                always &= stage.executable() || stage.head().equals("store") || stage.head().equals("run");
            }
            FunctionIR.Stage command = line.stages().getLast();
            // The reward function of a granted advancement may have run before, and does not run again.
            unconditional = always && !command.head().equals("advancement");
            mayReturn = returns;
            if (!always) return;
            List<String> lits = command.literals();
            if (lits.size() > 2 && lits.get(0).equals("scoreboard") && lits.get(1).equals("players")) {
                FunctionIR.Node operation = command.arg("operation");
                if (lits.get(2).equals("set")) {
                    addFake(command.arg("targets"), command.arg("objective"));
                } else if (operation != null && operation.text().equals("=")) {
                    addFake(command.arg("targets"), command.arg("targetObjective"));
                }
            }
            // A function without a return value stores nothing.
            if (command.head().equals("function")) return;
            for (FunctionIR.Stage stage : line.stages()) {
                if (stage.head().equals("store") && stage.hasLiteral("score")) {
                    addFake(stage.arg("targets"), stage.arg("objective"));
                }
            }
        }

        private void addFake(FunctionIR.Node holder, FunctionIR.Node objective) {
            if (holder != null && objective != null && !holder.text().startsWith("@") && !holder.text().equals(ANY)) {
                sets.add(fake(holder.text(), objective.text()));
            }
        }

        void addSets(Set<Key> done, Map<Identifier, Set<Key>> sets) {
            done.addAll(this.sets);
            if (unconditional) for (Identifier callee : calls) done.addAll(sets.getOrDefault(callee, Set.of()));
        }
    }

    private static Key fake(String holder, String objective) {
        return new Key(FAKE, holder.equals(ANY) ? ANY : holder + " " + objective);
    }

    // ------------------------------------------------------------------
    // Stages
    // ------------------------------------------------------------------

    /** {@code condition}: what the next stage before the command goes to. */
    private void stages(List<FunctionIR.Stage> stages, int from, Place place, Supplier<Own> condition, Own command) {
        String alias = null;
        for (int i = from; i < stages.size(); i++) {
            FunctionIR.Stage stage = stages.get(i);
            if (stage.executable()) command(alias == null ? stage.head() : alias, stage, place, command);
            else if (ALIASES.contains(stage.head())) alias = stage.head();
            // The result is stored when the command has run.
            else place = modifier(stage, place, stage.head().equals("store") ? command : condition.get());
        }
    }

    private Place modifier(FunctionIR.Stage s, Place at, Own own) {
        FunctionFootprint f = own.touched;
        switch (s.head()) {
            case "run", "align", "anchored", "return" -> {
                return at;
            }
            case "as" -> {
                Place entity = select(s.arg("targets"), at, f);
                return new Place(entity.type, entity.self, at.here);
            }
            case "at" -> {
                return new Place(at.type, at.self, standing(s.arg("targets"), at, f));
            }
            case "positioned" -> {
                if (s.hasLiteral("as")) return new Place(at.type, at.self, standing(s.arg("targets"), at, f));
                if (s.hasLiteral("over")) f.read(at.here, BLOCKS, ANY);
                else return new Place(at.type, at.self, near(s.arg("pos"), at));
                return at;
            }
            case "rotated", "facing" -> {
                if (s.arg("targets") != null) standing(s.arg("targets"), at, f);
                return at;
            }
            case "in" -> {
                return new Place(at.type, at.self, false);
            }
            case "on" -> {
                f.read(at.self, DATA, at.type);
                boolean together = s.hasLiteral("vehicle") || s.hasLiteral("passengers") || s.hasLiteral("controller")
                        || s.hasLiteral("leasher");
                return new Place(ANY, at.self && together, at.here);
            }
            case "summon" -> {
                String type = idOf(s.arg("entity"));
                f.write(at.here, EXISTENCE, type);
                return new Place(type, at.here, at.here);
            }
            case "if", "unless" -> {
                condition(s, at, own);
                return at;
            }
            case "store" -> {
                store(s, at, f);
                return at;
            }
            default -> {
                f.everything();
                return Place.MAIN;
            }
        }
    }

    private void condition(FunctionIR.Stage s, Place at, Own own) {
        FunctionFootprint f = own.touched;
        List<String> lits = s.literals();
        switch (lits.size() > 1 ? lits.get(1) : "") {
            case "entity" -> select(s.arg("entities"), at, f);
            case "score" -> {
                score(s.arg("target"), s.arg("targetObjective"), at, f, true, false);
                if (s.arg("source") != null) score(s.arg("source"), s.arg("sourceObjective"), at, f, true, false);
            }
            case "predicate" -> predicate(textOf(s.arg("predicate")), at, f);
            case "data" -> {
                String type = lits.size() > 2 ? lits.get(2) : "";
                // It hangs on what the path names alone, even where that has to match the whole entity.
                if (type.equals("entity")) nbt(textOf(s.arg("path")), select(s.arg("source"), at, f), f, false);
                else data(type, s, "source", "path", at, f, false);
            }
            case "items", "slots" -> {
                if (s.hasLiteral("block")) {
                    f.read(near(s.arg("source"), at), BLOCKS, ANY);
                } else {
                    Place entity = select(s.arg("source"), at, f);
                    f.read(entity.self, INVENTORY, entity.type);
                }
            }
            case "function" -> call(textOf(s.arg("name")), at, own);
            case "block", "biome", "loaded" -> f.read(near(s.arg("pos"), at), BLOCKS, ANY);
            case "blocks" -> f.read(near(s.arg("start"), at) && near(s.arg("end"), at) && near(s.arg("destination"), at),
                    BLOCKS, ANY);
            case "stopwatch" -> f.read(false, WORLD, "stopwatch");
            case "dimension" -> { }
            default -> f.everything();
        }
    }

    private void store(FunctionIR.Stage s, Place at, FunctionFootprint f) {
        List<String> lits = s.literals();
        String type = lits.size() > 2 ? lits.get(2) : "";
        switch (type) {
            case "score" -> score(s.arg("targets"), s.arg("objective"), at, f, false, true);
            case "bossbar" -> f.write(false, WORLD, "bossbar");
            default -> data(type, s, "target", "path", at, f, true);
        }
    }

    // ------------------------------------------------------------------
    // Commands
    // ------------------------------------------------------------------

    private void command(String name, FunctionIR.Stage s, Place at, Own own) {
        FunctionFootprint f = own.touched;
        List<String> lits = s.literals();
        // What every selector and every text of the command looks at.
        for (FunctionIR.Node node : s.nodes()) {
            if (node.literal()) continue;
            if (FunctionIR.selectorOf(node) != null) select(node, at, f);
            else if (node.value() instanceof Component text) text(text, at, f, 0);
            else if (node.value() instanceof MessageArgument.Message && node.text().contains("@")) {
                f.read(false, EXISTENCE, ANY);
            }
        }
        FunctionIR.Node targets = s.arg("targets") != null ? s.arg("targets") : s.arg("target");
        switch (name) {
            case "if", "unless" -> condition(s, at, own);
            case "function" -> call(textOf(s.arg("name")), at, own);
            case "return", "schedule", "tellraw", "title", "playsound", "stopsound", "particle", "say", "me", "msg",
                 "tell", "w", "teammsg", "tm", "dialog", "swing", "locate", "seed", "list", "help", "posteffect" -> { }
            case "scoreboard" -> scoreboard(s, lits, at, f);
            case "tag" -> {
                Place who = select(targets, at, f);
                if (s.arg("name") != null) f.write(who.self, TAG, textOf(s.arg("name")));
                if (given != null && s.hasLiteral("add") && (who.type.equals(ANY) || who.type.equals(PLAYER))) {
                    given.add(textOf(s.arg("name")));
                }
            }
            case "team" -> {
                FunctionIR.Node members = s.arg("members");
                boolean self = members == null ? s.hasLiteral("join") && at.self
                        : members.text().startsWith("@") && select(members, at, f).self;
                if (!s.hasLiteral("list")) f.write(self, TEAM, ANY);
            }
            case "trigger" -> f.write(at.self, SCORE, textOf(s.arg("objective")));
            case "advancement" -> {
                Place who = select(targets, at, f);
                String only = s.hasLiteral("only") ? textOf(s.arg("advancement")) : ANY;
                f.write(who.self, ADVANCEMENT, only);
                if (s.hasLiteral("grant")) rewards(only, new Place(PLAYER, who.self, who.self), own);
            }
            case "clear", "give", "enchant" -> entity(INVENTORY, targets, at, f, true);
            case "item" -> {
                container(lits.get(2), targets, at, f, true);
                if (s.arg("source") != null) container(lits.getLast(), s.arg("source"), at, f, false);
            }
            case "effect" -> {
                entity(EFFECTS, targets, at, f, true);
                entity(HEALTH, targets, at, f, true);
            }
            case "damage" -> {
                entity(HEALTH, targets, at, f, true);
                entity(EXISTENCE, targets, at, f, true);
            }
            case "xp", "experience" -> entity(EXPERIENCE, targets, at, f, !s.hasLiteral("query"));
            case "attribute" -> entity(ATTRIBUTE, targets, at, f, !s.hasLiteral("get"));
            case "gamemode" -> entity(GAME_MODE, targets, at, f, true);
            case "recipe" -> entity(RECIPES, targets, at, f, true);
            case "spawnpoint" -> entity(SPAWN_POINT, targets, at, f, true);
            case "tp", "teleport", "rotate", "spreadplayers" -> entity(POSITION, targets, at, f, true);
            case "spectate" -> entity(POSITION, s.arg("player"), at, f, true);
            case "ride" -> {
                for (FunctionIR.Node one : new FunctionIR.Node[]{targets, s.arg("vehicle")}) {
                    if (one == null) continue;
                    entity(POSITION, one, at, f, true);
                    entity(DATA, one, at, f, true);
                }
            }
            case "kill" -> {
                entity(EXISTENCE, targets, at, f, true);
                entity(HEALTH, targets, at, f, true);
            }
            case "summon" -> f.write(s.arg("pos") == null ? at.here : near(s.arg("pos"), at), EXISTENCE,
                    textOf(s.arg("nbt")).contains("Passengers") ? ANY : idOf(s.arg("entity")));
            case "data" -> {
                boolean writes = !s.hasLiteral("get");
                data(lits.size() > 2 ? lits.get(2) : "", s, "target", writes ? "targetPath" : "path", at, f, writes);
                int from = Math.max(lits.indexOf("from"), lits.indexOf("string"));
                if (from >= 0 && from + 1 < lits.size()) data(lits.get(from + 1), s, "source", "sourcePath", at, f, false);
                if (s.hasLiteral("compute")) f.read(false, ANY, ANY);
            }
            case "setblock", "fill", "fillbiome", "clone", "place" -> {
                boolean near = true;
                for (String corner : new String[]{"pos", "from", "to", "begin", "end", "destination", "position"}) {
                    if (s.arg(corner) != null) near &= near(s.arg(corner), at);
                }
                if (name.equals("place") && s.arg("pos") == null && s.arg("position") == null) near = at.here;
                // A structure has no size here; a clone can lead to another level.
                near &= !s.hasLiteral("structure") && !s.hasLiteral("jigsaw") && s.arg("sourceDimension") == null
                        && s.arg("targetDimension") == null;
                f.write(near, BLOCKS, ANY);
                if (s.hasLiteral("destroy")) f.write(near, EXISTENCE, "minecraft:item");
                if (name.equals("place")) f.write(near, EXISTENCE, ANY);
            }
            case "loot" -> loot(s, at, f);
            case "random" -> {
                if (s.arg("sequence") != null || s.hasLiteral("reset")) world(s, f, true);
            }
            case "time", "worldborder", "forceload", "stopwatch" ->
                    world(s, f, !s.hasLiteral("query") && !s.hasLiteral("get"));
            case "bossbar" -> world(s, f, !s.hasLiteral("get") && !s.hasLiteral("list"));
            case "gamerule" -> world(s, f, s.arg("value") != null);
            case "difficulty" -> world(s, f, lits.size() > 1);
            case "weather", "defaultgamemode", "setworldspawn", "waypoint" -> world(s, f, true);
            default -> f.everything();
        }
    }

    private static void world(FunctionIR.Stage s, FunctionFootprint f, boolean write) {
        if (write) f.write(false, WORLD, s.head());
        else f.read(false, WORLD, s.head());
    }

    private void loot(FunctionIR.Stage s, Place at, FunctionFootprint f) {
        if (s.hasLiteral("give")) {
            entity(INVENTORY, s.arg("players"), at, f, true);
        } else if (s.arg("entities") != null) {
            entity(INVENTORY, s.arg("entities"), at, f, true);
        } else if (s.hasLiteral("spawn")) {
            f.write(near(s.arg("targetPos"), at), EXISTENCE, "minecraft:item");
        } else {
            f.write(near(s.arg("targetPos"), at), BLOCKS, ANY);
        }
        if (s.arg("target") != null) entity(DATA, s.arg("target"), at, f, false);
        if (s.hasLiteral("mine")) f.read(near(s.arg("pos"), at), BLOCKS, ANY);
    }

    private void scoreboard(FunctionIR.Stage s, List<String> lits, Place at, FunctionFootprint f) {
        String what = lits.size() > 2 ? lits.get(2) : "";
        if (lits.size() > 1 && lits.get(1).equals("objectives")) {
            if (what.equals("add") || what.equals("remove")) {
                f.write(false, SCORE, textOf(s.arg("objective")));
                f.write(false, FAKE, ANY);
            }
            return;
        }
        FunctionIR.Node targets = s.arg("targets") != null ? s.arg("targets") : s.arg("target");
        switch (what) {
            case "set", "enable" -> score(targets, s.arg("objective"), at, f, false, true);
            case "add", "remove" -> score(targets, s.arg("objective"), at, f, true, true);
            case "reset" -> score(targets, s.arg("objective"), at, f, false, true);
            case "get" -> score(targets, s.arg("objective"), at, f, true, false);
            case "operation" -> {
                String operation = textOf(s.arg("operation"));
                score(targets, s.arg("targetObjective"), at, f, !operation.equals("="), true);
                score(s.arg("source"), s.arg("sourceObjective"), at, f, true, operation.equals("><"));
            }
            case "list", "display" -> { }
            default -> f.everything();
        }
    }

    /** A score of {@code holder}: a selector, every holder, or a name, which can be a fake player's, a player's or a UUID. */
    private void score(FunctionIR.Node holder, FunctionIR.Node objective, Place at, FunctionFootprint f,
                       boolean read, boolean write) {
        String name = objective == null ? ANY : objective.text();
        String who = textOf(holder);
        if (who.startsWith("@")) {
            Place entity = select(who, at, f, false);
            if (read) f.read(entity.self, SCORE, name);
            if (write) f.write(entity.self, SCORE, name);
            return;
        }
        Key key = objective == null ? new Key(FAKE, ANY) : fake(who, name);
        if (read) f.read(false, key.family(), key.name());
        if (write) f.write(false, key.family(), key.name());
        if (who.matches("\\w{1,16}|\\*") || CommandState.looksLikeUuid(who)) {
            if (read) f.read(false, SCORE, name);
            if (write) f.write(false, SCORE, name);
        }
    }

    /** {@code storage}, {@code entity} or {@code block} data, as {@code data} and {@code store} name it. */
    private void data(String type, FunctionIR.Stage s, String target, String path, Place at, FunctionFootprint f,
                      boolean write) {
        switch (type) {
            case "storage" -> {
                String id = textOf(s.arg(target));
                if (write) f.write(false, STORAGE, id);
                else f.read(false, STORAGE, id);
            }
            case "entity" -> {
                String where = textOf(s.arg(path));
                // A path that begins with {…} means the entity itself, whatever it has to match.
                nbt(where.startsWith("{") ? "" : where + textOf(s.arg("nbt")), select(s.arg(target), at, f), f, write);
            }
            case "block" -> container(type, s.arg(target), at, f, write);
            default -> f.everything();
        }
    }

    /** The items of a {@code block} or an {@code entity}. */
    private void container(String type, FunctionIR.Node who, Place at, FunctionFootprint f, boolean write) {
        if (!type.equals("block")) entity(INVENTORY, who, at, f, write);
        else if (write) f.write(near(who, at), BLOCKS, ANY);
        else f.read(near(who, at), BLOCKS, ANY);
    }

    /** Entity data by the text that names it: a path, a tag to merge or compare, or empty for all of it. */
    private static void nbt(String text, Place entity, FunctionFootprint f, boolean write) {
        boolean all = text.isEmpty();
        boolean moves = all || text.contains("Pos") || text.contains("Motion") || text.contains("Rotation");
        boolean tags = all || text.contains("Tags");
        if (write) {
            f.write(entity.self, DATA, entity.type);
            if (all || text.contains("Team")) f.write(entity.self, TEAM, ANY);
            if (moves) f.write(entity.self, POSITION, entity.type);
            if (tags) f.write(entity.self, TAG, ANY);
        } else {
            f.read(entity.self, DATA, entity.type);
            if (moves) f.read(entity.self, POSITION, entity.type);
            if (tags) f.read(entity.self, TAG, ANY);
        }
    }

    /** One kind of state of the selected entities; without a selector the command means {@code @s}. */
    private void entity(String family, FunctionIR.Node targets, Place at, FunctionFootprint f, boolean write) {
        Place who = targets == null ? at : select(targets, at, f);
        if (write) f.write(who.self, family, who.type);
        else f.read(who.self, family, who.type);
    }

    /** The reward functions of what a line grants; {@code *}: of any advancement. */
    private void rewards(String advancement, Place player, Own own) {
        Identifier only = Identifier.tryParse(advancement);
        sources.rewards().forEach((id, function) -> {
            if (only == null || only.equals(id)) own.calls.add(new Call(function, player));
        });
    }

    private void call(String name, Place at, Own own) {
        boolean tag = name.startsWith("#");
        Identifier id = Identifier.tryParse(tag ? name.substring(1) : name);
        List<Identifier> members = id == null ? null : tag ? sources.tag(id) : List.of(id);
        if (members == null) {
            own.touched.everything();
            return;
        }
        for (Identifier member : members) own.calls.add(new Call(member, at));
    }

    // ------------------------------------------------------------------
    // Selectors, positions, texts, predicates
    // ------------------------------------------------------------------

    private Place select(FunctionIR.Node node, Place at, FunctionFootprint f) {
        return node == null ? Place.MAIN : select(node.text(), at, f, false);
    }

    /** Reads where the selected entities stand. Whether that is on the island. */
    private boolean standing(FunctionIR.Node node, Place at, FunctionFootprint f) {
        Place entity = select(node, at, f);
        f.read(entity.self, POSITION, entity.type);
        return entity.self;
    }

    /** Reads what the selector looks at. The place of the entities it finds; {@code own}: they are the line's own. */
    private Place select(String text, Place at, FunctionFootprint f, boolean own) {
        FunctionSelectorOptions options = FunctionSelectorOptions.parse(text);
        char kind = options.kind();
        String type = switch (kind) {
            case 's' -> at.type;
            case 'a', 'p', 'r' -> PLAYER;
            // A name is a player's, a UUID can be anybody's.
            case '\0' -> {
                String name = FunctionSelectorOptions.unquote(text.trim());
                yield CommandState.looksLikeUuid(name) ? summonedAs(UUID.fromString(name)) : PLAYER;
            }
            default -> ANY;
        };
        for (FunctionSelectorOptions.Option o : options.all("type")) {
            if (!o.negated() && !o.value().startsWith("#")) type = FunctionFootprint.id(o.value());
            else if (type.equals(ANY) && FunctionFootprint.id(o.value()).equals(PLAYER)) type = NO_PLAYER;
        }
        if (type.equals(ANY) && hasMobTag(options)) type = NO_PLAYER;
        boolean near = own || (kind == 's' ? at.self : at.here && bounded(options));
        Place entity = new Place(type, near, near);
        if (kind != 's') f.read(near, EXISTENCE, type);
        if (kind == 'p' || kind == 'n') f.read(near, POSITION, type);
        for (FunctionSelectorOptions.Option o : options.options()) {
            String value = FunctionSelectorOptions.unquote(o.value());
            switch (o.key()) {
                case "tag" -> f.read(near, TAG, value.isEmpty() ? ANY : value);
                case "scores" -> {
                    for (String objective : FunctionSelectorOptions.scoreObjectives(o.value())) {
                        f.read(near, SCORE, objective);
                    }
                }
                case "team" -> f.read(near, TEAM, ANY);
                case "advancements" -> {
                    for (String id : FunctionSelectorOptions.scoreObjectives(o.value())) f.read(near, ADVANCEMENT, id);
                }
                case "predicate" -> predicate(value, entity, f);
                case "nbt" -> nbt(o.value(), entity, f, false);
                case "gamemode" -> f.read(near, GAME_MODE, type);
                case "level" -> f.read(near, EXPERIENCE, type);
                case "name" -> {
                    if (!type.equals(PLAYER)) f.read(near, DATA, type);
                }
                case "distance", "x", "y", "z", "dx", "dy", "dz", "x_rotation", "y_rotation", "sort" ->
                        f.read(near, POSITION, type);
                case "type", "limit" -> { }
                default -> f.read(false, ANY, ANY);
            }
        }
        return entity;
    }

    /** Packs mark their mobs and markers by a tag and often leave the type out of the selector. */
    private boolean hasMobTag(FunctionSelectorOptions options) {
        if (given != null || playerTags().contains(ANY)) return false;
        for (FunctionSelectorOptions.Option o : options.all("tag")) {
            String tag = FunctionSelectorOptions.unquote(o.value());
            if (!o.negated() && !tag.isEmpty() && !playerTags().contains(tag)) return true;
        }
        return false;
    }

    /** What a walk through all functions collects for {@link #playerTags}; null in any other use. */
    private Set<String> given;
    private final Set<Identifier> reached = new HashSet<>();
    private Set<String> playerTags;

    /** The tags that some function may give to a player; {@code *}: any. */
    private Set<String> playerTags() {
        if (playerTags != null) return playerTags;
        FunctionFootprints calls = new FunctionFootprints(sources), walk = new FunctionFootprints(sources);
        calls.given = new HashSet<>();
        walk.given = new HashSet<>();
        Set<Identifier> called = new HashSet<>();
        for (Identifier id : sources.functionIds()) {
            for (Call call : calls.own(new Call(id, Place.MAIN)).calls) {
                if (!call.function.equals(id)) called.add(call.function);
            }
        }
        // A called function knows from its callers for whom it runs. For all others that can be anybody.
        Own starts = new Own();
        for (Identifier id : sources.functionIds()) {
            if (!called.contains(id) || startedByItself(id)) starts.calls.add(new Call(id, Place.MAIN));
        }
        walk.withCalls(starts);
        // Functions that only call each other start with one of them.
        for (Identifier id : sources.functionIds()) {
            if (walk.reached.contains(id)) continue;
            Own start = new Own();
            start.calls.add(new Call(id, Place.MAIN));
            walk.withCalls(start);
        }
        return playerTags = walk.given;
    }

    private Map<UUID, String> summoned;

    /**
     * Packs give their one helper entity a fixed UUID and find it by that.
     *
     * @return the type a function summons with this UUID, {@code *} if none does
     */
    private String summonedAs(UUID id) {
        if (summoned == null) {
            summoned = new HashMap<>();
            for (Identifier function : sources.functionIds()) {
                FunctionIR.Function ir = sources.ir(function);
                if (ir == null) continue;
                for (FunctionIR.Line line : ir.lines()) {
                    FunctionIR.Stage s = line.stages().getLast();
                    if (s.head().equals("summon") && s.arg("nbt") != null && s.arg("nbt").value() instanceof CompoundTag nbt) {
                        addSummoned(idOf(s.arg("entity")), nbt);
                    }
                }
            }
        }
        return summoned.getOrDefault(id, ANY);
    }

    private void addSummoned(String type, CompoundTag nbt) {
        nbt.read("UUID", UUIDUtil.CODEC).ifPresent(id -> summoned.merge(id, type, (a, b) -> a.equals(b) ? a : ANY));
        nbt.getListOrEmpty("Passengers").compoundStream()
                .forEach(rider -> addSummoned(FunctionFootprint.id(rider.getStringOr("id", ANY)), rider));
    }

    /** The selector cannot reach farther than {@link #SAME_ISLAND} from where it is used. */
    private static boolean bounded(FunctionSelectorOptions options) {
        if (options.has("x") || options.has("z")) return false;
        for (FunctionSelectorOptions.Option o : options.all("distance")) {
            int dots = o.value().indexOf("..");
            if (within(dots < 0 ? o.value() : o.value().substring(dots + 2))) return true;
        }
        // One of them gives the box its shape, the others are 0 then.
        boolean box = options.has("dx") || options.has("dy") || options.has("dz");
        for (String side : new String[]{"dx", "dz"}) {
            for (FunctionSelectorOptions.Option o : options.all(side)) box &= within(o.value());
        }
        return box;
    }

    private static boolean within(String blocks) {
        try {
            return Math.abs(Double.parseDouble(blocks)) <= SAME_ISLAND;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    /** Whether a position is on the island: relative, and not far away. The height does not matter. */
    private static boolean near(FunctionIR.Node pos, Place at) {
        if (pos == null || !at.here) return false;
        String[] parts = pos.text().trim().split("\\s+");
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i];
            if (part.isEmpty()) return false;
            boolean relative = part.charAt(0) == '~' || part.charAt(0) == '^';
            boolean height = parts.length == 3 && i == 1 && part.charAt(0) != '^';
            if (!height && (!relative || part.length() > 1 && !within(part.substring(1)))) return false;
        }
        return true;
    }

    private void text(Component text, Place at, FunctionFootprint f, int depth) {
        if (depth > 32) {
            f.read(false, ANY, ANY);
            return;
        }
        switch (text.getContents()) {
            case ScoreContents score -> score.name().ifLeft(selector -> {
                f.read(select(selector.source(), at, f, false).self, SCORE, score.objective());
            }).ifRight(name -> {
                if (name.equals(ANY)) f.read(false, SCORE, score.objective());
                else f.read(false, FAKE, name + " " + score.objective());
            });
            case SelectorContents selector -> select(selector.selector().source(), at, f, false);
            case NbtContents nbt -> {
                switch (nbt.dataSource()) {
                    case StorageDataSource storage -> f.read(false, STORAGE, storage.id().toString());
                    case EntityDataSource entity ->
                            nbt(nbt.nbtPath().source(), select(entity.selector().source(), at, f, false), f, false);
                    case BlockDataSource block -> f.read(false, BLOCKS, ANY);
                    default -> f.read(false, ANY, ANY);
                }
            }
            case TranslatableContents translated -> {
                for (Object arg : translated.getArgs()) if (arg instanceof Component c) text(c, at, f, depth + 1);
            }
            default -> { }
        }
        for (Component sibling : text.getSiblings()) text(sibling, at, f, depth + 1);
        if (text.getStyle().getHoverEvent() instanceof HoverEvent.ShowText hover) text(hover.value(), at, f, depth + 1);
    }

    /** What a predicate looks at, by the words of its JSON. {@link FunctionPredicateEffects} knows its scores. */
    private void predicate(String id, Place at, FunctionFootprint f) {
        FunctionEffects known = new FunctionEffects();
        FunctionPredicateEffects.classify(id, sources::predicate, false, true, known, id);
        if (known.isGlobal()) {
            f.read(false, ANY, ANY);
            return;
        }
        for (String key : known.reads) {
            int colon = key.indexOf(':');
            String name = colon < 0 ? ANY : key.substring(colon + 1);
            switch (colon < 0 ? key : key.substring(0, colon)) {
                case "score" -> f.read(at.self, SCORE, name);
                case "storage" -> f.read(false, STORAGE, name);
                case "team" -> f.read(at.self, TEAM, ANY);
                case "adv" -> f.read(at.self, ADVANCEMENT, name);
                default -> { }
            }
        }
        for (FunctionEffects.FakeScore fake : known.fakeReads) {
            f.read(false, FAKE, fake.holder() + " " + fake.objective());
        }
        for (String json : texts(id, new LinkedHashSet<>())) {
            if (json.contains("entity_properties")) {
                f.read(at.self, DATA, at.type);
                if (json.contains("Tags")) f.read(at.self, TAG, ANY);
                f.read(at.self, POSITION, at.type);
            }
            if (json.contains("location")) {
                f.read(at.here || at.self, BLOCKS, ANY);
                f.read(at.self, POSITION, at.type);
            }
            if (json.contains("weather_check")) f.read(false, WORLD, "weather");
            if (json.contains("time_check")) f.read(false, WORLD, "time");
        }
    }

    /** The JSON of a predicate and of the ones it refers to. */
    private Set<String> texts(String id, Set<String> out) {
        JsonElement json = sources.predicate(id.contains(":") ? id : "minecraft:" + id);
        if (json != null && out.add(json.toString())) references(json, out);
        return out;
    }

    private void references(JsonElement json, Set<String> out) {
        if (json.isJsonArray()) {
            for (JsonElement e : json.getAsJsonArray()) references(e, out);
        } else if (json.isJsonObject()) {
            JsonObject o = json.getAsJsonObject();
            JsonElement name = o.get("name");
            if (o.toString().contains("reference") && name != null && name.isJsonPrimitive()) texts(name.getAsString(), out);
            for (Map.Entry<String, JsonElement> e : o.entrySet()) references(e.getValue(), out);
        }
    }

    // ------------------------------------------------------------------

    private static String textOf(FunctionIR.Node node) {
        return node == null ? "" : node.text();
    }

    private static String idOf(FunctionIR.Node node) {
        String text = textOf(node);
        return text.isEmpty() ? ANY : text.contains(":") ? text : "minecraft:" + text;
    }
}
