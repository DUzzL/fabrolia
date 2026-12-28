package gossipcheck.mixin;

import com.axalotl.fabrolia.common.mixin.timer.VillagerTimerAccessor;
import com.axalotl.fabrolia.common.regions.IslandClock;
import com.axalotl.fabrolia.common.regions.IslandCommands;
import com.axalotl.fabrolia.common.regions.IslandRegistry;
import com.axalotl.fabrolia.common.regions.TimerClocks;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.level.storage.ServerLevelData;
import net.minecraft.world.level.storage.TagValueOutput;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.nio.file.Files;
import java.nio.file.Path;

/** Test-only Fabric mixin. Touch 'save-gossip' on a young disposable world to run it. */
@Mixin(MinecraftServer.class)
public class GossipSave {
    @Inject(method = "logTickMethodTime", at = @At("HEAD"))
    private void checkGossip(CallbackInfo ci) throws Exception {
        if (!Files.deleteIfExists(Path.of("save-gossip"))) return;
        var level = ((MinecraftServer) (Object) this).overworld();
        var data = (ServerLevelData) level.getLevelData();
        long wall = IslandClock.wallTime(level);
        if (!IslandCommands.quiesceAllExcept(null)) throw new AssertionError("already fenced");
        try {
            var villager = EntityTypes.VILLAGER.create(level, EntitySpawnReason.COMMAND);
            var timers = (VillagerTimerAccessor) villager;
            var stamped = (TimerClocks.Stamped) villager;
            var constructor = IslandRegistry.PIsland.class.getDeclaredConstructor(long.class, long.class);
            constructor.setAccessible(true);
            stamped.fabrolia$setTimerBasis(constructor.newInstance(1L, 24_099L));
            if (wall >= 23_999L) throw new AssertionError("expected wall time to trail the gossip interval");
            timers.fabrolia$setLastGossipDecayTime(100L);
            var output = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, level.registryAccess());
            villager.saveWithoutId(output);
            long saved = output.buildResult().getLong("LastGossipDecay").orElseThrow();
            long afterSave = timers.fabrolia$lastGossipDecayTime();
            var decay = Villager.class.getDeclaredMethod("maybeDecayGossip");
            decay.setAccessible(true);
            data.setGameTime(24_099L);
            decay.invoke(villager);
            boolean early = timers.fabrolia$lastGossipDecayTime() != afterSave;
            data.setGameTime(24_100L);
            decay.invoke(villager);
            long afterDue = timers.fabrolia$lastGossipDecayTime();
            System.out.println("GOSSIP-SAVE saved=" + saved + " expected=" + (wall - 23_999L)
                    + " restored=" + afterSave + " after-due=" + afterDue);
            if (early || saved != wall - 23_999L || afterSave != 100L || afterDue != 24_100L) {
                throw new AssertionError("saving changed the villager's decay interval");
            }
        } finally {
            data.setGameTime(wall);
            IslandCommands.releaseAllExcept();
        }
    }
}
