package com.axalotl.fabrolia.common.parallelised.utils;

import com.axalotl.fabrolia.common.mixin.entity.ProjectileOwnerAccessor;
import com.axalotl.fabrolia.common.mixin.world.ServerLevelEntityManagerAccessor;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityReference;
import net.minecraft.world.entity.projectile.throwableitemprojectile.ThrownEnderpearl;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * Mitigates vanilla's player-pearl load collision (MC-306936), where
 * {@code ThrownEnderpearl.readAdditionalSaveData} registers a candidate with its owner before
 * {@code ServerLevel.addWithUUID} rejects a duplicate UUID. Preflight adopts an already-loaded
 * canonical pearl before construction; late-race {@link #rejected} detaches the rejected object
 * and either adopts the canonical pearl or places a temporary ticket if it is in a HIDDEN section.
 */
public final class PearlLoadRecovery {

    private static final Logger LOG = LoggerFactory.getLogger("Fabrolia-PearlLoad");
    private static final int BURST = 32;
    private static final long LOG_INTERVAL_NANOS = 10_000_000_000L;
    private static final AtomicLong EVENTS = new AtomicLong();
    private static final AtomicLong LAST_LOG_NANOS = new AtomicLong();
    private static final LongAdder SUPPRESSED = new LongAdder();

    private PearlLoadRecovery() {}

    /** Playerdata HEAD preflight when the saved UUID already resolves in the level. */
    public static void preexisting(ServerPlayer expectedOwner, Entity existing) {
        if (adopt(expectedOwner, existing, "preflight")) {
            return;
        }
        emit("preflight-collision", expectedOwner,
                "uuid=" + existing.getUUID() + " existing=" + existing.getType()
                        + " existingRemoved=" + existing.isRemoved());
    }

    /** Suppress a stale saved-level record only when another level holds the same owner's live pearl. */
    public static boolean migratedPreexisting(ServerPlayer expectedOwner, Entity existing) {
        return adopt(expectedOwner, existing, "migrated-preflight");
    }

    /** Public UUID lookup plus hidden-inclusive PESM pearl index fallback (validating visible pearls too). */
    public static Entity loadedEntity(ServerLevel level, UUID uuid) {
        Entity visible = level.getEntity(uuid);
        if (visible != null && !(visible instanceof ThrownEnderpearl)) {
            return visible;
        }
        Object manager = ((ServerLevelEntityManagerAccessor) level).fabrolia$entityManager();
        ThrownEnderpearl indexed = ((LoadedPearlIndexAccess) manager).fabrolia$loadedPearl(uuid);
        return indexed;
    }

    /** Late-race cleanup after a failed {@code ServerLevel.addWithUUID}. */
    public static void rejected(ServerLevel attemptedLevel, Entity rejected) {
        if (!(rejected instanceof ThrownEnderpearl candidate)) {
            return;
        }
        UUID ownerUuid = ownerUuid(candidate);
        if (ownerUuid == null) {
            return;
        }
        ServerPlayer owner = attemptedLevel.getServer().getPlayerList().getPlayer(ownerUuid);
        if (owner == null) {
            return;
        }

        if (candidate.isRemoved()) {
            if (PearlRegistration.noLongerBelongsToOwner(candidate.getRemovalReason())) {
                owner.deregisterEnderPearl(candidate);
            }
            emit("rejected-removed-candidate", owner,
                    "uuid=" + candidate.getUUID() + " reason=" + candidate.getRemovalReason());
            return;
        }

        // Deregister only this exact rejected identity (readAdditionalSaveData registered it before addWithUUID).
        owner.deregisterEnderPearl(candidate);

        Entity existing = loadedEntity(attemptedLevel, candidate.getUUID());
        if (existing != null && existing != candidate && adopt(owner, existing, "late-race")) {
            return;
        }

        // Hidden-section collision: place a temporary vanilla ticket at the saved position so the canonical pearl
        // loads.
        ServerPlayer.placeEnderPearlTicket(attemptedLevel, candidate.chunkPosition());
        emit("hidden-recovery-ticket", owner,
                "uuid=" + candidate.getUUID() + " chunk=" + candidate.chunkPosition()
                        + " dim=" + attemptedLevel.dimension().identifier()
                        + " visibleCollision=" + (existing == null ? "none" : existing.getType()));
    }

    public static void stalePlayerSave(ServerPlayer stale, ServerPlayer current) {
        emit("stale-session-save-blocked", stale,
                "current=" + (current == null ? "none" : current.getName().getString())
                        + " staleRemoval=" + stale.getRemovalReason());
    }

    public static void stalePlayerPearlRemoval(
            ServerPlayer stale, ServerPlayer current, int handedOff) {
        emit("stale-session-pearl-unload-blocked", stale,
                "current=" + (current == null ? "none" : current.getName().getString())
                        + " handedOff=" + handedOff
                        + " staleRemoval=" + stale.getRemovalReason());
    }

    public static void duplicatePlayerRemoval(ServerPlayer stale, ServerPlayer current) {
        emit("duplicate-player-remove-blocked", stale,
                "current=" + (current == null ? "none" : current.getName().getString())
                        + " staleRemoval=" + stale.getRemovalReason());
    }

    private static boolean adopt(ServerPlayer expectedOwner, Entity existing, String stage) {
        if (!(existing instanceof ThrownEnderpearl canonical) || canonical.isRemoved()) {
            return false;
        }
        UUID canonicalOwner = ownerUuid(canonical);
        if (!expectedOwner.getUUID().equals(canonicalOwner)) {
            return false;
        }
        if (!(canonical.level() instanceof ServerLevel canonicalLevel)) {
            return false;
        }

        expectedOwner.registerEnderPearl(canonical);
        ServerPlayer.placeEnderPearlTicket(canonicalLevel, canonical.chunkPosition());
        emit("canonical-reused", expectedOwner,
                "stage=" + stage + " uuid=" + canonical.getUUID()
                        + " chunk=" + canonical.chunkPosition()
                        + " dim=" + canonicalLevel.dimension().identifier());
        return true;
    }

    /** Owner UUID stays readable even when player and pearl are in different dimensions. */
    private static UUID ownerUuid(ThrownEnderpearl pearl) {
        EntityReference<Entity> reference =
                ((ProjectileOwnerAccessor) (Object) pearl).fabrolia$getOwnerReference();
        return reference == null ? null : reference.getUUID();
    }

    private static void emit(String kind, ServerPlayer owner, String detail) {
        long event = EVENTS.incrementAndGet();
        long now = System.nanoTime();
        long last = LAST_LOG_NANOS.get();
        boolean allowed = event <= BURST
                || (now - last >= LOG_INTERVAL_NANOS
                    && LAST_LOG_NANOS.compareAndSet(last, now));
        if (!allowed) {
            SUPPRESSED.increment();
            return;
        }
        long suppressed = SUPPRESSED.sumThenReset();
        LOG.warn("[pearl-load] {} owner={}({}) {} events={} suppressed={}",
                kind, owner.getName().getString(), owner.getUUID(), detail, event, suppressed);
    }
}
