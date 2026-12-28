package com.axalotl.fabrolia.common.save;

import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.google.common.collect.MapMaker;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.RegistryOps;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.scores.ScoreboardSaveData;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Per-{@code SavedDataStorage} table of encodes deferred from the collecting thread to the write task.
 * Scoreboard packing copies the table but can still reference mutable text; detach that text before the handoff.
 * Empty placeholder tags act as weak identity keys (since {@link CompoundTag#equals} compares content
 * and dropped write tasks must free their snapshots).
 */
public final class DeferredSavedDataEncodes {
    private static final Logger LOGGER = LoggerFactory.getLogger("Fabrolia-Save");

    private final Map<CompoundTag, Encode> pending = new MapMaker().weakKeys().makeMap();
    private final Consumer<Throwable> fatalSink;

    public DeferredSavedDataEncodes() {
        this(DeferredSavedDataEncodes::publishFatal);
    }

    DeferredSavedDataEncodes(Consumer<Throwable> fatalSink) {
        this.fatalSink = fatalSink;
    }

    /** Encodes on {@code resolve}: {@code encoder} receives a snapshot-only copy of {@code data}. */
    public CompoundTag encodeOrDefer(SavedData data, RegistryOps<Tag> ops, Function<SavedData, CompoundTag> encoder) {
        if (data.getClass() != ScoreboardSaveData.class) {
            return encoder.apply(data);
        }
        ScoreboardSaveData live = (ScoreboardSaveData) data;
        CompoundTag placeholder = new CompoundTag();
        pending.put(placeholder, new Encode(live, ScoreboardSnapshot.detach(live.getData(), ops), encoder));
        return placeholder;
    }

    /**
     * Resolves a placeholder to its encoded tag, returns {@code tag} unchanged if not deferred,
     * or returns {@code null} on failure (re-marking dirty and publishing fatal without breaking
     * the storage's write chain).
     */
    public @Nullable CompoundTag resolve(CompoundTag tag) {
        Encode encode = pending.remove(tag);
        if (encode == null) {
            return tag;
        }
        try {
            return encode.encoder.apply(new ScoreboardSaveData(encode.snapshot));
        } catch (Throwable failure) {
            encode.live.setDirty();
            fatalSink.accept(failure);
            return null;
        }
    }

    private static void publishFatal(Throwable failure) {
        Throwable winner = RegionScheduler.publishFatalAndSelectWinner(failure);
        LOGGER.error("Deferred SavedData encode failed; vanilla would have thrown on the saving thread", winner);
    }

    private record Encode(ScoreboardSaveData live, ScoreboardSaveData.Packed snapshot,
                          Function<SavedData, CompoundTag> encoder) {
    }
}
