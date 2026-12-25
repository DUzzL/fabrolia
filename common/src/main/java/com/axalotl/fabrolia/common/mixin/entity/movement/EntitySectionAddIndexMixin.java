package com.axalotl.fabrolia.common.mixin.entity.movement;

import com.axalotl.fabrolia.common.parallelised.utils.SpawnIndex;
import com.axalotl.fabrolia.common.regions.CopperSectionAccess;
import com.axalotl.fabrolia.common.regions.RegionizedServer;
import com.axalotl.fabrolia.common.utils.PearlSectionScan;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.ClassInstanceMultiMap;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.animal.golem.CopperGolem;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.level.entity.Visibility;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Ensures every entity entering an accessible (or always-ticking) {@link EntitySection}
 * is tracked in {@link SpawnIndex} — covering vanilla adds, section moves, and chunk-system
 * restores that bypass {@code startTracking}. Runs at {@code add} {@code RETURN} after the
 * section mutation so a concurrent census purge cannot drop the entry.
 */
@Mixin(value = EntitySection.class, priority = 900)
public abstract class EntitySectionAddIndexMixin<T extends EntityAccess>
        implements CopperSectionAccess, PearlSectionScan.Section {

    @Shadow
    private Visibility chunkStatus;

    @Shadow @Final private ClassInstanceMultiMap<T> storage;
    @Unique private Object fabrolia$copperLock;
    @Unique private long fabrolia$copperChunk;
    @Unique private boolean fabrolia$attached;
    // Null in every section that has never contained a server copper golem. Do not walk or
    // populate a native class bucket on a visibility change in those sections.
    @Unique private ServerLevel fabrolia$copperLevel;

    @Override
    public Iterable<?> fabrolia$entities() {
        return this.storage;
    }

    @Inject(method = "<init>", at = @At("RETURN"))
    private void fabrolia$initCopperLock(CallbackInfo ci) {
        this.fabrolia$copperLock = new Object();
    }

    @Unique private Object fabrolia$copperLock() {
        Object lock = this.fabrolia$copperLock;
        return lock != null ? lock : this;
    }

    @Override public void fabrolia$bindCopperSection(long chunkKey) {
        synchronized (fabrolia$copperLock()) {
            fabrolia$copperChunk = chunkKey;
            fabrolia$attached = true;
        }
    }

    @Override public void fabrolia$seedTrackedCopper(RegionizedServer runtime) {
        synchronized (fabrolia$copperLock()) {
            if (fabrolia$copperLevel == runtime.level && fabrolia$attached
                    && chunkStatus != null && chunkStatus.isAccessible()) {
                fabrolia$publishCopper(runtime, true);
            }
        }
    }

    @Override public void fabrolia$detachCopperSection() {
        synchronized (fabrolia$copperLock()) {
            if (fabrolia$attached && fabrolia$copperLevel != null) {
                fabrolia$publishCopper(RegionizedServer.copperSectionRuntime(fabrolia$copperLevel, false), false);
            }
            fabrolia$attached = false;
        }
    }

    @Unique private void fabrolia$publishCopper(RegionizedServer runtime, boolean accessible) {
        if (runtime == null) return;
        for (CopperGolem golem : storage.find(CopperGolem.class)) {
            runtime.updateCopperSection(fabrolia$copperChunk, golem, accessible);
        }
    }

    @ModifyReturnValue(method = "updateChunkStatus", at = @At("RETURN"), require = 1)
    private Visibility fabrolia$copperVisibility(Visibility previous, Visibility status) {
        boolean accessible = status != null && status.isAccessible();
        if (accessible != (previous != null && previous.isAccessible())) {
            synchronized (fabrolia$copperLock()) {
                if (fabrolia$attached && fabrolia$copperLevel != null) {
                    fabrolia$publishCopper(RegionizedServer.copperSectionRuntime(fabrolia$copperLevel, accessible), accessible);
                }
            }
        }
        return previous;
    }

    @ModifyReturnValue(method = "remove", at = @At("RETURN"), require = 1)
    private boolean fabrolia$copperRemoved(boolean removed, T entity) {
        if (removed && entity instanceof CopperGolem golem) {
            synchronized (fabrolia$copperLock()) {
                if (fabrolia$copperLevel != null) {
                    var runtime = RegionizedServer.copperSectionRuntime(fabrolia$copperLevel, false);
                    if (runtime != null) runtime.updateCopperSection(fabrolia$copperChunk, golem, false);
                }
            }
        }
        return removed;
    }

    @Inject(method = "add", at = @At("RETURN"))
    private void fabrolia$indexOnAdd(T entityAccess, CallbackInfo ci) {
        if (!(entityAccess instanceof Entity e)) {
            return;
        }
        if (!(e.level() instanceof ServerLevel sl)) {
            return;
        }
        Visibility vis;
        if (e instanceof CopperGolem golem) {
            synchronized (fabrolia$copperLock()) {
                vis = this.chunkStatus;
                if (fabrolia$attached) {
                    fabrolia$copperLevel = sl;
                    if (vis != null && vis.isAccessible()) {
                        var runtime = RegionizedServer.copperSectionRuntime(sl, true);
                        if (runtime != null) runtime.updateCopperSection(fabrolia$copperChunk, golem, true);
                    }
                }
            }
        } else {
            vis = this.chunkStatus;
        }
        if ((vis == null || !vis.isAccessible()) && !entityAccess.isAlwaysTicking()) {
            return;
        }
        SpawnIndex.ensurePresent(sl, e);
    }
}
