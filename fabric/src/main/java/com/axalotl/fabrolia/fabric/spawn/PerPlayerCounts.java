package com.axalotl.fabrolia.fabric.spawn;

import com.axalotl.fabrolia.common.parallelised.utils.AreaCaps;
import dev.lambdacraft.perplayerspawns.access.ServerChunkCacheMixinAccess;
import dev.lambdacraft.perplayerspawns.util.PlayerDistanceMap;
import dev.lambdacraft.perplayerspawns.util.PlayerMobCountMap;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.item.Items;

/** One view for every spawn state in a level, including transient island states. */
public final class PerPlayerCounts {
    private static final int CATEGORIES = MobCategory.values().length;

    public interface Source extends ServerChunkCacheMixinAccess {
        PerPlayerCounts fabrolia$playerCounts();
    }

    public interface Ranges {
        void fabrolia$bind(AreaCaps<ServerPlayer, Entity> caps);
    }

    public final AreaCaps<ServerPlayer, Entity> caps = new AreaCaps<>(CATEGORIES);
    public final PlayerDistanceMap ranges = new PlayerDistanceMap();

    public PerPlayerCounts(int radius) {
        caps.radius(radius);
        ((Ranges) (Object) ranges).fabrolia$bind(caps);
    }

    public static PerPlayerCounts of(ServerLevel level) {
        return ((Source) level.getChunkSource()).fabrolia$playerCounts();
    }

    public boolean full(MobCategory group, long chunk) {
        return caps.full(chunk, group.ordinal(), group.getMaxInstancesPerChunk());
    }

    /** The stock writable holder is per spawn state. Its explicit additions
     *  must not become persistent, level-wide entity charges. */
    public static final class StateView extends PlayerMobCountMap {
        private PerPlayerCounts counts;
        private AreaCaps.Additions<ServerPlayer> additions;

        public StateView(PerPlayerCounts counts) {
            this.counts = counts;
        }

        public synchronized void bind(PerPlayerCounts next) {
            counts = next;
        }

        @Override public synchronized int getPlayerMobCount(ServerPlayer player, MobCategory group) {
            int category = group.ordinal();
            int live = counts.caps.count(player, category);
            return additions == null ? live : live + additions.count(player, category);
        }

        @Override public synchronized void incrementPlayerMobCount(ServerPlayer player, MobCategory group) {
            if (additions == null) additions = new AreaCaps.Additions<>();
            additions.increment(player, group.ordinal(), CATEGORIES);
        }

        public synchronized boolean full(MobCategory group, long chunk) {
            return counts.caps.full(chunk, group.ordinal(), group.getMaxInstancesPerChunk(), additions);
        }

        public synchronized boolean reserve(PerPlayerCounts candidateLevel, Mob mob, long chunk, MobCategory group) {
            return candidateLevel.caps.reserve(mob, chunk, group.ordinal(), group.getMaxInstancesPerChunk(),
                    counts == candidateLevel ? additions : null);
        }
    }

    /** The inventory belongs to the player's tick thread, not Main's chunk pass. */
    public static void display(ServerPlayer player) {
        if ((!player.isCreative() && !player.isSpectator())
                || !player.getMainHandItem().is(Items.GLISTERING_MELON_SLICE.builtInRegistryHolder())) return;
        var caps = of(player.level()).caps;
        var nearby = caps.covering(player.chunkPosition().pack());
        var text = new StringBuilder().append(caps.coveredChunks()).append(" Chunks stored. ");
        int monsters = MobCategory.MONSTER.ordinal();
        if (player.isCreative()) {
            int mine = caps.count(player, monsters);
            int max = mine;
            ServerPlayer highest = player;
            for (ServerPlayer other : nearby) {
                int n = caps.count(other, monsters);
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
                        .append(caps.count(other, monsters)).append(", ");
            }
        }
        player.sendSystemMessage(Component.literal(text.toString()), true);
    }
}
