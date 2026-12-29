package com.axalotl.fabrolia.common.mixin.c2me;

import com.axalotl.fabrolia.common.regions.C2meBlockTicking;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;

@Pseudo
@Mixin(targets = "com.ishland.c2me.rewrites.chunksystem.common.ducks.WorldChunkExtension", remap = false)
public interface FabroliaC2meBlockTickingMixin extends C2meBlockTicking {
}
