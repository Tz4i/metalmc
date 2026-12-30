package dev.tz4i.metalmc;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.loader.api.FabricLoader;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Client entrypoint. Loads the native Metal bridge and picks the Metal device.
 * Any failure here leaves Metal off and the game keeps running on its usual renderer.
 *
 * Minecraft 26.3 port (branch mc26.3): MetalMC becomes a full Metal graphics backend. This is the skeleton
 * (milestone 26.0): config, native library, device detection.
 */
public class MetalMC implements ClientModInitializer {
	public static final String MOD_ID = "metalmc";
	public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

	private static MetalMcConfig config;
	private static long device;
	private static String deviceInfo = "";
	private static String offReason = "SET GRAPHICS API TO DEFAULT TO USE METAL";

	/** Mods that call OpenGL directly while the renderer starts; with them, Metal crashes the game (no GL context). */
	private static final String[] OPENGL_ONLY_MODS = { "iris", "oculus" };

	@Override
	public void onInitializeClient() {
		config = MetalMcConfig.load();

		String sodiumVersion = FabricLoader.getInstance().getModContainer("sodium")
				.map(mod -> mod.getMetadata().getVersion().getFriendlyString())
				.orElse("not loaded");
		LOGGER.info("MetalMC starting (Sodium {})", sodiumVersion);
		dev.tz4i.metalmc.hud.Hologram.register();   // also useful with Metal off: it says so
		if (Boolean.getBoolean("metalmc.selfTest")) {   // development: `./gradlew runClient -PselfTest`
			dev.tz4i.metalmc.debug.SelfTest.register();
		}

		if (!config.enabled) {
			LOGGER.info("Metal is disabled by config/-Dmetalmc.enabled=false");
			offReason = "DISABLED IN CONFIG/METALMC.PROPERTIES";
			return;
		}
		for (String mod : OPENGL_ONLY_MODS) {
			// -Dmetalmc.testIris=true: act as if Iris were installed (dev runs have no Iris).
			boolean installed = FabricLoader.getInstance().isModLoaded(mod) || (mod.equals("iris") && Boolean.getBoolean("metalmc.testIris"));
			if (installed) {
				String name = mod.equals("iris") ? "Iris" : "Oculus";
				LOGGER.warn("Metal is OFF: {} (shader packs) is installed and needs OpenGL, so the game runs on OpenGL. "
						+ "Remove {} to use Metal. Shader packs on Metal are planned.", name, name);
				offReason = name.toUpperCase() + " IS INSTALLED (SHADER PACKS NEED OPENGL)" + " \u00b7 REMOVE " + name.toUpperCase() + " TO USE METAL";
				if (!config.irisNoticeShown) {
					dev.tz4i.metalmc.hud.OffNotice.showOnce(name);
				}
				return;
			}
		}

		String os = System.getProperty("os.name", "");
		String arch = System.getProperty("os.arch", "");
		if (!os.toLowerCase().contains("mac") || !arch.equals("aarch64")) {
			LOGGER.info("Metal needs macOS on Apple Silicon (this is {} / {}); MetalMC stays off", os, arch);
			offReason = "NEEDS AN APPLE SILICON MAC";
			return;
		}

		try {
			MetalNative.load();
			LOGGER.info("Loaded native library libmetalmc.dylib (ABI {})", MetalNative.ABI_VERSION);

			device = MetalNative.nativeCreateDevice();
			if (device == 0) {
				LOGGER.warn("No Metal device found; MetalMC stays off");
				return;
			}
			deviceInfo = MetalNative.nativeDeviceInfo(device);
			LOGGER.info("Metal device: {}", deviceInfo);
		} catch (Throwable t) {
			device = 0;
			LOGGER.error("Metal initialization failed; MetalMC stays off", t);
		}
	}

	/** True when Metal is enabled and a device was created. */
	public static boolean isMetalActive() {
		return device != 0;
	}

	/** Why Metal is not in use, for the hologram (only meaningful when the backend is not Metal). */
	public static String offReason() {
		return isMetalActive() ? "SET GRAPHICS API TO DEFAULT TO USE METAL" : offReason;
	}

	public static long device() {
		return device;
	}

	/** The native device description (name, family, limits), for the backend's DeviceInfo. */
	public static String deviceInfo() {
		return deviceInfo;
	}
}
