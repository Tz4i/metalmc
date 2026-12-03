package dev.tz4i.metalmc.mixin;

import java.util.List;

import dev.tz4i.metalmc.terrain.MetalChunkStore;

import net.minecraft.client.gui.components.DebugScreenOverlay;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Adds a MetalMC status line to the left side of the F3 screen. */
@Mixin(DebugScreenOverlay.class)
public abstract class DebugScreenOverlayMixin {
	@Inject(method = "getGameInformation", at = @At("RETURN"))
	private void metalmc$addDebugLine(CallbackInfoReturnable<List<String>> cir) {
		cir.getReturnValue().add("");
		cir.getReturnValue().add(MetalChunkStore.debugLine());
	}
}
