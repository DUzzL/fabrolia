package com.axalotl.fabrolia.common.mixin.server;

import com.axalotl.fabrolia.common.parallelised.utils.FabroliaTrackingDirtyFlag;
import com.axalotl.fabrolia.common.parallelised.utils.LoadedPearlIndexAccess;
import com.axalotl.fabrolia.common.parallelised.utils.PearlSectionMembershipAccess;
import com.axalotl.fabrolia.common.parallelised.utils.SpawnCensus;
import com.axalotl.fabrolia.common.regions.EntityResidencyAccess;
import com.axalotl.fabrolia.common.regions.FabroliaLocks;
import com.axalotl.fabrolia.common.regions.RestingEntities;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.projectile.throwableitemprojectile.ThrownEnderpearl;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.level.entity.EntitySectionStorage;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

@Mixin(PersistentEntitySectionManager.Callback.class)
public abstract class PersistentEntitySectionManagerCallbackMixin
        implements PearlSectionMembershipAccess, EntityResidencyAccess {

    @Final @Shadow private EntityAccess entity;
    @Shadow private volatile long currentSectionKey;
    @Shadow private volatile EntitySection<EntityAccess> currentSection;

    @Unique private PersistentEntitySectionManager<?> fabrolia$outerManager;
    @Unique private volatile long fabrolia$residentSectionKey = NO_SECTION;
    @Unique private volatile boolean fabrolia$pendingRemoval = false;
    @Unique private final AtomicBoolean fabrolia$onRemoveFired = new AtomicBoolean();

    /** Thrown pearls only; recovery lookups use tryLock so login/save never blocks on entity-move hooks. */
    @Unique private ReentrantLock fabrolia$pearlSectionLock;

    @Inject(method = "<init>", at = @At("TAIL"))
    private void fabrolia$captureOuter(PersistentEntitySectionManager<?> entity, EntityAccess currentSectionKey, long currentSection, EntitySection<?> section, CallbackInfo ci) {
        this.fabrolia$outerManager = entity;
        if (this.entity instanceof ThrownEnderpearl) {
            this.fabrolia$pearlSectionLock = new ReentrantLock();
        }
        this.fabrolia$residentSectionKey = this.currentSectionKey;
    }

    @Override
    public long fabrolia$residentSection(Entity expected) {
        if (expected != this.entity || this.fabrolia$onRemoveFired.get()
                || this.fabrolia$pendingRemoval || this.currentSection == null) return NO_SECTION;
        return this.fabrolia$residentSectionKey;
    }

    @Override
    @SuppressWarnings("unchecked")
    public boolean fabrolia$isResident(Entity expected, long sectionKey) {
        if (sectionKey == NO_SECTION || fabrolia$residentSection(expected) != sectionKey) return false;
        EntitySection<EntityAccess> section = this.currentSection;
        EntitySectionStorage<EntityAccess> storage =
                (EntitySectionStorage<EntityAccess>) this.fabrolia$outerManager.sectionStorage;
        if (section == null || storage.getSection(sectionKey) != section) return false;
        boolean present = section.getEntities().anyMatch(candidate -> candidate == expected);
        return present && this.currentSection == section && storage.getSection(sectionKey) == section
                && fabrolia$residentSection(expected) == sectionKey;
    }

    /** Idempotency guard: setRemoved can race between worker tick and chunk unload. */
    @Inject(method = "onRemove", at = @At("HEAD"), cancellable = true)
    private void fabrolia$onRemoveIdempotent(Entity.RemovalReason reason, CallbackInfo ci) {
        if (!fabrolia$onRemoveFired.compareAndSet(false, true)) {
            ci.cancel();
            return;
        }
        this.fabrolia$residentSectionKey = NO_SECTION;
        if (this.entity instanceof ThrownEnderpearl pearl
                && this.fabrolia$outerManager instanceof LoadedPearlIndexAccess index) {
            index.fabrolia$unindexLoadedPearl(pearl);
        }
    }

    @SuppressWarnings("unchecked")
    @WrapOperation(method = "onRemove", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/entity/EntitySection;remove(Lnet/minecraft/world/level/entity/EntityAccess;)Z"))
    private boolean fabrolia$wrapRemoveInOnRemove(EntitySection<EntityAccess> section, EntityAccess entity, Operation<Boolean> original) {
        this.fabrolia$pendingRemoval = true;
        if (original.call(section, entity)) return true;

        long actualKey = SectionPos.asLong(entity.blockPosition());
        if (actualKey != this.currentSectionKey) {
            EntitySectionStorage<EntityAccess> storage = (EntitySectionStorage<EntityAccess>) this.fabrolia$outerManager.sectionStorage;
            EntitySection<EntityAccess> actualSection = storage.getSection(actualKey);
            if (actualSection != null && actualSection != section && original.call(actualSection, entity)) {
                this.currentSection = actualSection;
                this.currentSectionKey = actualKey;
                return true;
            }
        }
        return false;
    }

    @Override
    @SuppressWarnings("unchecked")
    public boolean fabrolia$isResidentPearl(PersistentEntitySectionManager<?> manager, Entity expected) {
        if (manager != this.fabrolia$outerManager || expected != this.entity || this.fabrolia$onRemoveFired.get()) {
            return false;
        }
        ReentrantLock lock = this.fabrolia$pearlSectionLock;
        if (lock == null || !lock.tryLock()) return false;
        try {
            if (this.fabrolia$onRemoveFired.get()) return false;
            EntitySection<EntityAccess> section = this.currentSection;
            long sectionKey = this.currentSectionKey;
            EntitySectionStorage<EntityAccess> storage = (EntitySectionStorage<EntityAccess>) manager.sectionStorage;
            if (section != null && storage.getSection(sectionKey) == section) {
                boolean[] exact = {false};
                section.getEntities().forEach(candidate -> {
                    if (candidate == expected) exact[0] = true;
                });
                // onRemove does not take this lock; recheck after the scan so removing entities aren't adopted.
                return exact[0] && storage.getSection(sectionKey) == section && !this.fabrolia$onRemoveFired.get();
            }
            return false;
        } finally {
            lock.unlock();
        }
    }

    @WrapMethod(method = "onMove")
    private void fabrolia$onMove(Operation<Void> original) {
        if (this.fabrolia$pendingRemoval) return;
        if (this.entity instanceof ThrownEnderpearl) {
            ReentrantLock lock = this.fabrolia$pearlSectionLock;
            lock.lock();
            try {
                // Only bracket the vanilla section transfer, not downstream census/tracking hooks.
                original.call();
            } finally {
                lock.unlock();
            }
        } else if (SectionPos.asLong(this.entity.blockPosition()) == this.currentSectionKey) {
            original.call();
        } else {
            // Serialize concurrent cross-island setPos moves so the entity cannot end up in two sections.
            synchronized (FabroliaLocks.entityLock(this)) {
                original.call();
            }
        }
        long sectionKey = this.currentSectionKey;
        if (this.fabrolia$residentSectionKey != sectionKey) {
            this.fabrolia$residentSectionKey = sectionKey;
            if (this.entity instanceof Entity moved && RestingEntities.holds(moved)
                    && this.fabrolia$outerManager instanceof RestingEntities.Manager manager) {
                manager.fabrolia$restingEntityMoved(moved);
            }
        }
        fabrolia$afterMove();
    }

    /** Skip unlocked vanilla section transfer if another island changed position/key after the check above. */
    @ModifyExpressionValue(method = "onMove", at = @At(value = "FIELD", opcode = Opcodes.GETFIELD, ordinal = 0,
            target = "Lnet/minecraft/world/level/entity/PersistentEntitySectionManager$Callback;currentSectionKey:J"),
            require = 0)
    private long fabrolia$sectionUnderLock(long key, @Local(ordinal = 0) long section) {
        return section == key || this.fabrolia$pearlSectionLock != null
                || Thread.holdsLock(FabroliaLocks.entityLock(this)) ? key : section;
    }

    @Unique
    private void fabrolia$afterMove() {
        // VMP's next tracking pass must not be skipped after a section change.
        FabroliaTrackingDirtyFlag.markDirty();
        if (this.fabrolia$pendingRemoval) {
            this.currentSection.remove(this.entity);
        }
        if (this.entity instanceof Entity e && e.level() instanceof ServerLevel serverLevel) {
            SpawnCensus.update(serverLevel, e, null);
        }
    }
}
