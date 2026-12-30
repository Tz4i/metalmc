package dev.tz4i.metalmc.hud;

import dev.tz4i.metalmc.MetalMcConfig;

import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;

import net.minecraft.client.gui.components.toasts.SystemToast;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.network.chat.Component;

/**
 * A toast at the title screen saying that Metal is off because a shader-pack mod is installed. Shown once ever:
 * afterwards `irisNoticeShown=true` in config/metalmc.properties keeps it away (the log and the hologram still say why).
 */
public final class OffNotice {
	private static final long DISPLAY_MILLIS = 12_000L;
	private static boolean done;

	private OffNotice() {
	}

	public static void showOnce(String modName) {
		ClientTickEvents.END_CLIENT_TICK.register(mc -> {
			if (done || mc.gui.overlay() != null || !(mc.gui.screen() instanceof TitleScreen)) {
				return;
			}
			done = true;
			SystemToast.add(mc.gui.toastManager(), new SystemToast.SystemToastId(DISPLAY_MILLIS), Component.translatable("metalmc.notice.off.title"),
					Component.translatable("metalmc.notice.off.shader_mod", modName));
			MetalMcConfig.set(MetalMcConfig.KEY_IRIS_NOTICE_SHOWN, "true");
		});
	}
}
