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

/** Listeners to clicks on blocks and to their placement ({@link ForeignMainWork#listensToBlockUse}). */
public final class BlockUseListeners {

    private static final List<ListenerList> LISTS = lists();
    private static volatile boolean listening = true;

    private BlockUseListeners() {}

    /** The bus builds its lists without a lock, so only Main asks it. */
    public static void refresh() {
        listening = LISTS == null || LISTS.stream().anyMatch(list -> list.getListeners().length > 0);
    }

    public static boolean listening() {
        return listening;
    }

    /** The bus has no public way to ask. If it changes, clicks stay on the server thread. */
    private static List<ListenerList> lists() {
        List<ListenerList> lists = new ArrayList<>();
        try {
            var list = EventBus.class.getDeclaredMethod("getListenerList", Class.class);
            list.setAccessible(true);
            for (Class<?> event : List.of(PlayerInteractEvent.RightClickBlock.class, UseItemOnBlockEvent.class,
                    BlockEvent.EntityPlaceEvent.class, BlockEvent.EntityMultiPlaceEvent.class,
                    NoteBlockEvent.Change.class, PlayerDestroyItemEvent.class)) {
                lists.add((ListenerList) list.invoke(NeoForge.EVENT_BUS, event));
            }
            return lists;
        } catch (ReflectiveOperationException | RuntimeException changed) {
            return null;
        }
    }
}
