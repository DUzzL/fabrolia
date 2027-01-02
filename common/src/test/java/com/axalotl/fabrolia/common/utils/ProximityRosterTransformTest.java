package com.axalotl.fabrolia.common.utils;

import com.axalotl.fabrolia.common.mixin.commands.EntityFunctionPassMixin;
import com.axalotl.fabrolia.common.mixin.entity.EntityLookupMixin;
import com.axalotl.fabrolia.common.mixin.entity.EntityMixin;
import com.axalotl.fabrolia.common.mixin.utils.SynchronisePlugin;
import com.axalotl.fabrolia.common.parallelised.utils.SelectorTypeTag;
import com.axalotl.fabrolia.common.regions.FunctionTags;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.EntityLookup;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.spongepowered.asm.mixin.MixinEnvironment;
import org.spongepowered.asm.mixin.transformer.ext.IExtension;
import org.spongepowered.asm.mixin.transformer.ext.ITargetClassContext;
import org.spongepowered.asm.mixin.transformer.ext.extensions.ExtensionCheckClass;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProximityRosterTransformTest {
    private static final String PLAYER_MAP = "net/minecraft/server/level/PlayerMap";
    private static final String ROSTER = "com/axalotl/fabrolia/common/utils/ProximityPlayerRoster";
    private static final String ITERATOR = "java/util/Iterator";
    private static final String PLAIN_WALK = Type.getInternalName(SelectorTypeTag.PlainWalk.class);
    private static final String FUNCTION_TAGS = Type.getInternalName(FunctionTags.class);

    @Test
    void spawnQueriesAvoidCopyingThePublicSetAfterWrapping() throws IOException {
        var chunkMap = vanillaChunkMap();
        var wrapped = wrapSpawnListBody(chunkMap);
        var any = method(chunkMap, "anyPlayerCloseEnoughForSpawningInternal");

        ProximityRosterTransform.fuseRead(chunkMap);

        assertUsesRoster(wrapped);
        assertUsesRoster(any);
    }

    @Test
    void aSpawnLoopThatRemovesFromItsIteratorKeepsTheDetachedSet() throws IOException {
        var chunkMap = vanillaChunkMap();
        var wrapped = wrapSpawnListBody(chunkMap);
        var next = calls(wrapped, ITERATOR, "next").findFirst().orElseThrow();
        var cursor = new VarInsnNode(Opcodes.ALOAD, ((VarInsnNode) next.getPrevious()).var);
        wrapped.instructions.insert(next, cursor);
        wrapped.instructions.insert(cursor,
                new MethodInsnNode(Opcodes.INVOKEINTERFACE, ITERATOR, "remove", "()V", true));

        ProximityRosterTransform.fuseRead(chunkMap);

        assertTrue(calls(wrapped, PLAYER_MAP, "getAllPlayers").findAny().isPresent());
        assertFalse(calls(wrapped, ROSTER, "iterator").findAny().isPresent());
    }

    /** SynchronisePlugin.postApply runs before MixinExtras late/wrap extensions and must not decide early. */
    @Test
    void pluginPostApplyDefersTypeWalkAndTagTrackingUntilAfterMixinExtras() throws IOException {
        var plugin = new SynchronisePlugin();
        var entity = vanillaClass(Entity.class);
        plugin.postApply(Entity.class.getName(), entity, EntityFunctionPassMixin.class.getName(), null);
        plugin.postApply(Entity.class.getName(), entity, EntityMixin.class.getName(), null);
        assertFalse(entity.interfaces.contains(PLAIN_WALK));
        assertFalse(instantiates(method(entity, "<init>"), FUNCTION_TAGS));
        assertTrue(instantiates(method(entity, "<init>"), "java/util/HashSet"));

        var lookup = vanillaClass(EntityLookup.class);
        plugin.postApply(EntityLookup.class.getName(), lookup, EntityLookupMixin.class.getName(), null);
        assertFalse(lookup.interfaces.contains(PLAIN_WALK));
    }

    @Test
    void plainEntityGetsBothShortcutsAndWrappedEntityMethodsDisableThem() throws IOException {
        var clean = vanillaClass(Entity.class);
        ProximityRosterTransform.markPlainTypeWalk(clean);
        ProximityRosterTransform.trackCommandTags(clean);
        assertTrue(clean.interfaces.contains(PLAIN_WALK));
        assertTrue(instantiates(method(clean, "<init>"), FUNCTION_TAGS));

        // @WrapMethod on Entity.getType() replaces its body with a call to the wrapper handler
        // and MixinExtras may leave tryCatchBlocks null on the rewritten MethodNode.
        var wrappedGetType = vanillaClass(Entity.class);
        MethodNode getType = method(wrappedGetType, "getType");
        getType.tryCatchBlocks = null;
        getType.instructions.clear();
        getType.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
        getType.instructions.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, wrappedGetType.name,
                "wrapMethod$zz$other$getType", "()Lnet/minecraft/world/entity/EntityType;", false));
        getType.instructions.add(new InsnNode(Opcodes.ARETURN));
        ProximityRosterTransform.markPlainTypeWalk(wrappedGetType);
        ProximityRosterTransform.trackCommandTags(wrappedGetType);
        assertFalse(wrappedGetType.interfaces.contains(PLAIN_WALK));
        assertFalse(instantiates(method(wrappedGetType, "<init>"), FUNCTION_TAGS));

        // @ModifyReturnValue / extra call on Entity.typeHolder() disables PlainWalk.
        var wrappedHolder = vanillaClass(Entity.class);
        MethodNode typeHolder = method(wrappedHolder, "typeHolder");
        typeHolder.instructions.insertBefore(typeHolder.instructions.getLast(), new MethodInsnNode(
                Opcodes.INVOKESTATIC, "other/Mod", "modifyHolder",
                "(Lnet/minecraft/core/Holder;)Lnet/minecraft/core/Holder;", false));
        ProximityRosterTransform.markPlainTypeWalk(wrappedHolder);
        assertFalse(wrappedHolder.interfaces.contains(PLAIN_WALK));

        // @WrapMethod on Entity.entityTags() disables FunctionTags rewrite.
        var wrappedTags = vanillaClass(Entity.class);
        MethodNode entityTags = method(wrappedTags, "entityTags");
        entityTags.instructions.clear();
        entityTags.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
        entityTags.instructions.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, wrappedTags.name,
                "wrapMethod$zz$other$entityTags", "()Ljava/util/Set;", false));
        entityTags.instructions.add(new InsnNode(Opcodes.ARETURN));
        ProximityRosterTransform.trackCommandTags(wrappedTags);
        assertFalse(instantiates(method(wrappedTags, "<init>"), FUNCTION_TAGS));

        // @WrapOperation on new HashSet() in Entity.<init> leaves the constructor untouched.
        var wrappedInit = vanillaClass(Entity.class);
        MethodNode init = method(wrappedInit, "<init>");
        for (var insn : init.instructions.toArray()) {
            if (insn instanceof FieldInsnNode f && f.getOpcode() == Opcodes.PUTFIELD && f.name.equals("tags")) {
                init.instructions.insertBefore(f, new MethodInsnNode(Opcodes.INVOKESTATIC,
                        "other/Mod", "wrapTags", "(Ljava/util/Set;)Ljava/util/Set;", false));
            }
        }
        ProximityRosterTransform.trackCommandTags(wrappedInit);
        assertFalse(instantiates(init, FUNCTION_TAGS));
    }

    @Test
    void lookupAcceptsFabroliaWrapOperationsAndRejectsForeignInnerWrap() throws IOException {
        var fabroliaWrapped = vanillaClass(EntityLookup.class);
        MethodNode walk = method(fabroliaWrapped, "getEntities");
        MethodInsnNode valuesCall = calls(walk, "it/unimi/dsi/fastutil/ints/Int2ObjectMap", "values").findFirst().orElseThrow();
        MethodNode valuesBridge = bridgeMethod("mixinextras$bridge$values$1",
                "([Ljava/lang/Object;)Lit/unimi/dsi/fastutil/objects/ObjectCollection;",
                new MethodInsnNode(Opcodes.INVOKEINTERFACE, "it/unimi/dsi/fastutil/ints/Int2ObjectMap",
                        "values", "()Lit/unimi/dsi/fastutil/objects/ObjectCollection;", true));
        fabroliaWrapped.methods.add(valuesBridge);
        walk.instructions.insertBefore(valuesCall, opIndy(fabroliaWrapped.name, valuesBridge));
        walk.instructions.set(valuesCall, new MethodInsnNode(Opcodes.INVOKEVIRTUAL, fabroliaWrapped.name,
                "wrapOperation$zz$fabrolia$oldestFirst",
                "(Lit/unimi/dsi/fastutil/ints/Int2ObjectMap;Lcom/llamalad7/mixinextras/injector/wrapoperation/Operation;)"
                        + "Lit/unimi/dsi/fastutil/objects/ObjectCollection;", false));

        MethodInsnNode iterCall = calls(walk, "it/unimi/dsi/fastutil/objects/ObjectCollection", "iterator").findFirst().orElseThrow();
        MethodNode iterBridge = bridgeMethod("mixinextras$bridge$iterator$2",
                "([Ljava/lang/Object;)Lit/unimi/dsi/fastutil/objects/ObjectIterator;",
                new MethodInsnNode(Opcodes.INVOKEINTERFACE, "it/unimi/dsi/fastutil/objects/ObjectCollection",
                        "iterator", "()Lit/unimi/dsi/fastutil/objects/ObjectIterator;", true));
        fabroliaWrapped.methods.add(iterBridge);
        String localRef = "com/llamalad7/mixinextras/sugar/impl/ref/generated/LocalRefImpl";
        walk.instructions.insertBefore(iterCall, opIndy(fabroliaWrapped.name, iterBridge));
        walk.instructions.insertBefore(iterCall, new TypeInsnNode(Opcodes.NEW, localRef));
        walk.instructions.insertBefore(iterCall, new InsnNode(Opcodes.DUP));
        walk.instructions.insertBefore(iterCall, new MethodInsnNode(Opcodes.INVOKESPECIAL, localRef, "<init>", "()V", false));
        walk.instructions.insertBefore(iterCall, new VarInsnNode(Opcodes.ASTORE, 7));
        walk.instructions.insertBefore(iterCall, new VarInsnNode(Opcodes.ALOAD, 7));
        walk.instructions.insertBefore(iterCall, new VarInsnNode(Opcodes.ALOAD, 7));
        walk.instructions.insertBefore(iterCall, new VarInsnNode(Opcodes.ALOAD, 1));
        walk.instructions.insertBefore(iterCall, new MethodInsnNode(Opcodes.INVOKEVIRTUAL, localRef, "init", "(Ljava/lang/Object;)V", false));
        walk.instructions.insert(iterCall, new VarInsnNode(Opcodes.ASTORE, 1));
        walk.instructions.insert(iterCall, new TypeInsnNode(Opcodes.CHECKCAST, "net/minecraft/world/level/entity/EntityTypeTest"));
        walk.instructions.insert(iterCall, new MethodInsnNode(Opcodes.INVOKEVIRTUAL, localRef, "dispose", "()Ljava/lang/Object;", false));
        walk.instructions.insert(iterCall, new VarInsnNode(Opcodes.ALOAD, 7));
        walk.instructions.set(iterCall, new MethodInsnNode(Opcodes.INVOKEVIRTUAL, fabroliaWrapped.name,
                "wrapOperation$zz$fabrolia$select$mixinextras$bridge$19",
                "(Lit/unimi/dsi/fastutil/objects/ObjectCollection;Lcom/llamalad7/mixinextras/injector/wrapoperation/Operation;"
                        + "Lcom/llamalad7/mixinextras/sugar/ref/LocalRef;)Lit/unimi/dsi/fastutil/objects/ObjectIterator;", false));

        ProximityRosterTransform.markPlainTypeWalk(fabroliaWrapped);
        assertTrue(fabroliaWrapped.interfaces.contains(PLAIN_WALK));

        // Another mod wrapping iterator() inside Fabrolia's Operation bridge must disable PlainWalk.
        fabroliaWrapped.interfaces.remove(PLAIN_WALK);
        iterBridge.instructions.insertBefore(iterBridge.instructions.getLast(),
                new MethodInsnNode(Opcodes.INVOKESTATIC, "other/Mod", "interceptIterator",
                        "(Lit/unimi/dsi/fastutil/objects/ObjectIterator;)Lit/unimi/dsi/fastutil/objects/ObjectIterator;", false));
        ProximityRosterTransform.markPlainTypeWalk(fabroliaWrapped);
        assertFalse(fabroliaWrapped.interfaces.contains(PLAIN_WALK));
    }

    @Test
    void trailingMutatingExtensionFailsClosed() {
        IExtension self = stubExtension();
        IExtension mutator = stubExtension();
        IExtension readOnly = new ExtensionCheckClass();
        assertTrue(ProximityRosterTransform.isLastMutatingExtension(List.of(mutator, self, readOnly), self));
        assertFalse(ProximityRosterTransform.isLastMutatingExtension(List.of(self, mutator), self));
        assertFalse(ProximityRosterTransform.isLastMutatingExtension(List.of(readOnly), self));
    }

    private static IExtension stubExtension() {
        return new IExtension() {
            @Override public boolean checkActive(MixinEnvironment env) { return true; }
            @Override public void preApply(ITargetClassContext ctx) {}
            @Override public void postApply(ITargetClassContext ctx) {}
            @Override public void export(MixinEnvironment env, String name, boolean force, ClassNode node) {}
        };
    }

    private static MethodNode bridgeMethod(String name, String desc, MethodInsnNode targetCall) {
        MethodNode m = new MethodNode(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC, name, desc, null, null);
        m.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
        m.instructions.add(new IntInsnNode(Opcodes.BIPUSH, 1));
        m.instructions.add(new LdcInsnNode("[" + targetCall.owner.replace('/', '.') + "]"));
        m.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC,
                "com/llamalad7/mixinextras/injector/wrapoperation/WrapOperationRuntime",
                "checkArgumentCount", "([Ljava/lang/Object;ILjava/lang/String;)V", false));
        m.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
        m.instructions.add(new InsnNode(Opcodes.DUP));
        m.instructions.add(new IntInsnNode(Opcodes.BIPUSH, 0));
        m.instructions.add(new InsnNode(Opcodes.AALOAD));
        m.instructions.add(new TypeInsnNode(Opcodes.CHECKCAST, targetCall.owner));
        m.instructions.add(new InsnNode(Opcodes.SWAP));
        m.instructions.add(new InsnNode(Opcodes.POP));
        m.instructions.add(targetCall);
        m.instructions.add(new InsnNode(Opcodes.ARETURN));
        return m;
    }

    private static InvokeDynamicInsnNode opIndy(String owner, MethodNode bridge) {
        Handle lmf = new Handle(Opcodes.H_INVOKESTATIC, "java/lang/invoke/LambdaMetafactory", "metafactory",
                "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;"
                        + "Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodType;)"
                        + "Ljava/lang/invoke/CallSite;", false);
        Handle target = new Handle(Opcodes.H_INVOKESTATIC, owner, bridge.name, bridge.desc, false);
        return new InvokeDynamicInsnNode("call",
                "()Lcom/llamalad7/mixinextras/injector/wrapoperation/Operation;", lmf,
                Type.getMethodType("(Ljava/lang/Object;)Ljava/lang/Object;"), target,
                Type.getMethodType("(Ljava/lang/Object;)Ljava/lang/Object;"));
    }

    private static boolean instantiates(MethodNode m, String internalName) {
        return Arrays.stream(m.instructions.toArray())
                .anyMatch(i -> i instanceof TypeInsnNode t && t.getOpcode() == Opcodes.NEW && t.desc.equals(internalName));
    }

    private static ClassNode vanillaClass(Class<?> cls) throws IOException {
        try (var input = ProximityRosterTransformTest.class.getResourceAsStream(
                "/" + cls.getName().replace('.', '/') + ".class")) {
            assertNotNull(input);
            var node = new ClassNode();
            new ClassReader(input).accept(node, 0);
            return node;
        }
    }

    private static void assertUsesRoster(MethodNode body) {
        assertTrue(calls(body, ROSTER, "iterator").findAny().isPresent(), body.name);
        assertFalse(calls(body, PLAYER_MAP, "getAllPlayers").findAny().isPresent(), body.name);
    }

    private static MethodNode wrapSpawnListBody(ClassNode chunkMap) {
        // @WrapMethod moves the original instructions into a private method with this suffix.
        var body = method(chunkMap, "getPlayersCloseForSpawning");
        body.name += "$mixinextras$wrapped$194";
        body.access = Opcodes.ACC_PRIVATE;
        return body;
    }

    private static MethodNode method(ClassNode cls, String name) {
        return cls.methods.stream().filter(m -> m.name.equals(name)).findFirst().orElseThrow();
    }

    private static Stream<MethodInsnNode> calls(MethodNode body, String owner, String name) {
        return Arrays.stream(body.instructions.toArray())
                .filter(MethodInsnNode.class::isInstance).map(MethodInsnNode.class::cast)
                .filter(call -> call.owner.equals(owner) && call.name.equals(name));
    }

    private static ClassNode vanillaChunkMap() throws IOException {
        try (var input = ProximityRosterTransformTest.class.getResourceAsStream(
                "/net/minecraft/server/level/ChunkMap.class")) {
            assertNotNull(input);
            var node = new ClassNode();
            new ClassReader(input).accept(node, 0);
            return node;
        }
    }
}
