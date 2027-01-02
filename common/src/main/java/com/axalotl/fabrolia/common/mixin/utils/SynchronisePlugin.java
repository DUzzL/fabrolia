package com.axalotl.fabrolia.common.mixin.utils;

import com.axalotl.fabrolia.common.compat.CrowdStartup;
import com.axalotl.fabrolia.common.compat.ForeignTickHandlers;
import com.axalotl.fabrolia.common.compat.ModSharedState;
import com.axalotl.fabrolia.common.compat.OtherModOptions;
import com.axalotl.fabrolia.common.config.OptimizationStatuses;
import com.axalotl.fabrolia.common.config.OptimizationStatuses.Feature;
import com.axalotl.fabrolia.common.utils.C2meRegionalHolderCompatibility;
import com.axalotl.fabrolia.common.utils.FabroliaLithiumTickerTransform;
import com.axalotl.fabrolia.common.utils.ProximityRosterTransform;
import com.axalotl.fabrolia.common.utils.RandomTickSequence;
import com.google.common.collect.ArrayListMultimap;
import com.google.common.collect.Multimap;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;
import org.spongepowered.asm.service.IClassTracker;
import org.spongepowered.asm.service.MixinService;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

public class SynchronisePlugin implements IMixinConfigPlugin {
    private static final Logger LOGGER = LoggerFactory.getLogger(SynchronisePlugin.class);

    /**
     * Access flags skipped by the blanket pass: SYNTHETIC | ABSTRACT | NATIVE | BRIDGE | STATIC.
     * {@code private} and {@code final} methods DO get ACC_SYNCHRONIZED (needed for
     * {@code DynamicGraphMinFixedPoint.runUpdates}, and also applies to merged mixin handlers
     * unless excluded).
     */
    private static final int SKIP_SYNTHETIC_ABSTRACT_NATIVE_BRIDGE_STATIC = 0x1548;
    private static final int SYNCHRONIZED = 0x20;
    private static final String FASTUTIL_MIXIN = "com.axalotl.fabrolia.common.mixin.utils.FastUtilSynchronizeMixin";
    private final Multimap<String, String> mixin2MethodsExcludeMap = ArrayListMultimap.create();
    private final TreeSet<String> syncAllSet = new TreeSet<>();

    private static final Map<String, String> CONCURRENT_REPLACEMENTS = Map.of(
            "it/unimi/dsi/fastutil/objects/Reference2ReferenceOpenHashMap",
            "com/axalotl/fabrolia/api/fastutil/Reference2ReferenceConcurrentHashMap",
            "it/unimi/dsi/fastutil/ints/Int2ObjectOpenHashMap",
            "com/axalotl/fabrolia/api/fastutil/Int2ObjectConcurrentHashMap"
    );

    private static final Set<String> CONCURRENT_OWN_CLASSES_DOTTED;
    static {
        Set<String> s = new HashSet<>();
        for (String v : CONCURRENT_REPLACEMENTS.values()) s.add(v.replace('/', '.'));
        CONCURRENT_OWN_CLASSES_DOTTED = Set.copyOf(s);
    }

    @Override
    public void onLoad(String mixinPackage) {
        // Exclusions apply across all SyncAllMixin targets (by exact or "$<name>" mangled name);
        // postApply runs on the fully composed class including merged mixin members.
        mixin2MethodsExcludeMap.put("com.axalotl.fabrolia.common.mixin.utils.SyncAllMixin", "isOrAfter");
        // Monitor-free PathNavigation accessors/reads and owner-routed stop() so Main/workers
        // never block on a worker holding the nav monitor across a chunk bridge wait.
        mixin2MethodsExcludeMap.put("com.axalotl.fabrolia.common.mixin.utils.SyncAllMixin", "fabrolia$navMob");
        mixin2MethodsExcludeMap.put("com.axalotl.fabrolia.common.mixin.utils.SyncAllMixin", "fabrolia$shouldRecomputePathSafe");
        mixin2MethodsExcludeMap.put("com.axalotl.fabrolia.common.mixin.utils.SyncAllMixin", "getPath");
        mixin2MethodsExcludeMap.put("com.axalotl.fabrolia.common.mixin.utils.SyncAllMixin", "isDone");
        mixin2MethodsExcludeMap.put("com.axalotl.fabrolia.common.mixin.utils.SyncAllMixin", "isInProgress");
        mixin2MethodsExcludeMap.put("com.axalotl.fabrolia.common.mixin.utils.SyncAllMixin", "isStuck");
        mixin2MethodsExcludeMap.put("com.axalotl.fabrolia.common.mixin.utils.SyncAllMixin", "getTargetPos");
        mixin2MethodsExcludeMap.put("com.axalotl.fabrolia.common.mixin.utils.SyncAllMixin", "getMaxDistanceToWaypoint");
        mixin2MethodsExcludeMap.put("com.axalotl.fabrolia.common.mixin.utils.SyncAllMixin", "canFloat");
        mixin2MethodsExcludeMap.put("com.axalotl.fabrolia.common.mixin.utils.SyncAllMixin", "getNodeEvaluator");
        mixin2MethodsExcludeMap.put("com.axalotl.fabrolia.common.mixin.utils.SyncAllMixin", "stop");
        mixin2MethodsExcludeMap.put("com.axalotl.fabrolia.common.mixin.utils.SyncAllMixin", "fabrolia$routedStop");
        syncAllSet.add(FASTUTIL_MIXIN);
        syncAllSet.add("com.axalotl.fabrolia.common.mixin.utils.SyncAllMixin");
    }

    /** Matches exact name or Mixin-mangled injector handler name ending in {@code "$<excluded>"}. */
    private static boolean isExcluded(String methodName, Collection<String> excludedMethods) {
        if (excludedMethods.contains(methodName)) {
            return true;
        }
        for (String excluded : excludedMethods) {
            if (methodName.endsWith("$" + excluded)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public String getRefMapperConfig() {
        return null;
    }

    /** Rejected before Mixin resolves absent {@code @Pseudo} VMP targets (avoids class-load error logs). */
    private static final String VMP_MIXIN_PREFIX = "com.axalotl.fabrolia.common.mixin.vmp.";
    private Boolean vmpLoaded;

    /** Rejected here like VMP when the target mod/class is absent. */
    private static final String MOD_COMPAT_MIXIN_PREFIX = "com.axalotl.fabrolia.common.mixin.compat.";
    private static final String MOD_SHARED_STATE_MIXIN = MOD_COMPAT_MIXIN_PREFIX + "ModSharedStateMixin";
    private static final String TOMS_MIXIN_PREFIX = MOD_COMPAT_MIXIN_PREFIX + "toms.";

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        if ((mixinClassName.contains(".mixin.mobs.") || mixinClassName.endsWith(".CrowdRandomMixin")
                || mixinClassName.contains(".FabroliaLithiumCrowd")) && !CrowdStartup.ENABLED) return false;
        if (mixinClassName.equals("com.axalotl.fabrolia.common.mixin.server.ModernFixHolderMixin")) {
            return MixinCanceller.modLoaded("modernfix")
                    && OtherModOptions.modernFixPublishesFullEarly(MixinCanceller.modLoaded("neoforge"));
        }
        if (mixinClassName.startsWith(VMP_MIXIN_PREFIX)) {
            if (vmpLoaded == null) {
                vmpLoaded = MixinCanceller.modLoaded("vmp");
            }
            if (!vmpLoaded) {
                return false;
            }
        }
        if (mixinClassName.equals(FASTUTIL_MIXIN) && isLoaded(targetClassName)) {
            OptimizationStatuses.mixinUnavailable(Feature.FASTUTIL, targetClassName + " loaded before mixins");
            return false;
        }
        if (mixinClassName.startsWith(TOMS_MIXIN_PREFIX)) {
            return MixinCanceller.modLoaded("toms_storage") && classExists(targetClassName);
        }
        if (mixinClassName.startsWith(MOD_COMPAT_MIXIN_PREFIX)) {
            return ModSharedState.wants(targetClassName, MixinCanceller::modLoaded, SynchronisePlugin::classExists);
        }
        if (mixinClassName.endsWith(".c2me.FabroliaC2meBlockTickingMixin")
                || mixinClassName.endsWith(".lithium.FabroliaLithiumBlockTickingMixin")) {
            return MixinCanceller.modLoaded("c2me-rewrites-chunk-system");
        }
        if (mixinClassName.endsWith(".c2me.FabroliaC2meRegionalHolderProbeMixin")
                || mixinClassName.endsWith(".c2me.FabroliaC2meRegionalHolderProviderMixin")) {
            if (!MixinCanceller.modLoaded("c2me-rewrites-chunk-system")) return false;
            if (C2meRegionalHolderCompatibility.supportedLayout()) return true;
            OptimizationStatuses.mixinUnavailable(Feature.C2ME_PROBES,
                    "C2ME (c2me-rewrites-chunk-system) uses an unsupported holder layout");
            return false;
        }
        return !mixinClassName.startsWith("com.axalotl.fabrolia.common.mixin.orderid.")
                || Boolean.parseBoolean(System.getProperty("fabrolia.orderIds", "true"));
    }

    private static boolean isLoaded(String className) {
        IClassTracker tracker = MixinService.getService().getClassTracker();
        return tracker != null && tracker.isClassLoaded(className);
    }

    /** Asks like Mixin itself does: NeoForge's loader refuses to hand out untransformed bytes. */
    private static boolean classExists(String className) {
        try {
            return MixinService.getService().getBytecodeProvider().getClassNode(className, true) != null;
        } catch (ClassNotFoundException | IOException absent) {
            return false;
        }
    }

    @Override
    public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {
        ProximityRosterTransform.registerExtensionOnce();
    }

    @Override
    public List<String> getMixins() {
        return null;
    }

    @Override
    public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
        if (mixinClassName.endsWith(".server.PlayerMapMixin")) {
            ProximityRosterTransform.markNativeMap(targetClass);
        }
    }

    @Override
    public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
        FabroliaLithiumTickerTransform.apply(targetClass, mixinClassName);
        // The optional metadata mixins add no collection rewrites to their targets.
        if (mixinClassName.startsWith("com.axalotl.fabrolia.common.mixin.orderid.")) return;
        // Classes of other mods: only what the table names is changed.
        if (mixinClassName.endsWith(".commands.EntityFunctionPassMixin")) trackCommandTags(targetClass);
        if (mixinClassName.equals(MOD_SHARED_STATE_MIXIN)) {
            ModSharedState.apply(targetClassName, targetClass, MixinCanceller::modLoaded);
        }
        if (mixinClassName.startsWith(MOD_COMPAT_MIXIN_PREFIX)) return;
        Collection<String> excludedMethods = mixin2MethodsExcludeMap.get(mixinClassName);

        if (syncAllSet.contains(mixinClassName)) {
            for (MethodNode method : targetClass.methods) {
                if ((method.access & SKIP_SYNTHETIC_ABSTRACT_NATIVE_BRIDGE_STATIC) == 0 && !method.name.equals("<init>") && !isExcluded(method.name, excludedMethods)) {
                    method.access |= SYNCHRONIZED;
                    logSynchronize(method.name, targetClassName, mixinClassName);
                }
            }
        }
        if (mixinClassName.endsWith(".entity.EntityLookupMixin") || mixinClassName.endsWith(".entity.EntityMixin")) {
            // A foreign callback in the walk may observe even rejected entities, and
            // a patched getter need not return the same type throughout visibility.
            for (MethodNode method : targetClass.methods) {
                if (!method.name.equals("getEntities") && !method.name.equals("getType")
                        && !method.name.equals("typeHolder")) continue;
                if (!plainTypeWalk(targetClass.name, method)) {
                    targetClass.interfaces.add("com/axalotl/fabrolia/common/parallelised/utils/SelectorTypeTag$FullWalk");
                    break;
                }
            }
        }
        // Applies to all targets of this mixin config (not just SyncAllMixin).
        rewriteFastutilInstantiations(targetClassName, targetClass);
        if ("net.minecraft.server.level.ChunkMap".equals(targetClassName)) {
            ProximityRosterTransform.registerExtensionOnce();
        }
        if (mixinClassName.endsWith(".common.mixin.server.MinecraftServerMixin")
                || mixinClassName.endsWith(".common.mixin.world.ServerLevelMixin")) {
            List<String> handlers = ForeignTickHandlers.apply(targetClassName, targetClass);
            if (!handlers.isEmpty()) LOGGER.info("Tick handlers of other mods in {}: {}", targetClassName, handlers);
        }
        if (mixinClassName.endsWith(".common.mixin.world.LevelMixin")
                || mixinClassName.endsWith(".common.mixin.world.ServerLevelMixin")) {
            RandomTickSequence.Transform.apply(targetClass);
            if (CrowdStartup.ENABLED && targetClassName.equals("net.minecraft.server.level.ServerLevel")) {
                String hook = ForeignTickHandlers.randomTickHook(targetClass);
                if (hook != null) {
                    targetClass.interfaces.add("com/axalotl/fabrolia/common/regions/RandomChunkPass$OrderedOnly");
                    LOGGER.warn("Random ticks run {} inside tickChunk; running that loop once on the island owner", hook);
                }
            }
        }
        if (mixinClassName.endsWith(".server.ServerWaypointManagerMixin")) {
            for (MethodNode method : targetClass.methods) {
                if (method.name.equals("updateWaypoint") || method.name.equals("updatePlayer")) {
                    compactWaypointSnapshot(method);
                }
            }
        }
    }

    /** Only the two iterator setup wrappers may differ from vanilla. In particular, an observer
     * before tryCast need not be a method of the lookup class, or even an ordinary method call. */
    private static boolean plainTypeWalk(String owner, MethodNode method) {
        boolean lookup = method.name.equals("getEntities");
        int step = 0;
        for (AbstractInsnNode insn : method.instructions) {
            if (insn.getOpcode() < 0) continue;
            if (insn instanceof MethodInsnNode call) {
                if (!lookup) {
                    if (method.name.equals("typeHolder") && call.owner.equals("net/minecraft/world/entity/EntityType")
                            && call.name.equals("builtInRegistryHolder")) continue;
                    return false;
                }
                if (step == 0 && (call.owner.equals(owner) && (call.name.contains("fabrolia$oldestFirst")
                        || call.name.contains("fabrolia$select"))
                        || call.owner.startsWith("com/llamalad7/mixinextras/sugar/")
                        || call.owner.equals("it/unimi/dsi/fastutil/ints/Int2ObjectMap") && call.name.equals("values")
                        || call.owner.equals("it/unimi/dsi/fastutil/objects/ObjectCollection") && call.name.equals("iterator"))) continue;
                String expected = switch (step++) {
                    case 0 -> "java/util/Iterator.hasNext()Z";
                    case 1 -> "java/util/Iterator.next()Ljava/lang/Object;";
                    case 2 -> "net/minecraft/world/level/entity/EntityTypeTest.tryCast(Ljava/lang/Object;)Ljava/lang/Object;";
                    case 3 -> "net/minecraft/util/AbortableIterationConsumer.accept(Ljava/lang/Object;)Lnet/minecraft/util/Continuation;";
                    case 4 -> "net/minecraft/util/Continuation.shouldAbort()Z";
                    default -> null;
                };
                if (!(call.owner + "." + call.name + call.desc).equals(expected)) return false;
            } else if (step != 0 || !lookup) {
                switch (insn.getOpcode()) {
                    case Opcodes.ALOAD, Opcodes.ASTORE, Opcodes.CHECKCAST, Opcodes.IFEQ, Opcodes.IFNULL,
                         Opcodes.GOTO, Opcodes.RETURN -> { }
                    case Opcodes.GETFIELD, Opcodes.ARETURN -> { if (lookup) return false; }
                    default -> { return false; }
                }
            }
        }
        return !lookup || step == 5;
    }

    /**
     * Both locator loops consume ImmutableSet.copyOf(map.entrySet()).iterator() once.
     * Map keys already give uniqueness. Snapshot the very same entry objects, in order,
     * before callbacks can change the table. Copy from the iterator: computing size()
     * on a Guava column would scan all rows once more. Leave modified shapes alone.
     */
    private static void compactWaypointSnapshot(MethodNode method) {
        String set = "com/google/common/collect/ImmutableSet";
        String list = "com/google/common/collect/ImmutableList";
        for (AbstractInsnNode node : method.instructions) {
            if (!(node instanceof MethodInsnNode copy)
                    || copy.getOpcode() != Opcodes.INVOKESTATIC || !copy.owner.equals(set)
                    || !copy.name.equals("copyOf") || !copy.desc.equals("(Ljava/util/Collection;)L" + set + ";")
                    || !(copy.getPrevious() instanceof MethodInsnNode entries)
                    || entries.getOpcode() != Opcodes.INVOKEINTERFACE || !entries.owner.equals("java/util/Map")
                    || !entries.name.equals("entrySet") || !entries.desc.equals("()Ljava/util/Set;")
                    || !(copy.getNext() instanceof MethodInsnNode iterator)
                    || iterator.getOpcode() != Opcodes.INVOKEVIRTUAL || !iterator.owner.equals(set)
                    || !iterator.name.equals("iterator")
                    || !iterator.desc.equals("()Lcom/google/common/collect/UnmodifiableIterator;")) continue;
            boolean column = method.name.equals("updateWaypoint");
            if (column) {
                method.instructions.insertBefore(copy, new MethodInsnNode(Opcodes.INVOKEINTERFACE,
                        "java/util/Set", "iterator", "()Ljava/util/Iterator;", true));
            }
            copy.owner = list;
            copy.desc = (column ? "(Ljava/util/Iterator;)L" : "(Ljava/util/Collection;)L") + list + ";";
            iterator.owner = list;
        }
    }

    /** Only the vanilla tag set and plain getters prove negative type and tag hints. */
    private static void trackCommandTags(ClassNode entity) {
        int plain = 0;
        for (MethodNode method : entity.methods) {
            String field = switch (method.name) {
                case "entityTags" -> "tags";
                case "getType" -> "type";
                default -> null;
            };
            if (field == null) continue;
            int step = 0;
            for (AbstractInsnNode instruction : method.instructions) {
                if (instruction.getOpcode() < 0) continue;
                if (switch (step++) {
                    case 0 -> instruction.getOpcode() != Opcodes.ALOAD;
                    case 1 -> !(instruction instanceof FieldInsnNode read) || read.getOpcode() != Opcodes.GETFIELD
                            || !read.owner.equals(entity.name) || !read.name.equals(field);
                    case 2 -> instruction.getOpcode() != Opcodes.ARETURN;
                    default -> true;
                }) return;
            }
            if (step == 3) plain++;
        }
        if (plain != 2) return;
        for (MethodNode method : entity.methods) {
            if (!method.name.equals("<init>")) continue;
            for (AbstractInsnNode node : method.instructions) {
                if (node instanceof FieldInsnNode store && store.getOpcode() == Opcodes.PUTFIELD
                        && store.owner.equals(entity.name) && store.name.equals("tags")
                        && store.getPrevious() instanceof MethodInsnNode init && init.owner.equals("java/util/HashSet")
                        && init.name.equals("<init>") && init.desc.equals("()V")
                        && init.getPrevious().getOpcode() == Opcodes.DUP
                        && init.getPrevious().getPrevious() instanceof TypeInsnNode make && make.getOpcode() == Opcodes.NEW
                        && make.desc.equals(init.owner)) {
                    make.desc = init.owner = "com/axalotl/fabrolia/common/regions/FunctionTags";
                }
            }
        }
    }

    private void rewriteFastutilInstantiations(String targetClassName, ClassNode cls) {
        if (CONCURRENT_OWN_CLASSES_DOTTED.contains(targetClassName)) return;

        Map<String, Integer> replacedByClass = null;
        for (MethodNode m : cls.methods) {
            if (m.instructions == null) continue;
            Map<String, Deque<TypeInsnNode>> pendingByOwner = new HashMap<>();
            AbstractInsnNode insn = m.instructions.getFirst();
            while (insn != null) {
                if (insn instanceof TypeInsnNode t
                        && t.getOpcode() == Opcodes.NEW
                        && CONCURRENT_REPLACEMENTS.containsKey(t.desc)) {
                    pendingByOwner.computeIfAbsent(t.desc, k -> new ArrayDeque<>()).push(t);
                } else if (insn instanceof MethodInsnNode mi
                        && mi.getOpcode() == Opcodes.INVOKESPECIAL
                        && "<init>".equals(mi.name)
                        && CONCURRENT_REPLACEMENTS.containsKey(mi.owner)) {
                    Deque<TypeInsnNode> stack = pendingByOwner.get(mi.owner);
                    if (stack != null && !stack.isEmpty()) {
                        TypeInsnNode pending = stack.pop();
                        String replacement = CONCURRENT_REPLACEMENTS.get(mi.owner);
                        pending.desc = replacement;
                        mi.owner = replacement;
                        if (replacedByClass == null) replacedByClass = new HashMap<>();
                        replacedByClass.merge(mi.owner, 1, Integer::sum);
                    }
                }
                insn = insn.getNext();
            }
        }
        if (replacedByClass != null) {
            for (Map.Entry<String, Integer> e : replacedByClass.entrySet()) {
                String simple = e.getKey().substring(e.getKey().lastIndexOf('/') + 1);
                LOGGER.info("Rewrote {} fastutil instantiation(s) -> {} in {}",
                        e.getValue(), simple, targetClassName);
            }
        }
    }

    private void logSynchronize(String methodName, String targetClassName, String mixinClassName) {
        if (!mixinClassName.equals(FASTUTIL_MIXIN)) {
            String message = "Setting synchronize bit for " + methodName + " in " + targetClassName + ".";
            LOGGER.debug(message);
        }
    }
}
