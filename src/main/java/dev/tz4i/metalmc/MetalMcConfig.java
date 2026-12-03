package dev.tz4i.metalmc;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import net.fabricmc.loader.api.FabricLoader;

/**
 * Settings from config/metalmc.properties. The JVM flag -Dmetalmc.enabled=false
 * wins over the file, so Metal can always be switched off from the launcher.
 */
public final class MetalMcConfig {
	private static final String FILE_NAME = "metalmc.properties";
	private static final String KEY_ENABLED = "enabled";
	private static final String SYSTEM_PROPERTY_ENABLED = "metalmc.enabled";

	/** Whether to use Metal for terrain. When false the game renders entirely through OpenGL/Sodium. */
	public final boolean enabled;

	private MetalMcConfig(boolean enabled) {
		this.enabled = enabled;
	}

	public static MetalMcConfig load() {
		Path file = FabricLoader.getInstance().getConfigDir().resolve(FILE_NAME);
		Properties props = new Properties();
		props.setProperty(KEY_ENABLED, "true");

		if (Files.exists(file)) {
			try (Reader reader = Files.newBufferedReader(file)) {
				props.load(reader);
			} catch (IOException e) {
				MetalMC.LOGGER.warn("Could not read {}, using defaults", file, e);
			}
		} else {
			try (Writer writer = Files.newBufferedWriter(file)) {
				props.store(writer, "MetalMC settings. enabled=false renders everything with OpenGL (same as -Dmetalmc.enabled=false).");
			} catch (IOException e) {
				MetalMC.LOGGER.warn("Could not write default {}", file, e);
			}
		}

		boolean enabled = Boolean.parseBoolean(props.getProperty(KEY_ENABLED, "true").trim());
		String override = System.getProperty(SYSTEM_PROPERTY_ENABLED);
		if (override != null) {
			enabled = Boolean.parseBoolean(override.trim());
		}
		return new MetalMcConfig(enabled);
	}
}
