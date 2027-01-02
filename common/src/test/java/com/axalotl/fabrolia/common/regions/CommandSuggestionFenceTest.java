package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.mixin.commands.AttributeCommandSuggestionMixin;
import com.axalotl.fabrolia.common.mixin.commands.ScoreboardCommandSuggestionMixin;
import com.axalotl.fabrolia.common.mixin.commands.TagCommandSuggestionMixin;
import com.axalotl.fabrolia.common.mixin.server.ServerCommandSuggestionsProviderMixin;
import com.axalotl.fabrolia.common.testsupport.TestAsm;
import com.axalotl.fabrolia.common.testsupport.TestUnsafe;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.LiteralMessage;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.exceptions.SimpleCommandExceptionType;
import com.mojang.brigadier.suggestion.Suggestion;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import com.mojang.brigadier.suggestion.Suggestions;
import net.minecraft.SharedConstants;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SuggestionBox;
import net.minecraft.commands.arguments.StringArgument;
import net.minecraft.commands.suggestions.AskServer;
import net.minecraft.commands.suggestions.CustomSuggestion;
import net.minecraft.commands.suggestions.SuggestionContext;
import net.minecraft.commands.suggestions.SuggestionProviders;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.commands.AttributeCommand;
import net.minecraft.server.commands.ScoreboardCommand;
import net.minecraft.server.commands.TagCommand;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.jar.JarFile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Entity-resolving server command suggestions must fence against ticking islands, while name and
 * literal tab completions must stay unfenced.
 */
class CommandSuggestionFenceTest {

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void fencedProviderStaysCompatibleWithSuggestionBoxAndPropagatesSyntaxErrors() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        SuggestionProvider<CommandSourceStack> wrapped = CommandSuggestionFence.fenced(
                SuggestionProviders.serverOnly((server, context, builder) -> {
                    calls.incrementAndGet();
                    builder.suggest("alpha");
                    return builder.buildFuture();
                }));
        assertSame(AskServer.INSTANCE, CustomSuggestion.unwrapOrThrow(wrapped).serializable());

        CommandDispatcher<CommandSourceStack> full = new CommandDispatcher<>();
        full.register(Commands.literal("probe")
                .then(Commands.literal("names")
                        .then(Commands.argument("who", StringArgument.word())))
                .then(Commands.literal("entities")
                        .then(Commands.argument("id", StringArgument.word()).suggests(wrapped))));

        SuggestionBox box = SuggestionBox.fromFullTree(full);
        MinecraftServer server = TestUnsafe.allocate(TestDedicatedServer.class);
        SuggestionContext context = (SuggestionContext) java.lang.reflect.Proxy.newProxyInstance(
                SuggestionContext.class.getClassLoader(),
                new Class<?>[]{SuggestionContext.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "server" -> server;
                    case "permissions" -> net.minecraft.server.permissions.PermissionSet.ALL_PERMISSIONS;
                    default -> null;
                });

        // Literal / name completion never touches the fenced provider.
        Suggestions literal = box.parse("probe ", context).computeSuggestions().join();
        assertEquals(List.of("entities", "names"),
                literal.getList().stream().map(Suggestion::getText).toList());
        assertEquals(0, calls.get());

        // Entity-resolving suggestion runs and returns its exact result.
        Suggestions entity = box.parse("probe entities ", context).computeSuggestions().join();
        assertEquals(List.of("alpha"), entity.getList().stream().map(Suggestion::getText).toList());
        assertEquals(1, calls.get());

        // Checked syntax exceptions propagate unchanged instead of failing the server.
        SimpleCommandExceptionType expected = new SimpleCommandExceptionType(new LiteralMessage("bad"));
        SuggestionProvider<CommandSourceStack> failing = CommandSuggestionFence.fenced(
                SuggestionProviders.serverOnly((s, c, b) -> {
                    throw expected.create();
                }));
        CustomSuggestion.BrigadierWrapper<SuggestionContext> brig = CustomSuggestion.castOrThrow(failing).cast();
        assertThrows(CommandSyntaxException.class, () -> brig.getSuggestions(
                new com.mojang.brigadier.context.CommandContext<>(context, "", Map.of(), null, null, List.of(), null, null, null, false),
                new com.mojang.brigadier.suggestion.SuggestionsBuilder("", 0)));
    }

    @Test
    void everyVanillaCommandThatResolvesSuggestedEntitiesIsFencedAndGeneralSuggestionsAreNot() throws Exception {
        Set<String> vanillaEntitySuggesters = new TreeSet<>();
        var location = AttributeCommand.class.getProtectionDomain().getCodeSource().getLocation().toURI();
        try (JarFile jar = new JarFile(new java.io.File(location))) {
            var entries = jar.entries();
            while (entries.hasMoreElements()) {
                var entry = entries.nextElement();
                String name = entry.getName();
                if (!name.startsWith("net/minecraft/server/commands/") || !name.endsWith(".class")) continue;
                try (InputStream in = jar.getInputStream(entry)) {
                    ClassNode node = TestAsm.readClass(in.readAllBytes());
                    for (MethodNode method : node.methods) {
                        for (AbstractInsnNode insn : method.instructions) {
                            if (insn instanceof MethodInsnNode call && (
                                    call.owner.equals("net/minecraft/commands/arguments/EntityArgument")
                                            && call.name.equals("getSuggestedEntities")
                                    || call.owner.equals("net/minecraft/commands/arguments/ScoreHolderArgument")
                                            && call.name.equals("getSuggestedNames")
                                    || call.owner.equals("net/minecraft/commands/arguments/selector/EntitySelector")
                                            && call.name.equals("findSuggestions"))) {
                                String simple = name.substring("net/minecraft/server/commands/".length(), name.length() - 6);
                                int inner = simple.indexOf('$');
                                vanillaEntitySuggesters.add(inner < 0 ? simple : simple.substring(0, inner));
                            }
                        }
                    }
                }
            }
        }
        assertEquals(Set.of("AttributeCommand", "ScoreboardCommand", "TagCommand"), vanillaEntitySuggesters,
                "a vanilla command started resolving entities during tab completion without a fence");

        assertFencedMixin(AttributeCommandSuggestionMixin.class, AttributeCommand.class,
                "suggestEntityAttributeModifiers");
        assertFencedMixin(TagCommandSuggestionMixin.class, TagCommand.class,
                "suggestEntityTags");
        assertFencedMixin(ScoreboardCommandSuggestionMixin.class, ScoreboardCommand.class,
                "suggestTargetTriggers");

        try (InputStream in = CommandSuggestionFenceTest.class.getClassLoader()
                .getResourceAsStream("fabrolia.common.mixins.json")) {
            assertNotNull(in);
            String json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(json.contains("\"commands.AttributeCommandSuggestionMixin\""));
            assertTrue(json.contains("\"commands.TagCommandSuggestionMixin\""));
            assertTrue(json.contains("\"commands.ScoreboardCommandSuggestionMixin\""));
        }

        // General command suggestion processing must stay unfenced for name/literal completions.
        ClassNode providerMixin = TestAsm.readClass(ServerCommandSuggestionsProviderMixin.class);
        MethodNode parse = TestAsm.method(providerMixin, "fabrolia$parseOnServerThread",
                "(Lcom/llamalad7/mixinextras/injector/wrapoperation/Operation;)V");
        assertFalse(TestAsm.hasCall(parse, AsyncIslandPlayerTicks.class.getName().replace('.', '/'),
                "runFencedMainMutation"), "name and literal tab completions must not stop all islands");
    }

    private static void assertFencedMixin(Class<?> mixinType, Class<?> targetType, String factoryMethod) throws Exception {
        ClassNode mixin = TestAsm.readClass(mixinType);
        TestAsm.assertMixinTarget(mixin, "L" + targetType.getName().replace('.', '/') + ";");
        MethodNode handler = TestAsm.method(mixin, "fabrolia$fenceEntitySuggestions",
                "(Lcom/mojang/brigadier/suggestion/SuggestionProvider;)Lcom/mojang/brigadier/suggestion/SuggestionProvider;");
        var mod = TestAsm.annotation(handler,
                "Lcom/llamalad7/mixinextras/injector/ModifyReturnValue;");
        assertNotNull(mod);
        assertEquals(List.of(factoryMethod), TestAsm.annotationValue(mod, "method"));
        assertTrue(TestAsm.hasCall(handler, CommandSuggestionFence.class.getName().replace('.', '/'), "fenced"));
    }
}
