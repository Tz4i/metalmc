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
	/** Set once the "Metal is off because Iris is installed" toast has been shown, so it appears only once. */
	public static final String KEY_IRIS_NOTICE_SHOWN = "irisNoticeShown";

	/** Whether to use Metal for terrain. When false the game renders entirely through OpenGL/Sodium. */
	public final boolean enabled;
	public final boolean irisNoticeShown;

	private MetalMcConfig(boolean enabled, boolean irisNoticeShown) {
		this.enabled = enabled;
		this.irisNoticeShown = irisNoticeShown;
	}

	private static Path file() {
		return FabricLoader.getInstance().getConfigDir().resolve(FILE_NAME);
	}

	/** Stores one setting in the file, keeping the others. */
	public static void set(String key, String value) {
		Path file = file();
		Properties props = new Properties();
		if (Files.exists(file)) {
			try (Reader reader = Files.newBufferedReader(file)) {
				props.load(reader);
			} catch (IOException e) {
				MetalMC.LOGGER.warn("Could not read {}", file, e);
				return;
			}
		}
		props.setProperty(key, value);
		try (Writer writer = Files.newBufferedWriter(file)) {
			props.store(writer, "MetalMC settings. enabled=false renders everything with OpenGL (same as -Dmetalmc.enabled=false).");
		} catch (IOException e) {
			MetalMC.LOGGER.warn("Could not write {}", file, e);
		}
	}

	public static MetalMcConfig load() {
		Path file = file();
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
		return new MetalMcConfig(enabled, Boolean.parseBoolean(props.getProperty(KEY_IRIS_NOTICE_SHOWN, "false").trim()));
	}
}
