package com.axalotl.fabrolia.common.mixin.entity.spawn;

import com.axalotl.fabrolia.api.fastutil.AtomicMobCategoryCounts;
import com.axalotl.fabrolia.api.spawn.FabroliaLocalCapView;
import com.axalotl.fabrolia.api.spawn.FabroliaSpawnStateView;
import com.axalotl.fabrolia.common.ParallelProcessor;
import com.axalotl.fabrolia.common.parallelised.utils.LocalCapPackReservation;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import it.unimi.dsi.fastutil.objects.Object2IntMaps;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LocalMobCapCalculator;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.PotentialCalculator;
import net.minecraft.world.level.biome.MobSpawnSettings;
import net.minecraft.world.level.chunk.ChunkAccess;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.concurrent.atomic.AtomicIntegerArray;

@Mixin(NaturalSpawner.SpawnState.class)
public abstract class SpawnStateMixin implements FabroliaSpawnStateView {

    @Shadow @Final private PotentialCalculator spawnPotential;
    @Shadow @Final private LocalMobCapCalculator localMobCapCalculator;

    @Mutable @Shadow @Final private Object2IntOpenHashMap<MobCategory> mobCategoryCounts;
    @Mutable @Shadow @Final private Object2IntMap<MobCategory> unmodifiableMobCategoryCounts;

    @Shadow
    private boolean canSpawnForCategoryGlobal(MobCategory mobCategory) {
        throw new AssertionError("shadow");
    }

    // Both overwrites stay public so they never narrow an access-widened target.
    // Global cap is tick-entry only and local cap is reserved per pack in NaturalSpawnerMixin.

    /**
     * @author Fabrolia
     * @reason A SpawnState spans region workers; candidate costs must remain method-local.
     */
    @Overwrite
    public boolean canSpawn(EntityType<?> type, Level level, BlockPos testPos, ChunkAccess chunk) {
        MobSpawnSettings.MobSpawnCost cost = level.environmentAttributes()
                .getValue(EnvironmentAttributes.NATURAL_MOB_SPAWNS, testPos)
                .getMobSpawnCost(type);
        if (cost == null) {
            return true;
        }
        double charge = cost.charge();
        double energyChange = this.spawnPotential.getPotentialEnergyChange(testPos, charge);
        return energyChange <= cost.energyBudget();
    }

    /**
     * @author Fabrolia
     * @reason Select the accepted mob's own spawn cost, never another worker's last check.
     */
    @Overwrite
    public void afterSpawn(Mob mob, ChunkAccess chunk) {
        EntityType<?> type = mob.getType();
        BlockPos pos = mob.blockPosition();
        // Re-read at the accepted position: a prior check may belong to another region/type/biome.
        MobSpawnSettings.MobSpawnCost cost = mob.level().environmentAttributes()
                .getValue(EnvironmentAttributes.NATURAL_MOB_SPAWNS, pos)
                .getMobSpawnCost(type);
        double charge = cost == null ? 0.0 : cost.charge();
        this.spawnPotential.addCharge(pos, charge);
        MobCategory category = type.getCategory();
        this.mobCategoryCounts.addTo(category, 1);
        this.localMobCapCalculator.addMob(ChunkPos.containing(pos), category);
    }

    @Unique private AtomicIntegerArray fabrolia$backing;

    @Inject(method = "<init>", at = @At("TAIL"))
    private void fabrolia$initAtomicCounts(int spawnableChunkCount, Object2IntOpenHashMap<MobCategory> mobCategoryCounts, PotentialCalculator spawnPotential, LocalMobCapCalculator localMobCapCalculator, CallbackInfo ci) {
        MobCategory[] categories = ParallelProcessor.CATEGORIES;
        int n = categories.length;
        AtomicIntegerArray atomic = new AtomicIntegerArray(n);
        for (int i = 0; i < n; i++) {
            atomic.set(i, this.mobCategoryCounts.getInt(categories[i]));
        }

        AtomicMobCategoryCounts view = new AtomicMobCategoryCounts(atomic);
        this.mobCategoryCounts = view;
        this.unmodifiableMobCategoryCounts = Object2IntMaps.unmodifiable(view);
        this.fabrolia$backing = atomic;
    }

    @Override
    public AtomicIntegerArray fabrolia$countsBacking() {
        return this.fabrolia$backing;
    }

    @Override
    public boolean fabrolia$canSpawnForCategoryGlobal(MobCategory cat) {
        return this.canSpawnForCategoryGlobal(cat);
    }

    @Override
    public int fabrolia$tryReserveLocalPack(MobCategory cat, long packedChunkPos) {
        return ((FabroliaLocalCapView) this.localMobCapCalculator)
                .fabrolia$tryReservePack(packedChunkPos, cat.ordinal(), LocalCapPackReservation.PACK_RESERVE);
    }

    @Override
    public boolean fabrolia$serialLocalCap() {
        return ((FabroliaLocalCapView) this.localMobCapCalculator).fabrolia$serialLane();
    }

    @Override
    public void fabrolia$releaseLocalPack(MobCategory cat, long packedChunkPos, int token) {
        ((FabroliaLocalCapView) this.localMobCapCalculator)
                .fabrolia$releasePack(packedChunkPos, cat.ordinal(), token);
    }
}
