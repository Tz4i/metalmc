package dev.tz4i.metalmc.mixin.world;

import com.mojang.blaze3d.font.SheetGlyphInfo;

import dev.tz4i.metalmc.world.TextureMirror;

import net.minecraft.client.gui.font.FontTexture;
import net.minecraft.client.gui.font.glyphs.BakedGlyph;
import net.minecraft.client.renderer.texture.AbstractTexture;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Font sheets get glyphs added as new characters are first used: drop the Metal copy when one is added. */
@Mixin(FontTexture.class)
public abstract class FontTextureMixin {
	@Inject(method = "add", at = @At("RETURN"))
	private void metalmc$glyphAdded(SheetGlyphInfo glyph, CallbackInfoReturnable<BakedGlyph> cir) {
		if (cir.getReturnValue() != null) {
			TextureMirror.invalidate(((AbstractTexture) (Object) this).getId());
		}
	}
}
