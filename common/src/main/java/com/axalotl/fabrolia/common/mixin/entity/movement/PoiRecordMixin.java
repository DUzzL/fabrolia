package com.axalotl.fabrolia.common.mixin.entity.movement;

import net.minecraft.world.entity.ai.village.poi.PoiRecord;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;

@Mixin(PoiRecord.class)
abstract class PoiRecordMixin {
    @Unique private static final VarHandle FABROLIA_FREE_TICKETS = fabrolia$freeTicketsHandle();

    @Unique
    private static VarHandle fabrolia$freeTicketsHandle() {
        try {
            return MethodHandles.lookup().findVarHandle(PoiRecord.class, "freeTickets", int.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    @Redirect(method = {"pack", "getFreeTickets", "acquireTicket", "releaseTicket", "hasSpace", "isOccupied"},
            at = @At(value = "FIELD", target = "Lnet/minecraft/world/entity/ai/village/poi/PoiRecord;freeTickets:I",
                    opcode = Opcodes.GETFIELD), require = 8, allow = 8)
    private int fabrolia$readFreeTickets(PoiRecord record) {
        return (int) FABROLIA_FREE_TICKETS.getVolatile(record);
    }

    // The record's stripe, not the volatile access, makes the ticket change atomic.
    @Redirect(method = {"acquireTicket", "releaseTicket"},
            at = @At(value = "FIELD", target = "Lnet/minecraft/world/entity/ai/village/poi/PoiRecord;freeTickets:I",
                    opcode = Opcodes.PUTFIELD), require = 2, allow = 2)
    private void fabrolia$writeFreeTickets(PoiRecord record, int tickets) {
        FABROLIA_FREE_TICKETS.setVolatile(record, tickets);
    }
}
