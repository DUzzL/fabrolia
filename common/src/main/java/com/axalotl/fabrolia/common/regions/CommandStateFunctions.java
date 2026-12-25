package com.axalotl.fabrolia.common.regions;

import net.minecraft.resources.Identifier;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Computes whether a datapack function's entire call closure is pure command state
 * ({@link CommandState#parseLine}, no macros, function tags, blocks, or unknown/non-state callees),
 * so Main can run it under the command-state write lock ({@link CommandState#tryMainFunction}).
 * Recursion is allowed (greatest fixed point); literal holders are rechecked against online players at runtime.
 */
public final class CommandStateFunctions {
    private CommandStateFunctions() {}

    /** Function verdict plus its transitive holders, storages, and max executed storage lines. */
    public record Verdict(boolean ok, String[] holders, String[] storages, long storageLines, String reason) {
        static Verdict reject(String reason) {
            return new Verdict(false, new String[0], new String[0], 0L, reason);
        }
    }

    private record Local(String reason, List<String> holders, List<String> storages, List<String> calls,
                         int storageLines) {}

    static final long STORAGE_LINES_CAP = 1L << 40;

    /**
     * Max distinct holders + storages in one closure; larger closures stay fenced to bound memory and runtime checks.
     */
    static final int CLOSURE_CAP = 512;

    /**
     * Non-recursive worklist + Tarjan SCC computation of command-state verdicts for {@code ids}.
     * Null {@code irOf} rejects that function and all callers.
     */
    public static Map<Identifier, Verdict> compute(Iterable<Identifier> ids,
                                                   Function<Identifier, FunctionIR.Function> irOf) {
        LinkedHashMap<Identifier, Local> locals = new LinkedHashMap<>();
        for (Identifier id : ids) locals.put(id, local(irOf.apply(id)));
        // Parsed callees per function, in call-line order (null: not a valid id).
        HashMap<Identifier, Identifier[]> callees = new HashMap<>();
        HashMap<Identifier, LinkedHashSet<Identifier>> callers = new HashMap<>();
        for (Map.Entry<Identifier, Local> e : locals.entrySet()) {
            List<String> calls = e.getValue().calls();
            Identifier[] out = new Identifier[calls.size()];
            for (int i = 0; i < out.length; i++) {
                out[i] = Identifier.tryParse(calls.get(i));
                if (out[i] != null) callers.computeIfAbsent(out[i], k -> new LinkedHashSet<>()).add(e.getKey());
            }
            callees.put(e.getKey(), out);
        }

        // Greatest fixed point: start from every function whose own lines are command state and
        // drop callers of non-members until nothing changes (worklist over reverse call edges).
        HashSet<Identifier> member = new HashSet<>();
        for (Map.Entry<Identifier, Local> e : locals.entrySet()) {
            if (e.getValue().reason() == null) member.add(e.getKey());
        }
        HashMap<Identifier, String> dropped = new HashMap<>();
        ArrayDeque<Identifier> work = new ArrayDeque<>();
        for (Identifier id : locals.keySet()) {
            if (member.contains(id) && dropIfCallsNonMember(id, locals, callees, member, dropped)) work.add(id);
        }
        while (!work.isEmpty()) {
            LinkedHashSet<Identifier> of = callers.get(work.poll());
            if (of == null) continue;
            for (Identifier caller : of) {
                if (member.contains(caller) && dropIfCallsNonMember(caller, locals, callees, member, dropped)) {
                    work.add(caller);
                }
            }
        }

        // Members call members only; closures per component of the member call graph.
        Components comps = components(locals.keySet(), member, callees);
        int n = comps.count;
        @SuppressWarnings("unchecked")
        LinkedHashSet<String>[] holders = new LinkedHashSet[n];
        @SuppressWarnings("unchecked")
        LinkedHashSet<String>[] storages = new LinkedHashSet[n];
        boolean[] tooLarge = new boolean[n];
        boolean[] cyclic = new boolean[n];
        // Components come out callees first (reverse topological order).
        for (int c = 0; c < n; c++) {
            List<Identifier> members = comps.members.get(c);
            LinkedHashSet<String> h = new LinkedHashSet<>();
            LinkedHashSet<String> s = new LinkedHashSet<>();
            boolean large = false;
            boolean cyc = members.size() > 1;
            for (Identifier id : members) {
                Local l = locals.get(id);
                h.addAll(l.holders());
                s.addAll(l.storages());
            }
            for (Identifier id : members) {
                for (Identifier callee : callees.get(id)) {
                    int d = comps.index.get(callee);
                    if (d == c) { cyc = true; continue; }
                    cyc |= cyclic[d];
                    if (tooLarge[d]) { large = true; continue; }
                    if (!large) { h.addAll(holders[d]); s.addAll(storages[d]); }
                }
                if (!large && h.size() + s.size() > CLOSURE_CAP) large = true;
            }
            cyclic[c] = cyc;
            tooLarge[c] = large;
            if (!large) { holders[c] = h; storages[c] = s; }
        }
        // Storage lines one run executes, for components without a reachable cycle (singletons):
        // every call line counts (saturating).
        long[] storageExec = new long[n];
        for (int c = 0; c < n; c++) {
            if (cyclic[c]) continue;
            Identifier id = comps.members.get(c).get(0);
            long sum = locals.get(id).storageLines();
            for (Identifier callee : callees.get(id)) {
                sum = Math.min(STORAGE_LINES_CAP, sum + storageExec[comps.index.get(callee)]);
            }
            storageExec[c] = sum;
        }

        LinkedHashMap<Identifier, Verdict> out = new LinkedHashMap<>();
        for (Map.Entry<Identifier, Local> e : locals.entrySet()) {
            Identifier id = e.getKey();
            if (!member.contains(id)) {
                String reason = e.getValue().reason();
                out.put(id, Verdict.reject(reason != null ? reason : dropped.getOrDefault(id, "not-member")));
                continue;
            }
            int c = comps.index.get(id);
            if (tooLarge[c]) {
                out.put(id, Verdict.reject("closure-too-large"));
                continue;
            }
            long storageLines = 0L;
            if (!storages[c].isEmpty()) {
                // A loop over storage lines has no static bound on the copies it makes (and an
                // append in it can grow the compound past the bound checked at entry): fenced.
                if (cyclic[c]) {
                    out.put(id, Verdict.reject("storage-loop"));
                    continue;
                }
                storageLines = storageExec[c];
            }
            out.put(id, new Verdict(true, holders[c].toArray(new String[0]), storages[c].toArray(new String[0]),
                    storageLines, "ok"));
        }
        return out;
    }

    /** Drops {@code id} when one of its calls is not a member; the first such call is the reason. */
    private static boolean dropIfCallsNonMember(Identifier id, Map<Identifier, Local> locals,
                                                Map<Identifier, Identifier[]> callees, HashSet<Identifier> member,
                                                HashMap<Identifier, String> dropped) {
        Identifier[] cs = callees.get(id);
        for (int i = 0; i < cs.length; i++) {
            if (cs[i] == null || !member.contains(cs[i])) {
                member.remove(id);
                dropped.put(id, "calls " + locals.get(id).calls().get(i));
                return true;
            }
        }
        return false;
    }

    /** Strongly connected components of the member call graph, callees first. */
    private record Components(int count, HashMap<Identifier, Integer> index, List<List<Identifier>> members) {}

    /** Tarjan's algorithm with an explicit stack (no recursion). */
    private static Components components(Iterable<Identifier> order, HashSet<Identifier> member,
                                         Map<Identifier, Identifier[]> callees) {
        HashMap<Identifier, Integer> discovered = new HashMap<>();
        HashMap<Identifier, Integer> low = new HashMap<>();
        HashMap<Identifier, Integer> index = new HashMap<>();
        ArrayList<List<Identifier>> members = new ArrayList<>();
        ArrayDeque<Identifier> stack = new ArrayDeque<>();
        HashSet<Identifier> onStack = new HashSet<>();
        ArrayDeque<Identifier> frames = new ArrayDeque<>();
        ArrayDeque<int[]> cursors = new ArrayDeque<>();
        int next = 0;
        for (Identifier root : order) {
            if (!member.contains(root) || discovered.containsKey(root)) continue;
            discovered.put(root, next); low.put(root, next); next++;
            stack.push(root); onStack.add(root);
            frames.push(root); cursors.push(new int[] {0});
            while (!frames.isEmpty()) {
                Identifier v = frames.peek();
                int[] cursor = cursors.peek();
                Identifier[] cs = callees.get(v);
                if (cursor[0] < cs.length) {
                    Identifier w = cs[cursor[0]++];
                    if (!discovered.containsKey(w)) {
                        discovered.put(w, next); low.put(w, next); next++;
                        stack.push(w); onStack.add(w);
                        frames.push(w); cursors.push(new int[] {0});
                    } else if (onStack.contains(w)) {
                        low.put(v, Math.min(low.get(v), discovered.get(w)));
                    }
                    continue;
                }
                frames.pop(); cursors.pop();
                if (low.get(v).equals(discovered.get(v))) {
                    ArrayList<Identifier> comp = new ArrayList<>();
                    Identifier w;
                    do {
                        w = stack.pop();
                        onStack.remove(w);
                        index.put(w, members.size());
                        comp.add(w);
                    } while (!w.equals(v));
                    // Discovery order inside the component.
                    Collections.reverse(comp);
                    members.add(comp);
                }
                if (!frames.isEmpty()) {
                    Identifier parent = frames.peek();
                    low.put(parent, Math.min(low.get(parent), low.get(v)));
                }
            }
        }
        return new Components(members.size(), index, members);
    }

    private static Local rejected(String reason) {
        return new Local(reason, List.of(), List.of(), List.of(), 0);
    }

    private static Local local(FunctionIR.Function ir) {
        if (ir == null) return rejected("missing");
        if (ir.macro()) return rejected("macro");
        ArrayList<String> holders = new ArrayList<>();
        ArrayList<String> storages = new ArrayList<>();
        ArrayList<String> calls = new ArrayList<>();
        int storageLines = 0;
        for (FunctionIR.Line line : ir.lines()) {
            CommandState.Plan plan = CommandState.parseLine(line.text());
            if (!plan.ok()) return rejected("L" + line.sourceLine() + ":" + plan.reason());
            if (plan.blockCoords().length != 0) return rejected("L" + line.sourceLine() + ":block");
            holders.addAll(List.of(plan.holders()));
            storages.addAll(List.of(plan.storages()));
            calls.addAll(List.of(plan.calls()));
            if (plan.storages().length != 0) storageLines++;
        }
        return new Local(null, holders, storages, calls, storageLines);
    }
}
