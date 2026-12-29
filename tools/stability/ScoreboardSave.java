package scoreboardcheck.mixin;

import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.level.storage.SavedDataStorage;
import net.minecraft.world.scores.ScoreboardSaveData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;

/** Test-only Fabric mixin. Touch 'save-team' on a disposable server to run it. */
@Mixin(MinecraftServer.class)
public class ScoreboardSave {
    @Inject(method = "logTickMethodTime", at = @At("HEAD"))
    private void checkTeam(CallbackInfo ci) throws Exception {
        if (!Files.deleteIfExists(Path.of("save-team"))) return;
        var server = (MinecraftServer) (Object) this;
        var storage = server.getDataStorage();
        storage.saveAndJoin();
        var name = Component.literal("Red Team");
        var team = server.getScoreboard().addPlayerTeam("red");
        team.setDisplayName(name);

        // Hold the write chain until after the same component has been edited in place.
        var prior = new CompletableFuture<Void>();
        var chain = SavedDataStorage.class.getDeclaredField("pendingWriteFuture");
        chain.setAccessible(true);
        chain.set(storage, prior);
        try {
            if (!server.saveEverything(true, false, false)) throw new AssertionError("no world saved");
            name.append(" changed");
        } finally {
            prior.complete(null);
        }
        ((CompletableFuture<?>) chain.get(storage)).get(10, java.util.concurrent.TimeUnit.SECONDS);
        var path = server.getWorldPath(LevelResource.DATA).resolve("minecraft/scoreboard.dat");
        var root = NbtIo.readCompressed(path, NbtAccounter.unlimitedHeap());
        var ops = server.registryAccess().createSerializationContext(NbtOps.INSTANCE);
        var saved = ScoreboardSaveData.TYPE.codec().parse(ops, root.getCompoundOrEmpty("data")).getOrThrow();
        var red = saved.getData().teams().stream().filter(t -> t.name().equals("red")).findFirst().orElseThrow();
        String written = red.displayName().orElseThrow().getString();
        System.out.println("TEAM-SAVE " + written);
        if (!written.equals("Red Team")) throw new AssertionError("late edit changed the pending file");
    }
}
