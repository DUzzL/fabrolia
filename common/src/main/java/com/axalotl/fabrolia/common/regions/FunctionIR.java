package com.axalotl.fabrolia.common.regions;

import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.context.ContextChain;
import com.mojang.brigadier.context.ParsedArgument;
import com.mojang.brigadier.context.ParsedCommandNode;
import com.mojang.brigadier.tree.ArgumentCommandNode;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.selector.EntitySelector;
import net.minecraft.commands.execution.UnboundEntryAction;
import net.minecraft.commands.execution.tasks.BuildContexts;
import net.minecraft.commands.functions.CommandFunction;
import net.minecraft.commands.functions.PlainTextFunction;
import net.minecraft.resources.Identifier;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.ObjIntConsumer;
import java.util.stream.IntStream;

/**
 * Structural view of a vanilla-parsed {@link PlainTextFunction}, built on the reload parse thread
 * by walking each entry's {@link ContextChain} stage by stage without re-parsing.
 */
public final class FunctionIR {

    private FunctionIR() {}

    public record Node(String name, boolean literal, String text, Object value) {}

    public record Stage(List<Node> nodes, boolean forked, boolean executable) {
        /** First literal, skipping the leading {@code execute} literal of stage 0. */
        public String head() {
            for (Node n : nodes) {
                if (n.literal() && !"execute".equals(n.name())) return n.name();
            }
            return nodes.isEmpty() ? "" : nodes.getFirst().name();
        }

        public Node arg(String name) {
            for (Node n : nodes) {
                if (!n.literal() && n.name().equals(name)) return n;
            }
            return null;
        }

        public boolean hasLiteral(String name) {
            for (Node n : nodes) {
                if (n.literal() && n.name().equals(name)) return true;
            }
            return false;
        }

        /** Literal names in order, skipping any leading {@code execute}. */
        public List<String> literals() {
            ArrayList<String> out = new ArrayList<>(nodes.size());
            for (Node n : nodes) {
                if (n.literal() && !"execute".equals(n.name())) out.add(n.name());
            }
            return out;
        }
    }

    public record Line(int sourceLine, String text, List<Stage> stages) {}

    /** Macro functions have empty {@code lines} and keep joined raw command {@code text} for hints only. */
    public record Function(Identifier id, boolean macro, List<Line> lines, List<String> text) {
        public Function(Identifier id, boolean macro, List<Line> lines) {
            this(id, macro, lines, List.of());
        }
    }

    @SuppressWarnings("unchecked")
    public static ContextChain<CommandSourceStack> chainOf(UnboundEntryAction<?> entry) {
        if (!(entry instanceof BuildContexts<?> contexts)) {
            throw new IllegalStateException("function entry is not a parsed command: " + entry);
        }
        return (ContextChain<CommandSourceStack>) contexts.command;
    }

    public static Function of(Identifier id, CommandFunction<?> function, List<String> sourceLines) {
        if (!(function instanceof PlainTextFunction<?> plain)) {
            ArrayList<String> text = new ArrayList<>();
            entries(sourceLines, (line, number) -> text.add(line));
            return new Function(id, true, List.of(), List.copyOf(text));
        }
        int[] lineNumbers = entryLineNumbers(sourceLines);
        List<? extends UnboundEntryAction<?>> entries = plain.entries();
        ArrayList<Line> lines = new ArrayList<>(entries.size());
        for (int i = 0; i < entries.size(); i++) {
            UnboundEntryAction<?> entry = entries.get(i);
            int sourceLine = i < lineNumbers.length ? lineNumbers[i] : i + 1;
            lines.add(lineOf(sourceLine, entry));
        }
        return new Function(id, false, List.copyOf(lines));
    }

    private static Line lineOf(int sourceLine, UnboundEntryAction<?> entry) {
        return new Line(sourceLine, entry.toString(), stagesOf(chainOf(entry)));
    }

    /** Modifier stages first, executable stage last. */
    public static List<Stage> stagesOf(ContextChain<CommandSourceStack> chain) {
        ArrayList<Stage> stages = new ArrayList<>(4);
        ContextChain<CommandSourceStack> c = chain;
        while (true) {
            CommandContext<CommandSourceStack> ctx = c.getTopContext();
            boolean executable = c.getStage() == ContextChain.Stage.EXECUTE;
            stages.add(stageOf(ctx, executable));
            if (executable) break;
            c = c.nextStage();
        }
        return List.copyOf(stages);
    }

    private static final Field ARGUMENTS;

    static {
        try {
            ARGUMENTS = CommandContext.class.getDeclaredField("arguments");
            ARGUMENTS.setAccessible(true);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, ParsedArgument<?, ?>> arguments(CommandContext<?> ctx) {
        try {
            return (Map<String, ParsedArgument<?, ?>>) ARGUMENTS.get(ctx);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException("brigadier CommandContext.arguments not readable", e);
        }
    }

    private static Stage stageOf(CommandContext<CommandSourceStack> ctx, boolean executable) {
        List<ParsedCommandNode<CommandSourceStack>> parsed = ctx.getNodes();
        ArrayList<Node> nodes = new ArrayList<>(parsed.size());
        String input = ctx.getInput();
        Map<String, ParsedArgument<?, ?>> args = arguments(ctx);
        for (ParsedCommandNode<CommandSourceStack> p : parsed) {
            String name = p.getNode().getName();
            String text = p.getRange().get(input);
            if (p.getNode() instanceof ArgumentCommandNode<?, ?>) {
                var arg = args.get(name);
                nodes.add(new Node(name, false, text, arg == null ? null : arg.getResult()));
            } else {
                nodes.add(new Node(name, true, text, null));
            }
        }
        return new Stage(List.copyOf(nodes), ctx.isForked(), executable);
    }

    static int[] entryLineNumbers(List<String> sourceLines) {
        IntStream.Builder out = IntStream.builder();
        entries(sourceLines, (line, number) -> out.add(number));
        return out.build().toArray();
    }

    /** Mirrors {@code CommandFunction.fromLines}: skips blank/{@code #} lines and joins trailing backslashes. */
    private static void entries(List<String> sourceLines, ObjIntConsumer<String> entry) {
        for (int i = 0; i < sourceLines.size(); i++) {
            int lineNumber = i + 1;
            String line = sourceLines.get(i).trim();
            while (line.endsWith("\\") && i + 1 < sourceLines.size()) {
                line = line.substring(0, line.length() - 1) + sourceLines.get(++i).trim();
            }
            if (line.isEmpty() || line.charAt(0) == '#') continue;
            entry.accept(line, lineNumber);
        }
    }

    public static EntitySelector selectorOf(Node node) {
        return node != null && node.value() instanceof EntitySelector s ? s : null;
    }
}
