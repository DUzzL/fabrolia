package com.axalotl.fabrolia.common.mixin.entity.sensor;

import com.axalotl.fabrolia.common.utils.SensorConditions;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import net.minecraft.world.entity.ai.sensing.Sensor;
import net.minecraft.world.entity.ai.targeting.TargetingConditions;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

/** A sensor sets the range and looks around with the conditions of its own thread, see {@link SensorConditions}. */
@Mixin(Sensor.class)
public abstract class SensorMixin {

    @Unique
    private static final String SENSOR = "Lnet/minecraft/world/entity/ai/sensing/Sensor;";
    @Unique
    private static final String CONDITIONS = ":Lnet/minecraft/world/entity/ai/targeting/TargetingConditions;";

    @ModifyExpressionValue(method = {"updateTargetingConditionRanges", "isEntityTargetable", "isEntityAttackable",
            "isEntityAttackableIgnoringLineOfSight"}, require = 12, at = {
            @At(value = "FIELD", opcode = Opcodes.GETSTATIC, target = SENSOR + "TARGET_CONDITIONS" + CONDITIONS),
            @At(value = "FIELD", opcode = Opcodes.GETSTATIC, target = SENSOR
                    + "TARGET_CONDITIONS_IGNORE_INVISIBILITY_TESTING" + CONDITIONS),
            @At(value = "FIELD", opcode = Opcodes.GETSTATIC, target = SENSOR + "ATTACK_TARGET_CONDITIONS" + CONDITIONS),
            @At(value = "FIELD", opcode = Opcodes.GETSTATIC, target = SENSOR
                    + "ATTACK_TARGET_CONDITIONS_IGNORE_INVISIBILITY_TESTING" + CONDITIONS),
            @At(value = "FIELD", opcode = Opcodes.GETSTATIC, target = SENSOR
                    + "ATTACK_TARGET_CONDITIONS_IGNORE_LINE_OF_SIGHT" + CONDITIONS),
            @At(value = "FIELD", opcode = Opcodes.GETSTATIC, target = SENSOR
                    + "ATTACK_TARGET_CONDITIONS_IGNORE_INVISIBILITY_AND_LINE_OF_SIGHT" + CONDITIONS)})
    private static TargetingConditions fabrolia$ofThisThread(TargetingConditions shared) {
        return SensorConditions.ofThisThread(shared);
    }
}
