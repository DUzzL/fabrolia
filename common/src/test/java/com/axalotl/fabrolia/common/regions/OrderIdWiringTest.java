package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.mixin.utils.SynchronisePlugin;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import static org.junit.jupiter.api.Assertions.*;

class OrderIdWiringTest {
    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void configPluginSelectsOnlyTheOptionalOrderMixins() throws Exception {
        String key = "fabrolia.orderIds";
        String prior = System.getProperty(key);
        try {
            var plugin = new SynchronisePlugin();
            String prefix = "com.axalotl.fabrolia.common.mixin.";
            String target = "net.minecraft.world.entity.item.ItemEntity";
            System.clearProperty(key);
            assertTrue(plugin.shouldApplyMixin(target, prefix + "orderid.ItemOrderMixin"));
            System.setProperty(key, "false");
            Path root = Path.of("src/main");
            if (!Files.isDirectory(root)) root = Path.of("common").resolve(root);
            String config = Files.readString(root.resolve("resources/fabrolia.common.mixins.json"));
            try (var files = Files.list(root.resolve("java/com/axalotl/fabrolia/common/mixin/orderid"))) {
                for (Path file : files.toList()) {
                    String name = file.getFileName().toString().replace(".java", "");
                    assertTrue(config.contains("\"orderid." + name + "\""), name);
                    assertFalse(plugin.shouldApplyMixin(target, prefix + "orderid." + name), name);
                }
            }
            assertTrue(plugin.shouldApplyMixin(target, prefix + "entity.ItemEntityMixin"));
            assertFalse(Files.readString(root.resolve(
                    "java/com/axalotl/fabrolia/common/mixin/entity/ExperienceOrbMixin.java")).contains("OrderId"));
        } finally {
            if (prior == null) System.clearProperty(key);
            else System.setProperty(key, prior);
        }
    }

    @Test
    void constructionChecksUnitAndLoadingBeforeRingAdmission() throws Exception {
        Path root = Path.of("src/main");
        if (!Files.isDirectory(root)) root = Path.of("common").resolve(root);
        String source = Files.readString(root.resolve("java/com/axalotl/fabrolia/common/regions/OrderIds.java"));
        String record = source.substring(source.indexOf("public static void record("), source.indexOf("public static int movementOrderId("));
        assertTrue(record.indexOf("if (island == null) return;") < record.indexOf("producer.get()"));
        assertTrue(record.indexOf("if (execution.loading) return;") < record.indexOf("producer.get()"));
        assertTrue(record.contains("access.fabrolia$setItemOrder(item);"));
        String mixin = Files.readString(root.resolve(
                "java/com/axalotl/fabrolia/common/mixin/orderid/ItemOrderMixin.java"));
        assertTrue(mixin.contains("if (fabrolia$itemOrder == null) return realId;"));
        assertTrue(mixin.contains("@Inject(method = \"tick\", at = @At(\"HEAD\"))"));
        assertTrue(mixin.contains("tickCount >= ItemOrderPhase.EXPIRY_TICK"));
        assertTrue(mixin.contains("OrderIds.expireItemOrder((ItemEntity) (Object) this, fabrolia$itemOrder);"));
        assertTrue(source.contains("if (item.expire() && TRACE)"));
        assertFalse(record.contains("IslandClock.wallTime"));
        assertTrue(record.contains("frame.slot(), frame.serverTick()"));
    }

    @Test
    void mainAndAuxiliaryThreadsHaveNoIslandOrderAndDetectorsOutsideUnitsKeepTheBaselineGate() throws Exception {
        Path root = Path.of("src/main");
        if (!Files.isDirectory(root)) root = Path.of("common").resolve(root);
        String source = Files.readString(root.resolve("java/com/axalotl/fabrolia/common/regions/OrderIds.java"));
        String island = source.substring(source.indexOf("private static IslandRegistry.PIsland currentIsland("),
                source.indexOf("public static ScheduledTick<?> enterScheduled("));
        // Physical Main, the flat pool and chunk/IO threads are not region workers.
        assertTrue(island.indexOf("instanceof RegionWorkerThread worker)) return null;")
                < island.indexOf("domain.owner"));
        assertTrue(island.contains("if (!state.active) return null;"));
        String epoch = source.substring(source.indexOf("public static long detectorEpoch("),
                source.indexOf("public static DetectorOrderClock.Sample detectorSample("));
        assertTrue(epoch.contains("island == null ? -1"));
        String mixin = Files.readString(root.resolve(
                "java/com/axalotl/fabrolia/common/mixin/orderid/DaylightOrderMixin.java"));
        String wrap = mixin.substring(mixin.indexOf("if (epoch < 0) {"), mixin.indexOf("DetectorEpochHolder holder"));
        assertTrue(wrap.contains("original.call(level, pos, state, detector);\n            return;"));
        // Ticks unpacked from disk are not created by the two tagged factories.
        String factory = Files.readString(root.resolve(
                "java/com/axalotl/fabrolia/common/mixin/orderid/LevelAccessorOrderMixin.java"));
        assertTrue(factory.contains("createTick(") && !factory.contains("SavedTick"));
    }

    @Test
    void offModeUsesBaseEntityPathsAndGuardsBothCommands() throws Exception {
        Path root = Path.of("src/main");
        if (!Files.isDirectory(root)) root = Path.of("common").resolve(root);
        Path java = root.resolve("java/com/axalotl/fabrolia/common");
        for (String file : new String[] {"mixin/entity/EntityTickListMixin.java",
                "regions/RegionizedServer.java", "regions/RegionWorkerThread.java", "regions/IslandBlockEntityTicks.java"}) {
            String source = Files.readString(java.resolve(file));
            assertFalse(source.contains("OrderIds") || source.contains("orderSource"), file);
        }
        // RegionCommand only hands its debug node to OrderIdCommands, after every base registration.
        String command = Files.readString(java.resolve("commands/RegionCommand.java"));
        assertFalse(command.contains("OrderIds"));
        assertEquals(1, command.split("OrderIdCommands\\.", -1).length - 1);
        assertTrue(command.contains("regionsCmd.then(OrderIdCommands.register(dbg, DEBUG_COMMANDS));"));
        String orderCommands = Files.readString(java.resolve("commands/OrderIdCommands.java"));
        String body = orderCommands.substring(orderCommands.indexOf("boolean debugCommands) {"));
        assertTrue(body.startsWith("boolean debugCommands) {\n        if (!OrderIds.ENABLED) return dbg;\n"));
        assertTrue(body.contains("if (debugCommands) dbg.then(literal(\"slowmain\")"));
        assertTrue(body.contains("OrderIds.debugSlowMain(ctx.getSource().getServer(), ms, frames);"));
        assertThrows(IllegalStateException.class, () -> OrderIds.requireDebugMain(false));
        assertDoesNotThrow(() -> OrderIds.requireDebugMain(true));
    }

    /**
     * The claims command prints its own call stack. With the feature off its frame must read as in
     * the base build, {@code lambda$register$80(RegionCommand.java:676)}: no order command may add
     * a lambda or a line to RegionCommand ahead of it.
     */
    @Test
    void claimsCommandFrameKeepsItsBaseLambdaNameAndLine() throws Exception {
        var command = compiled(com.axalotl.fabrolia.common.commands.RegionCommand.class);
        var claims = command.methods.stream().filter(method -> {
            for (var instruction : method.instructions) {
                if (instruction instanceof org.objectweb.asm.tree.MethodInsnNode call
                        && call.name.equals("claimsDump")) return true;
            }
            return false;
        }).toList();
        assertEquals(1, claims.size());
        assertEquals("lambda$register$80", claims.getFirst().name);
        int line = -1;
        for (var instruction : claims.getFirst().instructions) {
            if (instruction instanceof org.objectweb.asm.tree.LineNumberNode number) {
                line = number.line;
                break;
            }
        }
        assertEquals(676, line);
    }

    /**
     * FIX10 write landing, feature off: no base class calls the landing gate. Every hook is an
     * order-ID mixin (not applied with {@code -Dfabrolia.orderIds=false}, see the plugin test
     * above), the gate is never constructed, and the pacer, fence, unit and command code runs as
     * compiled. The anchors those mixins use in the mod's own classes are pinned here.
     */
    @Test
    void landingHooksLiveOnlyInOrderMixinsAndTheirAnchorsAreUnique() throws Exception {
        Path root = Path.of("src/main");
        if (!Files.isDirectory(root)) root = Path.of("common").resolve(root);
        Path src = root.resolve("java/com/axalotl/fabrolia/common");
        // FIX11: the command-state window lands through the gate's facades. CommandState runs
        // only with CommandState.ENABLED, which requires OrderIds.ENABLED (pinned below), and the
        // facades are no-ops without an installed gate.
        // FIX11 c3: MainClock runs only with LandingGate.ENABLED (it reads that flag).
        var allowed = java.util.Set.of("regions/LandingGate.java", "regions/OrderIds.java",
                "regions/TemporalControl.java", "regions/DetectorOrderClock.java", "regions/CommandState.java",
                "regions/MainClock.java");
        try (var files = Files.walk(src)) {
            for (Path file : files.filter(f -> f.toString().endsWith(".java")).toList()) {
                String rel = src.relativize(file).toString().replace('\\', '/');
                String text = Files.readString(file);
                if (!text.contains("LandingGate") && !text.contains("landingFire") && !text.contains("landingPass")
                        && !text.contains("keepLandingPhase")) continue;
                assertTrue(allowed.contains(rel) || rel.startsWith("mixin/orderid/"), rel);
            }
        }
        String state = Files.readString(src.resolve("regions/CommandState.java"));
        assertTrue(state.contains("public static final boolean ENABLED = CouplingGroups.ENABLED\n"));
        String coupling = Files.readString(src.resolve("regions/CouplingGroups.java"));
        assertTrue(coupling.contains("public static final boolean ENABLED = OrderIds.ENABLED\n"));
        int window = state.indexOf("private static boolean runMainWindow(");
        int landing = state.indexOf("LandingGate.commandStateLandingBegins()", window);
        assertTrue(window > 0 && landing > window, "the window is the only landing caller in CommandState");
        assertEquals(landing, state.indexOf("LandingGate.commandStateLandingBegins()"));
        String gate = Files.readString(src.resolve("regions/LandingGate.java"));
        assertTrue(gate.contains("public static final boolean ENABLED = OrderIds.ENABLED\n"));
        assertTrue(gate.contains("static final boolean DETECTORS = ENABLED && OrderIds.slotDetectors()"));
        String orderIds = Files.readString(src.resolve("regions/OrderIds.java"));
        // FIX11 c2 (B): the base function-manager mixin reaches the gate only through these
        // OrderIds facades, which skip it without order IDs.
        assertTrue(orderIds.contains("if (ENABLED) LandingGate.functionTickBegins(residentRoots);"));
        assertTrue(orderIds.contains("if (ENABLED) LandingGate.functionTickEnds();"));
        assertTrue(orderIds.contains("private final LandingGate landing = LandingGate.ENABLED\n"
                + "            ? new LandingGate(new LandingGate.ServerEnv(clock)) : null;"));
        assertTrue(orderIds.contains("if (landing != null) LandingGate.install(landing);"));
        assertTrue(Files.readString(src.resolve("regions/DetectorOrderClock.java")).contains("if (LandingGate.DETECTORS) {"));
        // The pacer's landing entry points exist only for PacerLandingMixin: base code never calls them.
        String temporal = Files.readString(src.resolve("regions/TemporalControl.java"));
        for (String entry : new String[] {"landingFire(", "landingPass(", "landingActive(", "prepareLandingPull("}) {
            int uses = temporal.split(java.util.regex.Pattern.quote(entry), -1).length - 1;
            assertEquals(entry.equals("prepareLandingPull(") ? 2 : 1, uses, entry);
        }
        String pacerMixin = Files.readString(mixinSource("PacerLandingMixin.java"));
        assertTrue(pacerMixin.contains("TemporalControl.Pacer.landingFire(entry)")
                && pacerMixin.contains(".landingPass();"));

        var pacer = compiled(TemporalControl.Pacer.class);
        assertEquals(1, count(method(pacer, "fire"), org.objectweb.asm.Opcodes.GETFIELD, "nextDeadlineNanos"),
                "PacerLandingMixin admits at the one deadline read of fire");
        assertEquals(1, count(method(pacer, "run"), org.objectweb.asm.Opcodes.INVOKEVIRTUAL, "pullReleasedClaimRetries"));
        var commands = compiled(IslandCommands.class);
        var quiesce = commands.methods.stream().filter(m -> m.name.equals("quiesceAllExcept")
                && m.desc.equals("(Lcom/axalotl/fabrolia/common/regions/IslandRegistry$PIsland;J)Z")).toList();
        assertEquals(1, quiesce.size());
        assertEquals(1, count(quiesce.get(0), org.objectweb.asm.Opcodes.NEW, "IslandCommands$GlobalFenceFrame"));
        assertEquals(1, count(quiesce.get(0), org.objectweb.asm.Opcodes.PUTFIELD, "heldNanos"));
        assertEquals(1, count(method(commands, "releaseGlobalFenceFrame"), org.objectweb.asm.Opcodes.PUTSTATIC, "ACTIVE_FENCE"));
        assertEquals(1, count(method(commands, "rebaseScheduledTick"), org.objectweb.asm.Opcodes.INVOKESTATIC, "resolveNow"));
        var completion = method(compiled(IslandTickUnit.class), "prepareCompletion");
        assertEquals(1, count(completion, org.objectweb.asm.Opcodes.NEW, "IslandTickUnit$CompletionPlan"));
        for (String local : new String[] {"next", "end", "tickNanos", "chain"}) {
            assertEquals(1, completion.localVariables.stream().filter(v -> v.name.equals(local)).count(), local);
        }
        // Command tail marks: both claims run once per command, before its fence decision.
        String commandsMixin = Files.readString(src.resolve("mixin/commands/CommandsMixin.java"));
        int console = commandsMixin.indexOf("ConsoleCommandFenceScope.claimDedicatedConsolePrefixedCommand(");
        int rcon = commandsMixin.indexOf("RconCommandFenceScope.claimDedicatedRconPrefixedCommand(");
        assertTrue(console > 0 && console < rcon && rcon < commandsMixin.indexOf("IslandCommands.requiresMainFence()"),
                "console and RCON commands both pass the console claim, the landing mixin's tail mark");
        assertTrue(commandsMixin.indexOf("PlayerCommandFenceScope.claimParsedCommand(")
                < commandsMixin.lastIndexOf("IslandCommands.requiresMainFence()"));
        assertEquals(1, method(compiled(ConsoleCommandFenceScope.class), "claimDedicatedConsolePrefixedCommand") != null ? 1 : 0);
        assertNotNull(method(compiled(PlayerCommandFenceScope.class), "claimParsedCommand"));
        assertNotNull(method(compiled(IslandFunctionHead.class), "beginTimerTick"));
        assertNotNull(method(compiled(IslandFunctionHead.class), "endTimerTick"));
        var regionized = compiled(RegionizedServer.class);
        assertEquals(1, count(method(regionized, "quiesceAllIslandsInner"),
                org.objectweb.asm.Opcodes.INVOKESTATIC, "publishAllIslandClaimIntents"));
        var releaseAll = regionized.methods.stream().filter(m -> m.name.equals("releaseAllIslands")
                && m.desc.equals("(Ljava/lang/Throwable;)Ljava/lang/Throwable;")).toList();
        assertEquals(1, releaseAll.size());
    }

    private static org.objectweb.asm.tree.MethodNode method(org.objectweb.asm.tree.ClassNode type, String name) {
        var found = type.methods.stream().filter(m -> m.name.equals(name)).toList();
        assertEquals(1, found.size(), type.name + "." + name);
        return found.get(0);
    }

    private static int count(org.objectweb.asm.tree.MethodNode method, int opcode, String name) {
        int n = 0;
        for (var insn : method.instructions) {
            if (insn.getOpcode() != opcode) continue;
            String target = insn instanceof org.objectweb.asm.tree.FieldInsnNode f ? f.name
                    : insn instanceof org.objectweb.asm.tree.MethodInsnNode m ? m.name
                    : insn instanceof org.objectweb.asm.tree.TypeInsnNode t ? t.desc.substring(t.desc.lastIndexOf('/') + 1) : "";
            if (target.equals(name)) n++;
        }
        return n;
    }

    private static org.objectweb.asm.tree.ClassNode compiled(Class<?> type) throws Exception {
        try (var in = type.getResourceAsStream("/" + type.getName().replace('.', '/') + ".class")) {
            assertNotNull(in, type.getName());
            var node = new org.objectweb.asm.tree.ClassNode();
            new org.objectweb.asm.ClassReader(in.readAllBytes()).accept(node, 0);
            return node;
        }
    }

    // The order mixins address the mod's own classes by details a refactor can move without a
    // compile error: a compiler-generated lambda name, the ordinals of a field write and a local
    // captured by name. This pins them, so such a refactor fails here and not at server start
    // (or, for a shifted ordinal, not at all).
    @Test
    void orderMixinTargetsInTheModsOwnClassesStillExist() throws Exception {
        var scheduled = compiled(IslandScheduledTicks.class);
        var lambdas = scheduled.methods.stream().filter(method -> method.name.equals("lambda$runOneCollectedTick$0")).toList();
        assertEquals(1, lambdas.size(), "IslandScheduledOrderMixin targets lambda$runOneCollectedTick$0");
        int accepts = 0;
        for (var instruction : lambdas.get(0).instructions) {
            if (instruction instanceof org.objectweb.asm.tree.MethodInsnNode call
                    && call.owner.equals("java/util/function/BiConsumer") && call.name.equals("accept")) accepts++;
        }
        assertEquals(1, accepts, "one BiConsumer.accept runs the collected tick");

        var unit = compiled(IslandTickUnit.class);
        var coordinated = unit.methods.stream().filter(method -> method.name.equals("runCoordinated")).toList();
        assertEquals(1, coordinated.size());
        var code = coordinated.get(0).instructions;
        var domainWrites = new java.util.ArrayList<org.objectweb.asm.tree.FieldInsnNode>();
        for (var instruction : code) {
            if (instruction instanceof org.objectweb.asm.tree.FieldInsnNode field
                    && field.getOpcode() == org.objectweb.asm.Opcodes.PUTFIELD && field.name.equals("currentDomain")
                    && field.owner.equals("com/axalotl/fabrolia/common/regions/RegionWorkerThread")) domainWrites.add(field);
        }
        // IslandUnitOrderMixin ends the unit body at writes 1 and 2 (the two restores after write 0).
        assertEquals(3, domainWrites.size(), "currentDomain writes in runCoordinated");
        // The unit takes its claim inside the copper container admission (CopperIslandClaims.tryUnit).
        int claim = firstCall(code, "tryUnit");
        int capture = firstCall(code, "beginUnitCapture");
        int lastWork = firstCall(code, "sealPending");
        int acquire = code.indexOf(domainWrites.get(0));
        int normalRestore = code.indexOf(domainWrites.get(1));
        int exceptionalRestore = code.indexOf(domainWrites.get(2));
        assertTrue(claim < acquire && acquire < capture && capture < lastWork);
        assertTrue(lastWork < normalRestore && normalRestore < exceptionalRestore);
        assertEquals(org.objectweb.asm.Opcodes.ALOAD, domainWrites.get(0).getPrevious().getOpcode());
        for (var restore : domainWrites.subList(1, 3)) {
            assertEquals(org.objectweb.asm.Opcodes.ACONST_NULL, restore.getPrevious().getOpcode());
        }
        assertTrue(coordinated.get(0).tryCatchBlocks.stream().anyMatch(block -> {
            int handler = code.indexOf(block.handler);
            return block.type == null && code.indexOf(block.start) <= capture
                    && lastWork < code.indexOf(block.end) && normalRestore < handler && handler < exceptionalRestore;
        }), "exceptional restore is in the body cleanup handler");
        assertTrue(coordinated.get(0).localVariables.stream()
                .anyMatch(local -> local.name.equals("start") && local.desc.equals("J")), "local long start");
        String mixin = Files.readString(mixinSource("IslandUnitOrderMixin.java"));
        assertTrue(mixin.contains("opcode = Opcodes.PUTFIELD, ordinal = 1,") && mixin.contains("opcode = Opcodes.PUTFIELD, ordinal = 2,")
                && mixin.contains("require = 2, allow = 2") && mixin.contains("@Local(name = \"start\") long startNanos"));
        assertTrue(Files.readString(mixinSource("IslandScheduledOrderMixin.java"))
                .contains("@WrapOperation(method = \"lambda$runOneCollectedTick$0\","));
    }

    @Test
    void detectorPublicationFollowsVanillaSleepWeatherAndClockAdvance() throws Exception {
        var level = compiled(net.minecraft.server.level.ServerLevel.class);
        var tick = level.methods.stream()
                .filter(method -> method.name.equals("tick") && method.desc.equals("(Ljava/util/function/BooleanSupplier;)V"))
                .findFirst().orElseThrow();
        var code = tick.instructions;
        int sleep = firstCall(code, "moveToTimeMarker");
        int weather = firstCall(code, "resetWeatherCycle");
        int sky = firstCall(code, "updateSkyBrightness");
        int time = firstCall(code, "tickTime");
        int publish = -1;
        for (var instruction : code) {
            if (instruction instanceof org.objectweb.asm.tree.LdcInsnNode load
                    && "tickPending".equals(load.cst)) {
                publish = code.indexOf(load);
                break;
            }
        }
        assertTrue(sleep < sky && weather < sky && sky < time && time < publish);
        String mixin = Files.readString(mixinSource("LevelOrderMixin.java"));
        assertTrue(mixin.contains("args = \"stringValue=tickPending\""));
        assertTrue(mixin.contains("OrderIds.publishDetector((ServerLevel) (Object) this)"));
        // The world time read after tickTime is Main's frame time; the clock maps it to the slot's tick.
        Path root = Path.of("src/main");
        if (!Files.isDirectory(root)) root = Path.of("common").resolve(root);
        String source = Files.readString(root.resolve("java/com/axalotl/fabrolia/common/regions/OrderIds.java"));
        String publisher = source.substring(source.indexOf("public static void publishDetector("),
                source.indexOf("public static long detectorEpoch("));
        assertTrue(publisher.contains("clock.publishMainFrame(frame.wallSlot(System.nanoTime()), frame.slot(), "
                + "IslandClock.wallTime(level), inputs);"));
        assertFalse(publisher.contains("clock.publish("));
    }

    private static int firstCall(org.objectweb.asm.tree.InsnList code, String name) {
        for (var instruction : code) {
            if (instruction instanceof org.objectweb.asm.tree.MethodInsnNode call && call.name.equals(name)) {
                return code.indexOf(call);
            }
        }
        throw new AssertionError("Missing call to " + name);
    }

    private static Path mixinSource(String name) {
        Path root = Path.of("src/main");
        if (!Files.isDirectory(root)) root = Path.of("common").resolve(root);
        return root.resolve("java/com/axalotl/fabrolia/common/mixin/orderid").resolve(name);
    }
}
