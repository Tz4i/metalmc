package dev.tz4i.metalmc.mixin;

import java.util.List;

import dev.tz4i.metalmc.terrain.MetalChunkStore;

import net.minecraft.client.gui.components.DebugScreenOverlay;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Adds a MetalMC status line near the top of the left side of the F3 screen (the bottom gets covered). */
@Mixin(DebugScreenOverlay.class)
public abstract class DebugScreenOverlayMixin {
	@Inject(method = "getGameInformation", at = @At("RETURN"))
	private void metalmc$addDebugLine(CallbackInfoReturnable<List<String>> cir) {
		List<String> lines = cir.getReturnValue();
		lines.add(Math.min(2, lines.size()), MetalChunkStore.debugLine());
	}
}
