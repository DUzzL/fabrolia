import net.minecraft.core.UUIDUtil;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;

import java.io.IOException;
import java.nio.file.Path;

/** Separate process. Only reads the test player's offline snapshots, never loads a mod. */
public class ReadPearls {
    public static void main(String[] files) throws IOException {
        for (String file : files) {
            var player = NbtIo.readCompressed(Path.of(file), NbtAccounter.create(8L << 20));
            var pearls = player.getListOrEmpty("ender_pearls");
            if (pearls.size() > 1) {
                throw new IllegalStateException(file + ": multiple saved projectiles for a single throw");
            }
            if (pearls.isEmpty()) {
                System.out.println("SAVED none");
                continue;
            }
            var pearl = pearls.getCompound(0).orElseThrow();
            var dimension = pearl.getString("ender_pearl_dimension").orElseThrow();
            var z = pearl.getListOrEmpty("Pos").getDouble(2).orElseThrow();
            var id = pearl.read("UUID", UUIDUtil.CODEC).orElseThrow();
            System.out.println("SAVED " + dimension + " " + pearl.getIntOr("PortalCooldown", 0) + " " + z + " " + id);
        }
    }
}
