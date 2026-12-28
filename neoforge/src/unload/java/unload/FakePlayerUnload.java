package unload;

import com.axalotl.fabrolia.common.regions.IslandMainCall;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.level.Level;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.common.util.FakePlayerFactory;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.tick.EntityTickEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

@EventBusSubscriber(modid = "fabrolia")
public final class FakePlayerUnload {
    private static volatile ArmorStand machine;
    private static volatile String result;

    @SubscribeEvent
    public static void start(ServerStartedEvent event) {
        var level = event.getServer().overworld();
        level.setChunkForced(0, 0, true);
        machine = new ArmorStand(level, 4, 64, 4);
        machine.setNoGravity(true);
        level.addFreshEntity(machine);
    }

    @SubscribeEvent
    public static void tick(EntityTickEvent.Pre event) {
        if (machine != event.getEntity() || result != null || !IslandMainCall.inIslandTick()) return;
        var server = machine.level().getServer();
        var home = server.overworld();
        var end = server.getLevel(Level.END);
        var local = FakePlayerFactory.getMinecraft(home);
        var remote = FakePlayerFactory.getMinecraft(end);
        boolean unloaded = IslandMainCall.runHere("unload fake players", () -> FakePlayerFactory.unloadLevel(end));
        result = unloaded && remote != FakePlayerFactory.getMinecraft(end) && local == FakePlayerFactory.getMinecraft(home)
                ? "PASS" : "FAIL unload ran=" + unloaded + " remote reused=" + (remote == FakePlayerFactory.getMinecraft(end));
    }

    @SubscribeEvent
    public static void check(ServerTickEvent.Post event) {
        if (result == null && event.getServer().getTickCount() < 300) return;
        System.out.println("REGRESSION " + (result == null ? "TIMEOUT" : result));
        event.getServer().halt(false);
    }
}
