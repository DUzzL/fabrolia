package probe;

import com.axalotl.fabrolia.common.regions.IslandMainCall;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Dedicated server probe. Force-load both chunks, place one torch at TARGET, then hoppers
 * at (4096,64,0) and (8192,64,0). Register the three mixins in Hooks.java.
 */
public final class BreakRace {
    private static final BlockPos TARGET = new BlockPos(8195, 64, 0);
    private static final CountDownLatch localDone = new CountDownLatch(1);
    private static final AtomicInteger drops = new AtomicInteger();
    private static volatile boolean ready, localTurn;
    private static volatile Thread miner;
    private static boolean local;

    public static void tick(Level level, BlockPos pos) {
        if (!IslandMainCall.inIslandTick()) return;
        if (pos.getX() == 8192) {
            ready = true;
            if (localTurn && localDone.getCount() != 0) {
                local = level.destroyBlock(TARGET, true);
                localDone.countDown();
            }
        } else if (pos.getX() == 4096 && ready && miner == null) {
            miner = Thread.currentThread();
            boolean remote = level.destroyBlock(TARGET, true);
            // If Main did the whole operation, B gets its turn after A instead.
            awaitLocal();
            String result = "remote=" + remote + " local=" + local + " drops=" + drops;
            if (remote == local || drops.get() != 1) throw new AssertionError(result);
            System.out.println("BREAK_PASS " + result);
        }
    }

    public static void afterRead(BlockPos pos) {
        if (Thread.currentThread() == miner && !localTurn && pos.equals(TARGET)) awaitLocal();
    }

    private static void awaitLocal() {
        localTurn = true;
        try {
            if (!localDone.await(5, TimeUnit.SECONDS)) throw new AssertionError("owner did not tick");
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    public static void spawned(Entity entity) {
        if (entity instanceof ItemEntity item && item.getItem().is(Items.TORCH)) {
            drops.addAndGet(item.getItem().getCount());
        }
    }
}
