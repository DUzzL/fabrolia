package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import com.axalotl.fabrolia.common.testsupport.TestSources;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static com.axalotl.fabrolia.common.testsupport.TestSources.section;

/**
 * Pins every venue that resolves a player's open menu or block-break progress
 * ({@link PlayerRemoteState}): island admission refuses the player, and each Main
 * venue runs the vanilla body under the global fence when that state points into
 * another island than the one Main claims.
 */
final class PlayerRemoteStateWiringTest {

    @Test
    void islandAdmissionRefusesAPlayerWithRemoteState() throws Exception {
        String a5 = TestSources.fabroliaSourceOrThrow("common/regions/AsyncIslandPlayerTicks.java");
        String eligible = section(a5, "private static boolean eligible(ServerPlayer player",
                "private static boolean islandVenueAvailable(");
        int portal = eligible.indexOf("guard.fabrolia$isPortalPending()");
        int remote = eligible.indexOf(
                "if (PlayerRemoteState.leavesIslandVenue(player)) return false;", portal);
        int loaded = eligible.indexOf("player.connection.hasClientLoaded()", remote);
        assertTrue(portal >= 0 && remote > portal && loaded > remote,
                "eligible() is shared by tryRunEarly, the Main listener gate and venue reattach");
        String cause = section(a5, "private static String ineligibleCause(",
                "private static String earlyAdmissionFallbackCause(");
        assertTrue(cause.contains(
                "if (PlayerRemoteState.leavesIslandVenue(player)) return \"state in another island\";"));
        String early = section(a5, "public static boolean tryRunEarly(Region region, ServerPlayer player)",
                "long token = region.domain.tickToken();");
        assertTrue(early.contains("|| !eligible(player, level, kind)) {"));
    }

    @Test
    void mainSyncDrainServesRemotePlayerTreesAsFencedTasks() throws Exception {
        String scheduler = TestSources.fabroliaSourceOrThrow("common/regions/RegionScheduler.java");
        String batched = section(scheduler, "private static boolean drainMainSyncBatched(",
                "buckets.add(mainClaimOwnerOf(queued.entity()), queued);");
        int poll = batched.indexOf("while ((queued = MAIN_SYNC.poll()) != null) {");
        int route = batched.indexOf("queued = fenceRemotePlayerState(queued);", poll);
        int fenced = batched.indexOf("if (queued.allIslandsFenced()) {", route);
        assertTrue(poll >= 0 && route > poll && fenced > route,
                "the poll decides before the fenced branch and before any bucket");
        String route0 = section(scheduler, "private static MainSyncTask fenceRemotePlayerState(",
                "private static boolean drainMainSyncTicks(DrainMode mode)");
        assertTrue(route0.contains("PlayerRemoteState.treeReachesOutsideIsland(queued.entity())"));
        assertTrue(route0.contains("return queued.withAllIslandsFenced();"));
        String fencedRun = section(scheduler, "private static void runOneMainSync(MainSyncTask queued)",
                "private static final ThreadLocal<java.util.ArrayList<MainSyncTask>> DEFERRED_TAILS");
        assertTrue(fencedRun.contains("if (queued.allIslandsFenced()) {")
                && fencedRun.contains("AsyncIslandPlayerTicks.runFencedMainMutation("));
    }

    @Test
    void mainPlayerBodiesEscalateToTheFenceAfterTheirClaim() throws Exception {
        String scheduler = TestSources.fabroliaSourceOrThrow("common/regions/RegionScheduler.java");
        assertTrue(section(scheduler, "private static void runMainSyncEntityTask(MainSyncTask queued)",
                "private static void runOneMainSync(")
                .contains("runPlayerTickWithMainClaim(e, queued, null, PlayerRemoteState.FENCE_ENTITY_TICK);"));
        String body = section(scheduler, "private static void runClaimedEntityBody(",
                "private static void runWithMainEntityClaim(Entity entity, Runnable body,");
        int test = body.indexOf(
                "remoteStateFence != null && PlayerRemoteState.treeReachesOutsideIsland(entity)");
        int fence = body.indexOf(
                "AsyncIslandPlayerTicks.runFencedMainMutation(remoteStateFence, body);",
                test);
        int plain = body.indexOf("runSuccessBodyIfHealthy(body);", fence);
        assertTrue(test >= 0 && fence > test && plain > fence);
        String claim = section(scheduler, "private static void runWithMainEntityClaim(Entity entity, Runnable body,",
                "Publishes a failed Main operation into the generation's first-wins fatal slot");
        assertEquals(2, TestSources.overlappingOccurrences(claim, "runClaimedEntityBody(entity, body, remoteStateFence);"),
                "owner-gap body and claimed body");
        int revalidate = claim.indexOf("&& !owner.retired) {");
        int claimed = claim.indexOf("runClaimedEntityBody(entity, body, remoteStateFence);", revalidate);
        assertTrue(revalidate >= 0 && claimed > revalidate,
                "the escalation decision follows the claim wait and its revalidation");
    }

    @Test
    void mainListenerTicksUseThePlayerTickClaim() throws Exception {
        String a5 = TestSources.fabroliaSourceOrThrow("common/regions/AsyncIslandPlayerTicks.java");
        String direct = section(a5, "public static void runMainListenerTick(",
                "private static boolean cancelDirectMainListenerTick(");
        assertTrue(direct.contains("RegionScheduler.runListenerTickWithMainClaim(player, () -> {"));
        assertTrue(!direct.contains("runWithMainEntityClaim("));
        String deferred = section(a5, "lease.execute(() -> RegionScheduler.runListenerTickWithMainClaim(player, () -> {",
                "private record DeferredPhysicalDisconnect(");
        assertTrue(deferred.contains("}, null));"));
        // Both listener ticks take the player-tick claim with the listener fence and follow the
        // player into another level (owner crash 2026-12-12 20:40:06).
        String scheduler = TestSources.fabroliaSourceOrThrow("common/regions/RegionScheduler.java");
        assertTrue(section(scheduler, "public static void runListenerTickWithMainClaim(",
                "private static void runClaimedEntityBody(")
                .contains("PlayerRemoteState.FENCE_LISTENER_TICK, true);"));
        // A Nether transfer captured during the direct tick's claim wait: the tick is queued behind
        // the transfer's marker, never run against a player the worker is moving.
        String cancel = section(a5, "private static boolean cancelDirectMainListenerTick(",
                "private static MainExecutionLease beginMainListenerTick(");
        int ownership = cancel.indexOf("A5 direct listener changed ownership during claim");
        int nether = cancel.indexOf("NetherPortalPlayerAccess.PlayerReservation nether = state.netherReservation;",
                ownership);
        int queued = cancel.indexOf(
                "enqueueMainIngressLocked(state, listener, InboundPacket.listenerTick(listener, body));", nether);
        int finished = cancel.indexOf("return true;", queued);
        assertTrue(ownership > 0 && nether > ownership && queued > nether && finished > queued);
    }

    /** Buttons of mods: a claim only while a menu is open, other payloads can come every tick. */
    @Test
    void modPayloadsClaimTheIslandWhileAMenuIsOpen() throws Exception {
        String payload = section(
                TestSources.fabroliaSourceOrThrow("common/mixin/server/PlayerInteractionOwnerMixin.java"),
                "private void fabrolia$ownMenuPayload(", "\n    }\n");
        assertTrue(payload.contains(
                "if (fabrolia$rawEntry() || this.player.containerMenu == this.player.inventoryMenu) body.run();"));
        assertTrue(payload.contains("else withMenuOwner(body);"));
    }

    @Test
    void menuPacketsTakeTheFenceForARemoteMenu() throws Exception {
        String mixin = TestSources.fabroliaSourceOrThrow("common/mixin/server/PlayerInteractionOwnerMixin.java");
        for (String handler : new String[]{
                "fabrolia$ownContainerClick", "fabrolia$ownButtonClick",
                "fabrolia$ownSelectTrade", "fabrolia$ownPlaceRecipe",
                "fabrolia$ownRenameItem", "fabrolia$ownSetBeacon",
                "fabrolia$ownContainerClose", "fabrolia$ownSlotState",
                "fabrolia$ownBundleSelection"}) {
            String wrap = section(mixin, "private void " + handler + "(", "@WrapMethod");
            assertTrue(wrap.contains("runVanillaPacketBody(this::withMenuOwner,"), handler);
        }
        String menu = section(mixin, "private void withMenuOwner(Runnable body) {",
                "private void withPlayerOwner(Runnable body) {");
        int raw = menu.indexOf("!fabrolia$rawEntry()");
        int remote = menu.indexOf(".reachesOutsideOwnIsland(this.player)", raw);
        int linked = menu.indexOf(".menuReachesLinkedIsland(this.player)", remote);
        int replay = menu.indexOf("AsyncIslandPlayerTicks.inPacketReplay(this.player)", linked);
        int fail = menu.indexOf("throw AsyncIslandPlayerTicks.packetInteractionFailure(", replay);
        int fence = menu.indexOf("AsyncIslandPlayerTicks.runFencedMainMutation(", fail);
        assertTrue(menu.contains("PlayerRemoteState.FENCE_MENU_PACKET, body);"));
        int local = menu.indexOf("withPlayerOwner(body);", fence);
        assertTrue(raw >= 0 && remote > raw && linked > remote && replay > linked && fail > replay
                && fence > fail && local > fence);
    }

    /** A worker must not close a remote barrel or click in it: that changes another island's blocks. */
    @Test
    void packetsOfARemoteMenuGoToMain() throws Exception {
        String policy = TestSources.fabroliaSourceOrThrow("common/regions/AsyncIslandPacketPolicy.java");
        String menus = section(policy, "private static final Set<Class<?>> MENU_PACKETS = Set.of(", ");");
        for (String packet : new String[]{"ContainerClick", "ContainerClose", "ContainerButtonClick",
                "ContainerSlotStateChanged", "SelectTrade", "PlaceRecipe", "RenameItem", "SetBeacon",
                "SelectBundleItem"}) {
            assertTrue(menus.contains("Serverbound" + packet + "Packet.class"), packet);
        }
        assertTrue(section(policy, "static boolean requiresMainInteraction(", "\n    }\n").contains(
                "if (MENU_PACKETS.contains(packet.getClass())) return PlayerRemoteState.remoteMenuOpen(player);"));
    }

    @Test
    void menuAnchorIsRecordedWhereTheMenuIsOpenedAndValidated() throws Exception {
        String player = TestSources.fabroliaSourceOrThrow("common/mixin/server/ServerPlayerMixin.java");
        assertTrue(player.contains("com.axalotl.fabrolia.common.regions.PlayerRemoteState.Access {"));
        String open = section(player,
                "method = \"initMenu(Lnet/minecraft/world/inventory/AbstractContainerMenu;)V\"",
                "fabrolia$anchorValidatedMenu");
        assertTrue(open.contains("At(\"HEAD\")") && open.contains(
                "fabrolia$menuAnchor = com.axalotl.fabrolia.common.regions.PlayerRemoteState.opened("));
        String provider = section(player,
                "@WrapMethod(method = \"openMenu(Lnet/minecraft/world/MenuProvider;)Ljava/util/OptionalInt;\")",
                "\n    }\n");
        int later = provider.indexOf("PlayerRemoteState.opensLater(");
        int named = provider.indexOf("fabrolia$menuProvider = provider;", later);
        int opens = provider.indexOf("return original.call(provider);", named);
        assertTrue(later > 0 && named > later && opens > named
                && provider.indexOf("fabrolia$menuProvider = outer;", opens) > opens);
        String valid = section(player, "method = {\"tick()V\", \"doTick()V\"},",
                "@WrapMethod(method = \"teleport");
        assertTrue(valid.contains("stillValid(Lnet/minecraft/world/entity/player/Player;)Z"));
        assertTrue(valid.contains("if (menu == this.inventoryMenu) return valid;"));
        assertTrue(valid.contains("PlayerRemoteState.validated("));
        int closing = valid.indexOf("PlayerRemoteState.closesOnMain(");
        assertTrue(closing > 0 && valid.indexOf("if (closing == null) return false;", closing) > closing,
                "a menu in the own island closes at once, as in vanilla");
        String mixins = Files.readString(resource("fabrolia.common.mixins.json"));
        assertTrue(mixins.contains("\"server.ServerPlayerGameModeDestroyAccessor\""));
        String accessor = TestSources.fabroliaSourceOrThrow("common/mixin/server/ServerPlayerGameModeDestroyAccessor.java");
        for (String field : new String[]{"isDestroyingBlock", "destroyPos",
                "hasDelayedDestroy", "delayedDestroyPos"}) {
            assertTrue(accessor.contains("@Accessor(\"" + field + "\")"), field);
        }
    }

    /**
     * A chest minecart, a donkey or a villager can leave the player's island while its menu is open. With the
     * place of the player as anchor the player's worker went on working in the menu and closed it there.
     */
    @Test
    void theMenuOfAnEntityFollowsTheEntity() throws Exception {
        String state = TestSources.fabroliaSourceOrThrow("common/regions/PlayerRemoteState.java");
        assertTrue(section(state, "private static MenuAnchor openAnchor(", "\n    }\n")
                .contains("anchor.menu() == menu ? anchor.current() : null;"));
        String current = section(state, "MenuAnchor current() {", "\n        }\n");
        assertTrue(current.contains("entity.level() instanceof ServerLevel now")
                && current.contains("long place = entity.chunkPosition().pack();"));
        String opened = section(state, "public static MenuAnchor opened(", "\n    }\n");
        int block = opened.indexOf("BlockEntity block = blockOf(provider, menu);");
        int entity = opened.indexOf("Entity entity = provider instanceof Entity own ? own : entityOf(menu);", block);
        assertTrue(block > 0 && entity > block
                && opened.indexOf("player.chunkPosition().pack()", entity) > entity);
        assertTrue(section(state, "public static MenuAnchor closesOnMain(", "\n    }\n")
                .contains("return worksElsewhere(player, now)"));
        String mixins = Files.readString(resource("fabrolia.common.mixins.json"));
        assertTrue(mixins.contains("\"server.MerchantMenuTraderAccessor\"")
                && mixins.contains("\"server.MountMenuAccessor\""));
        assertTrue(mixins.contains("\"server.CompoundContainerAccessor\"")
                && state.contains("((CompoundContainerAccessor) chest).fabrolia$first()"),
                "a double chest's menu names the chest only through both halves");
        String reserved = TestSources.fabroliaSourceOrThrow("common/mixin/entity/ContainerMenuPortalReservationMixin.java");
        assertTrue(reserved.contains("isSourceMutationBlocked(PlayerRemoteState.mountOrTraderOf(this))"),
                "a donkey that waits for its portal has left the level in vanilla");
    }

    /** A mount's menu closes the open menu as openMenu does. */
    @Test
    void theMenuOfAMountWaitsLikeEveryOther() throws Exception {
        String player = TestSources.fabroliaSourceOrThrow("common/mixin/server/ServerPlayerMixin.java");
        for (String mount : new String[]{"horse", "nautilus"}) {
            String name = "open" + Character.toUpperCase(mount.charAt(0)) + mount.substring(1) + "Inventory";
            String wrap = section(player, "@WrapMethod(method = \"" + name + "\")", "\n    }\n");
            int later = wrap.indexOf("if (!PlayerRemoteState.opensLater(self, " + mount + ", () -> self." + name + "(");
            assertTrue(later > 0 && wrap.indexOf("original.call(" + mount + ", container);", later) > later, name);
        }
    }

    /**
     * Pre-4: the topology-gap publication settles its claim without the body once the player left
     * the level during the claim wait (sibling of the owner's pre-3 listener crash). The predicate
     * compares the level read before the claim, then, under the tracker monitor, accepts only a
     * receipt that is no longer installed and whose tracker retired or session disconnected;
     * anything else keeps the claim helper's fail-stop. The claim does not follow the player.
     */
    @Test
    void topologyGapPublicationSettlesWhenItsPlayerLeftTheLevel() throws Exception {
        String tracking = TestSources.fabroliaSourceOrThrow("common/regions/IslandEntityTracking.java");
        String publication = section(tracking, "static void finishTopologyGapPublicationOnMain(",
                "private static boolean topologyGapPublicationLeftLevel(");
        int level = publication.indexOf("net.minecraft.world.level.Level level = player.level();");
        int claim = publication.indexOf("RegionScheduler.runWithMainEntityClaim(player, () -> {", level);
        int settle = publication.indexOf("}, () -> topologyGapPublicationLeftLevel(receipt, level));", claim);
        assertTrue(level > 0 && claim > level && settle > claim);
        assertTrue(!publication.contains("runListenerTickWithMainClaim"),
                "the publication belongs to the old level's tracker and never follows the player");
        String predicate = section(tracking, "private static boolean topologyGapPublicationLeftLevel(",
                "/** Schedules a physical-Main publication required by ownership/topology. */");
        int same = predicate.indexOf("if (receipt.player().level() == level) return false;");
        int monitor = predicate.indexOf("synchronized (tracker) {", same);
        int retired = predicate.indexOf(
                "if (!AsyncIslandPlayerTicks.trackingTopologyGapRetiredLocked(receipt)) return false;", monitor);
        int counted = predicate.indexOf("TOPOLOGY_GAP_LEVEL_SETTLES.increment();", retired);
        assertTrue(same > 0 && monitor > same && retired > monitor && counted > retired);
        String a5 = TestSources.fabroliaSourceOrThrow("common/regions/AsyncIslandPlayerTicks.java");
        String terminal = section(a5, "static boolean trackingTopologyGapRetiredLocked(TrackingTopologyGap receipt) {",
                "static Boolean trackingTopologyGapPublicationIfReady(");
        assertTrue(terminal.contains("!Thread.holdsLock(receipt.tracker)"));
        assertTrue(terminal.contains("return receipt.state.trackingTopologyGap == null"));
        assertTrue(terminal.contains("== IslandPlayerTurnSession.Phase.DISCONNECTED"));
        assertTrue(terminal.contains("== IslandTrackedEntityAccess.TRACKING_RETIRED);"));
        assertTrue(!terminal.contains("trackingTopologyGap = null"), "a pure read");
        assertTrue(TestSources.fabroliaSourceOrThrow("common/regions/PlayerTickOrder.java").contains(
                "\" d12TopologyGapLevelSettles=\" + IslandEntityTracking.TOPOLOGY_GAP_LEVEL_SETTLES.sum()"));
    }

    /**
     * Pre-4 (P2 crash, run f264-p4h5-cutdc-2): the post-physics late close enters its Main
     * handoff in the cut that terminalizes the late half, by one CAS from the exact LATE_RUNNING
     * claim. No receipt in Main's task queue schedules it later, so a topology rebuild (whose
     * quiesce waits for this close) never sees the closed turn in ISLAND_READY with its
     * lifecycle mutation pending. The pending-ingress close keeps its receipt; the topology-gap
     * guard keeps accepting the pending mutation only in MAIN_HANDOFF.
     */
    @Test
    void postPhysicsLateCloseEntersItsMainHandoffInItsOwnCut() throws Exception {
        String a5 = TestSources.fabroliaSourceOrThrow("common/regions/AsyncIslandPlayerTicks.java");
        String close = section(a5, "private static void completeRealLateSuccess(",
                "static final LongAdder LATE_CLOSE_HANDOFFS = new LongAdder();");
        int required = close.indexOf("boolean handoffRequired = terminalHandoffRequiredLocked(");
        int branch = close.indexOf("if (handoffRequired && postPhysicsHandoff) {", required);
        int into = close.indexOf("closeRealLateIntoMainHandoffLocked(pending);", branch);
        int receipt = close.indexOf(
                "receipt = prepareTurnHandoffLocked(pending.state, pending.player);", into);
        assertTrue(required > 0 && branch > required && into > branch && receipt > into);
        assertEquals(1, TestSources.overlappingOccurrences(close, "completeRealLate(pending.permit)"),
                "only the receipt branch terminalizes to ISLAND_READY");

        String handoff = section(a5, "private static void closeRealLateIntoMainHandoffLocked(",
                "private static void recordRealLateTerminalLocked(");
        int lock = handoff.indexOf("if (!Thread.holdsLock(state)) {");
        int prepare = handoff.indexOf(
                "state.session.prepareRealLateMainHandoff(pending.permit).orElseThrow(", lock);
        int publish = handoff.indexOf(
                "publishPreparedMainHandoffLocked(state, pending.player, handoff, false, () -> {",
                prepare);
        int terminal = handoff.indexOf("recordRealLateTerminalLocked(pending, true);", publish);
        int counted = handoff.indexOf("LATE_CLOSE_HANDOFFS.increment();", terminal);
        assertTrue(lock > 0 && prepare > lock && publish > prepare && terminal > publish
                && counted > terminal);

        String closer = section(a5, "private static final class MainHandoffContinuation",
                "private boolean landEarly(long boundNanos) {");
        int cas = closer.indexOf("acceptPreparedMainHandoffLocked(state, handoff);");
        int writes = closer.indexOf("if (afterAccept != null) afterAccept.run();", cas);
        int accepted = closer.indexOf("executionState = ACCEPTED;", writes);
        assertTrue(cas > 0 && writes > cas && accepted > writes,
                "the late close's writes follow the session CAS and precede ACCEPTED");

        assertTrue(!a5.contains("schedulePostPhysicsMainHandoff"),
                "no Main task moves a closed late half into its handoff");
        String turnReceipt = section(a5, "private static final class TurnHandoffReceipt",
                "private static final class LifecycleHandoffBatch");
        assertTrue(!turnReceipt.contains("PendingLate"));

        String session = TestSources.fabroliaSourceOrThrow("common/regions/IslandPlayerTurnSession.java");
        String prepareLate = section(session,
                "public Optional<MainHandoff<P>> prepareRealLateMainHandoff(EarlyPermit<P> permit) {",
                "public boolean acceptMainHandoff(MainHandoff<P> handoff) {");
        assertTrue(prepareLate.contains("permit.owner.kind != PlayerKind.REAL"));
        assertTrue(prepareLate.contains("isClaim(observed, Phase.LATE_RUNNING, permit)"));
        assertTrue(prepareLate.contains("new MainHandoff<>(this, observed, observed.terminal())"));

        String guard = section(a5, "private static String topologyGapBindingFailuresLocked(",
                "static void handoffPostPhysicsTrackingGapLocked(");
        assertEquals(2, TestSources.overlappingOccurrences(guard, "phase != IslandPlayerTurnSession.Phase.MAIN_HANDOFF"),
                "the guard stays strict outside MAIN_HANDOFF");
        assertTrue(TestSources.fabroliaSourceOrThrow("common/regions/PlayerTickOrder.java").contains(
                "\" d12LateCloseHandoffs=\" + AsyncIslandPlayerTicks.LATE_CLOSE_HANDOFFS.sum()"));
    }

    private static Path resource(String name) {
        Path root = Path.of("").toAbsolutePath();
        while (root != null) {
            Path direct = root.resolve("src/main/resources").resolve(name);
            Path common = root.resolve("common/src/main/resources").resolve(name);
            if (Files.isRegularFile(direct)) return direct;
            if (Files.isRegularFile(common)) return common;
            root = root.getParent();
        }
        throw new IllegalStateException("cannot locate resource: " + name);
    }
}
