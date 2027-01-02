package com.axalotl.fabrolia.neoforge.compat;

import com.axalotl.fabrolia.common.regions.ForeignMainWork;
import net.neoforged.bus.EventBus;
import net.neoforged.bus.ListenerList;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.entity.player.PlayerDestroyItemEvent;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import net.neoforged.neoforge.event.entity.player.UseItemOnBlockEvent;
import net.neoforged.neoforge.event.level.BlockEvent;
import net.neoforged.neoforge.event.level.NoteBlockEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

/** Listeners to clicks on blocks and to their placement ({@link ForeignMainWork#listensToBlockUse}). */
public final class BlockUseListeners {

    private BlockUseListeners() {}

    /** The bus has no public way to ask. If it changes, clicks stay on the server thread. */
    public static BooleanSupplier find() {
        List<ListenerList> lists = new ArrayList<>();
        try {
            var list = EventBus.class.getDeclaredMethod("getListenerList", Class.class);
            list.setAccessible(true);
            for (Class<?> event : List.of(PlayerInteractEvent.RightClickBlock.class, UseItemOnBlockEvent.class,
                    BlockEvent.EntityPlaceEvent.class, BlockEvent.EntityMultiPlaceEvent.class,
                    NoteBlockEvent.Change.class, PlayerDestroyItemEvent.class)) {
                lists.add((ListenerList) list.invoke(NeoForge.EVENT_BUS, event));
            }
        } catch (ReflectiveOperationException | RuntimeException changed) {
            return () -> true;
        }
        return () -> {
            for (ListenerList list : lists) if (list.getListeners().length > 0) return true;
            return false;
        };
    }
}
