package dev.tz4i.metalmc;

import com.mojang.blaze3d.platform.InputConstants;

import dev.tz4i.metalmc.census.DrawCensus;
import dev.tz4i.metalmc.render.Hologram;
import dev.tz4i.metalmc.render.MetalOverlay;
import dev.tz4i.metalmc.render.StatsHud;
import dev.tz4i.metalmc.terrain.MetalTerrain;
import dev.tz4i.metalmc.world.FabulousLayers;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.rendering.v1.HudRenderCallback;
import net.fabricmc.loader.api.FabricLoader;

import net.minecraft.client.KeyMapping;
import net.minecraft.network.chat.Component;

import org.lwjgl.glfw.GLFW;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Client entrypoint. Loads the native Metal bridge and picks the Metal device.
 * Any failure here leaves Metal off and the game keeps running on OpenGL.
 */
public class MetalMC implements ClientModInitializer {
	public static final String MOD_ID = "metalmc";
	public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

	private static MetalMcConfig config;
	private static long device;

	@Override
	public void onInitializeClient() {
		config = MetalMcConfig.load();

		String sodiumVersion = FabricLoader.getInstance().getModContainer("sodium")
				.map(mod -> mod.getMetadata().getVersion().getFriendlyString())
				.orElse("not loaded");
		LOGGER.info("MetalMC starting (Sodium {})", sodiumVersion);

		if (!config.enabled) {
			LOGGER.info("Metal is disabled by config/-Dmetalmc.enabled=false; using OpenGL only");
			return;
		}

		// Iris shader packs replace Sodium's terrain shaders and the whole world pipeline; Metal can't draw those.
		if (FabricLoader.getInstance().isModLoaded("iris")) {
			LOGGER.info("Iris is installed; MetalMC stays off so shader packs work (OpenGL only)");
			return;
		}

		String os = System.getProperty("os.name", "");
		String arch = System.getProperty("os.arch", "");
		if (!os.toLowerCase().contains("mac") || !arch.equals("aarch64")) {
			LOGGER.info("Metal needs macOS on Apple Silicon (this is {} / {}); using OpenGL only", os, arch);
			return;
		}

		try {
			MetalNative.load();
			LOGGER.info("Loaded native library libmetalmc.dylib (ABI {})", MetalNative.ABI_VERSION);

			device = MetalNative.nativeCreateDevice();
			if (device == 0) {
				LOGGER.warn("No Metal device found; using OpenGL only");
				return;
			}
			String deviceInfo = MetalNative.nativeDeviceInfo(device);
			LOGGER.info("Metal device: {}", deviceInfo);

			// Metal terrain is drawn from the Sodium renderLayer mixin (see RenderSectionManagerMixin).

			// Key: switch the opaque terrain between Metal and Sodium's OpenGL renderer at runtime.
			KeyMapping toggleKey = KeyBindingHelper.registerKeyBinding(new KeyMapping(
					"key.metalmc.cycle_view", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_O, "key.categories.metalmc"));
			// Key: show/hide the stats HUD (FPS + Metal timings), usable without the costly F3 screen.
			KeyMapping hudKey = KeyBindingHelper.registerKeyBinding(new KeyMapping(
					"key.metalmc.toggle_stats", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_K, "key.categories.metalmc"));
			// Key (hold): the debug hologram, the icon with live stats circling it.
			KeyMapping hologramKey = KeyBindingHelper.registerKeyBinding(new KeyMapping(
					"key.metalmc.hologram", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_H, "key.categories.metalmc"));
			Hologram.setKey(hologramKey, deviceInfo);
			HudRenderCallback.EVENT.register((graphics, tickDelta) -> {
				StatsHud.render(graphics);
				Hologram.render(graphics);
			});

			// Key: switch how long the CPU waits for Metal each frame (completed / scheduled), for testing.
			KeyMapping syncKey = debugKey("toggle_sync", GLFW.GLFW_KEY_J);

			// Key: record a draw census (which shaders / formats / render types the world uses) into the log.
			KeyMapping censusKey = debugKey("draw_census", GLFW.GLFW_KEY_N);

			// Key: performance diagnostics (normal / no face culling / no draws).
			KeyMapping debugKey = debugKey("cycle_debug", GLFW.GLFW_KEY_L);

			KeyMapping earlyKey = debugKey("toggle_early", GLFW.GLFW_KEY_U);

			KeyMapping fabulousKey = debugKey("toggle_fabulous", GLFW.GLFW_KEY_I);

			ClientTickEvents.END_CLIENT_TICK.register(client -> {
				MetalOverlay.tick(client);
				while (toggleKey.consumeClick()) {
					MetalOverlay.Mode mode = MetalOverlay.cycleMode();
					client.gui.setOverlayMessage(Component.literal("MetalMC terrain: " + mode.label()), false);
				}
				while (hudKey.consumeClick()) {
					StatsHud.toggle();
				}
				while (debugKey != null && debugKey.consumeClick()) {
					MetalTerrain.DebugMode debug = MetalTerrain.cycleDebugMode();
					client.gui.setOverlayMessage(Component.literal("MetalMC debug: " + debug.label()), false);
				}
				while (censusKey != null && censusKey.consumeClick()) {
					DrawCensus.start();
					client.gui.setOverlayMessage(Component.literal("MetalMC: recording draw census (see log)"), false);
				}
				while (earlyKey != null && earlyKey.consumeClick()) {
					boolean early = MetalOverlay.toggleEarlyTerrain();
					client.gui.setOverlayMessage(Component.literal("MetalMC terrain encoding: "
							+ (early ? "worker thread (early)" : "render thread (at flush)")), false);
				}
				while (fabulousKey != null && fabulousKey.consumeClick()) {
					boolean onChip = FabulousLayers.toggleOnChip();
					client.gui.setOverlayMessage(Component.literal("MetalMC Fabulous layers: "
							+ (onChip ? "on-chip (one pass)" : "separate images")), false);
				}
				while (syncKey != null && syncKey.consumeClick()) {
					MetalOverlay.SyncMode sync = MetalOverlay.toggleSyncMode();
					client.gui.setOverlayMessage(Component.literal("MetalMC sync: wait until " + sync.label()), false);
				}
			});
		} catch (Throwable t) {
			device = 0;
			LOGGER.error("Metal initialization failed; using OpenGL only", t);
		}
	}

	/**
	 * Testing keys (sync mode, encoding thread, Fabulous layers, diagnostics, draw census) are only registered
	 * in the development environment or with -Dmetalmc.debug=true, so a normal install only adds O and K.
	 */
	public static boolean debugKeys() {
		return FabricLoader.getInstance().isDevelopmentEnvironment() || Boolean.getBoolean("metalmc.debug");
	}

	private static KeyMapping debugKey(String name, int key) {
		if (!debugKeys()) {
			return null;
		}
		return KeyBindingHelper.registerKeyBinding(new KeyMapping(
				"key.metalmc." + name, InputConstants.Type.KEYSYM, key, "key.categories.metalmc"));
	}

	/** True when Metal is enabled and a device was created. */
	public static boolean isMetalActive() {
		return device != 0;
	}

	public static long device() {
		return device;
	}
}
