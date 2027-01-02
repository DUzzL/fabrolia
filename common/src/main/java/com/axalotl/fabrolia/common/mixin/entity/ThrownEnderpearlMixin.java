package com.axalotl.fabrolia.common.mixin.entity;

import com.axalotl.fabrolia.common.parallelised.utils.PearlOwnerSessionAccess;
import com.axalotl.fabrolia.common.parallelised.utils.PlayerDimensionTransition;
import com.axalotl.fabrolia.common.platform.PearlLanding;
import com.axalotl.fabrolia.common.platform.PlatformUtils;
import com.axalotl.fabrolia.common.regions.AsyncIslandPlayerTicks;
import com.axalotl.fabrolia.common.regions.IslandCommands;
import com.axalotl.fabrolia.common.regions.NetherPortalTransfers;
import com.axalotl.fabrolia.common.regions.PearlLandings;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.common.regions.RegionWorkerThread;
import com.axalotl.fabrolia.common.regions.RegionalPlayerEntityTicksV2;
import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.Difficulty;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.Relative;
import net.minecraft.world.entity.monster.Endermite;
import net.minecraft.world.entity.projectile.throwableitemprojectile.ThrowableItemProjectile;
import net.minecraft.world.entity.projectile.throwableitemprojectile.ThrownEnderpearl;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.NetherPortalBlock;
import net.minecraft.world.level.portal.TeleportTransition;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

import java.util.IdentityHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * Routes worker-ticked ender-pearl player teleports onto Main under the all-island fence.
 *
 * <p>On a region worker, {@code onHit} short-circuits at {@code isAcceptingMessages} and
 * re-runs the player branch (landing hook, endermite, portal cooldown, teleport, damage, sound)
 * on Main after re-validating owner lifecycle; logout drains open landings first
 * ({@link PearlLandings}). Flight and stasis stay on the pearl's island.
 */
@Mixin(ThrownEnderpearl.class)
public abstract class ThrownEnderpearlMixin implements NetherPortalTransfers.ResumingPearl {
    @Unique
    private BlockPos fabrolia$netherEntry;
    @Unique
    private int fabrolia$sourceCooldown;

    @Override
    public BlockPos fabrolia$netherEntry() {
        return this.fabrolia$netherEntry;
    }

    @Override
    public int fabrolia$sourceCooldown() {
        return this.fabrolia$sourceCooldown;
    }

    @Override
    public void fabrolia$setNetherEntry(BlockPos entry, int sourceCooldown) {
        this.fabrolia$netherEntry = entry;
        this.fabrolia$sourceCooldown = sourceCooldown;
    }

    // Resume before gravity/movement and after vanilla's owner-death check; keep contact on
    // refused admission so ticket renewal still runs. Both sides call super.tick().
    @WrapWithCondition(method = "tick", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/projectile/throwableitemprojectile/ThrowableItemProjectile;tick()V"),
            require = 2, allow = 2)
    private boolean fabrolia$resumeBeforeFlight(ThrowableItemProjectile pearl) {
        BlockPos entry = this.fabrolia$netherEntry;
        if (entry == null || !(pearl.level() instanceof ServerLevel level)) return true;
        if (NetherPortalTransfers.submit(pearl, (NetherPortalBlock) Blocks.NETHER_PORTAL, entry, level)) {
            // Synchronous vanilla path; a queued transfer consumes it at execution.
            this.fabrolia$netherEntry = null;
            pearl.portalProcess = null;
        }
        return false;
    }

    @Unique
    private static final AtomicLong fabrolia$ownerAliveLogNanos = new AtomicLong();

    @Unique
    private static final LongAdder fabrolia$ownerAlivePrevented = new LongAdder();

    /**
     * Prevents region workers from mistaking a transient cross-dimension removal or live
     * session replacement for owner death during {@code tick}; real death and logout stay vanilla.
     */
    @WrapOperation(method = "tick",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/Entity;isAlive()Z"))
    private boolean fabrolia$ownerRemovalIsNotDeath(Entity owner, Operation<Boolean> original) {
        boolean vanillaAlive = original.call(owner);
        if (vanillaAlive
                || !(Thread.currentThread() instanceof RegionWorkerThread)
                || !(owner instanceof ServerPlayer player)) {
            return vanillaAlive;
        }

        boolean dimensionTransition = PlayerDimensionTransition.contains(player) && !player.isDeadOrDying();
        ServerPlayer successor = null;
        ServerPlayer cursor = player;
        boolean liveSuccessorChain = true;
        IdentityHashMap<ServerPlayer, Boolean> seen = new IdentityHashMap<>();
        seen.put(player, Boolean.TRUE);
        // Bound the session chain defensively (normal login/shadow is one hop).
        for (int hop = 0; !dimensionTransition && hop < 8; hop++) {
            var access = (PearlOwnerSessionAccess) cursor;
            ServerPlayer next = access.fabrolia$pearlSessionSuccessor();
            if (next == null) break;
            if (next == cursor || seen.put(next, Boolean.TRUE) != null) {
                liveSuccessorChain = false;
                successor = null;
                break;
            }
            liveSuccessorChain &= access.fabrolia$pearlSessionReplacementWasLive();
            successor = next;
            cursor = next;
        }
        boolean liveReplacement = liveSuccessorChain
                && successor != null
                && ((successor.isAlive() && !successor.isDeadOrDying())
                    || (PlayerDimensionTransition.contains(successor) && !successor.isDeadOrDying()));
        if (!dimensionTransition && !liveReplacement) {
            return vanillaAlive;
        }

        fabrolia$ownerAlivePrevented.increment();
        long now = System.nanoTime();
        long last = fabrolia$ownerAliveLogNanos.get();
        if (now - last > 1_000_000_000L && fabrolia$ownerAliveLogNanos.compareAndSet(last, now)) {
            LoggerFactory.getLogger("Fabrolia-Pearl").warn(
                    "[pearl] prevented owner-wide false-death cleanup for live player {} ({}) "
                            + "removal={} changingDimension={} health={} successor={} thread={} total={}",
                    player.getName().getString(), player.getUUID(), player.getRemovalReason(),
                    player.isChangingDimension(), player.getHealth(),
                    successor == null ? "<dimension-transition>"
                            : successor.getName().getString() + "/" + successor.getUUID(),
                    Thread.currentThread().getName(), fabrolia$ownerAlivePrevented.sum());
        }
        return true;
    }

    /**
     * Renew pearl tickets at &le;30 ticks while regions are active so deferred main-thread
     * renewal and slight island lag do not burn through vanilla's 2-tick margin.
     */
    @WrapOperation(method = "tick",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ServerPlayer;registerAndUpdateEnderPearlTicket(Lnet/minecraft/world/entity/projectile/throwableitemprojectile/ThrownEnderpearl;)J"))
    private long fabrolia$tightenPearlRenewal(ServerPlayer owner, ThrownEnderpearl pearl,
                                              Operation<Long> original) {
        long timer = original.call(owner, pearl);
        return RegionScheduler.isActive() ? Math.min(timer, 30L) : timer;
    }

    /** Fence Main-thread pearl landings (e.g. from the global domain) before touching an island-owned owner. */
    @WrapMethod(method = "onHit")
    private void fabrolia$fenceMainPearlLanding(HitResult hitResult, Operation<Void> original) {
        ThrownEnderpearl self = (ThrownEnderpearl) (Object) this;
        if (Thread.currentThread() instanceof RegionWorkerThread
                || !RegionScheduler.isActive()
                || IslandCommands.fenceWindowHeld()
                || !(self.level() instanceof ServerLevel level)
                || !RegionalPlayerEntityTicksV2.isPhysicalServerThread(level.getServer())
                || self.getOwner() == null) {
            original.call(hitResult);
            return;
        }
        AsyncIslandPlayerTicks.runFencedMainMutation("pearl landing on Main", () -> original.call(hitResult));
    }

    @WrapOperation(method = "onHit",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/network/ServerGamePacketListenerImpl;isAcceptingMessages()Z"))
    private boolean fabrolia$routePlayerTeleportToMain(ServerGamePacketListenerImpl connection,
                                                       Operation<Boolean> original,
                                                       @Local(argsOnly = true) HitResult hitResult) {
        if (!(Thread.currentThread() instanceof RegionWorkerThread)) {
            return original.call(connection);
        }

        ThrownEnderpearl self = (ThrownEnderpearl) (Object) this;
        if (!(self.level() instanceof ServerLevel level) || !(self.getOwner() instanceof ServerPlayer player)) {
            return original.call(connection);
        }

        if (!original.call(connection)) return false;
        if (!fabrolia$ownerTeleportAllowed(player, level)) return false;

        Vec3 teleportPos = self.oldPosition();
        Vec3 hitPosition = self.position();
        boolean portalCooldown = self.isOnPortalCooldown();
        float endermiteRoll = self.getRandom().nextFloat();
        // Run under the all-island fence: endermite spawn writes the landing chunk.
        Runnable mainContinuation = () -> AsyncIslandPlayerTicks.runFencedMainMutation(
                "pearl landing teleport", () -> {
            // Drop if the owner died, slept, or was removed while queued; a closed connection
            // still lands so logout saves the player at the destination, matching vanilla.
            if (player.connection != connection
                    || player.isRemoved()
                    || !fabrolia$ownerTeleportAllowed(player, level)) {
                return;
            }
            // Loader landing hook before the endermite (the pearl is already discarded here).
            PearlLanding landing = PlatformUtils.onEnderPearlLand(
                    player, self, hitPosition, hitResult, teleportPos);
            if (landing.canceled()) {
                return;
            }

            if (endermiteRoll < 0.05F
                    && level.isSpawningMonsters()
                    && level.getLevelData().getDifficulty() != Difficulty.PEACEFUL) {
                Endermite endermite = EntityTypes.ENDERMITE.create(level, EntitySpawnReason.TRIGGERED);
                if (endermite != null) {
                    endermite.snapTo(player.getX(), player.getY(), player.getZ(),
                            player.getYRot(), player.getXRot());
                    level.addFreshEntity(endermite);
                }
            }

            if (portalCooldown) {
                player.setPortalCooldown();
            }

            ServerPlayer newOwner = player.teleport(new TeleportTransition(
                    level, landing.target(), Vec3.ZERO, 0.0F, 0.0F,
                    Relative.ROTATION, TeleportTransition.DO_NOTHING));
            if (newOwner != null) {
                newOwner.resetFallDistance();
                newOwner.resetCurrentImpulseContext();
                newOwner.hurtServer(landing.damageInArrivalLevel() ? newOwner.level() : player.level(),
                        self.damageSources().enderPearl(), landing.damage());
            }

            level.playSound(null, teleportPos.x, teleportPos.y, teleportPos.z,
                    SoundEvents.PLAYER_TELEPORT, SoundSource.PLAYERS);
        });
        RegionScheduler.enqueueGlobalMainOnly(
                ((PearlOwnerSessionAccess) player).fabrolia$pearlLandings().handOver(mainContinuation));
        return false;
    }

    @Unique
    private static boolean fabrolia$ownerTeleportAllowed(ServerPlayer player, ServerLevel sourceLevel) {
        return player.level() == sourceLevel
                ? player.isAlive() && !player.isSleeping()
                : player.isAlive() && player.canUsePortal(true);
    }

}
