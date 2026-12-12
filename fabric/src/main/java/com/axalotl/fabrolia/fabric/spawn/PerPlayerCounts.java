package com.axalotl.fabrolia.fabric.spawn;

import com.axalotl.fabrolia.common.parallelised.utils.AreaCaps;
import dev.lambdacraft.perplayerspawns.Main;
import dev.lambdacraft.perplayerspawns.access.ServerChunkCacheMixinAccess;
import dev.lambdacraft.perplayerspawns.util.PlayerDistanceMap;
import dev.lambdacraft.perplayerspawns.util.PlayerMobCountMap;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.item.Items;

/** One view for every spawn state in a level, including transient island states. */
public final class PerPlayerCounts extends PlayerMobCountMap {
    public interface Source extends ServerChunkCacheMixinAccess {
        PerPlayerCounts fabrolia$playerCounts();
    }

    public interface Ranges {
        void fabrolia$bind(AreaCaps<ServerPlayer, Entity> caps);
    }

    public final AreaCaps<ServerPlayer, Entity> caps = new AreaCaps<>(Main.ENTITIES_CATEGORY_LENGTH);
    public final PlayerDistanceMap ranges = new PlayerDistanceMap();

    public PerPlayerCounts(int radius) {
        caps.radius(radius);
        ((Ranges) (Object) ranges).fabrolia$bind(caps);
    }

    public static PerPlayerCounts of(ServerLevel level) {
        return ((Source) level.getChunkSource()).fabrolia$playerCounts();
    }

    public static void onChange(ServerLevel level, Entity entity, long previous, MobCategory before,
                                long next, MobCategory after) {
        of(level).caps.change(entity, previous, before == null ? -1 : before.ordinal(),
                next, after == null ? -1 : after.ordinal());
    }

    @Override public int getPlayerMobCount(ServerPlayer player, MobCategory group) {
        return caps.count(player, group.ordinal());
    }

    @Override public void incrementPlayerMobCount(ServerPlayer player, MobCategory group) {
        throw new IllegalStateException("Live counts are owned by the entity census");
    }

    /** The inventory belongs to the player's tick thread, not Main's chunk pass. */
    public static void display(ServerPlayer player) {
        if ((!player.isCreative() && !player.isSpectator())
                || !player.getMainHandItem().is(Items.GLISTERING_MELON_SLICE)) return;
        var counts = of(player.level());
        var nearby = counts.ranges.getPlayersInRange(player.chunkPosition().pack());
        var text = new StringBuilder().append(counts.ranges.posMapSize()).append(" Chunks stored. ");
        if (player.isCreative()) {
            int mine = counts.getPlayerMobCount(player, MobCategory.MONSTER);
            int max = mine;
            ServerPlayer highest = player;
            for (ServerPlayer other : nearby) {
                int n = counts.getPlayerMobCount(other, MobCategory.MONSTER);
                if (n > max) {
                    max = n;
                    highest = other;
                }
            }
            text.append("Caps: You: ").append(mine).append("; Highest here - ")
                    .append(highest.getGameProfile().name()).append(": ").append(max);
        } else {
            text.append("Players affecting this chunk: ");
            for (ServerPlayer other : nearby) {
                text.append(other.getGameProfile().name()).append(' ')
                        .append(counts.getPlayerMobCount(other, MobCategory.MONSTER)).append(", ");
            }
        }
        player.sendSystemMessage(Component.literal(text.toString()), true);
    }
}
