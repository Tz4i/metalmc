package dev.tz4i.metalmc.backend;

import com.mojang.renderpearl.api.device.BackendCreationException;
import com.mojang.renderpearl.api.device.GpuBackend;
import com.mojang.renderpearl.api.device.GpuDebugOptions;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.frontend.FrontendGpuDevice;

import dev.tz4i.metalmc.MetalMC;
import dev.tz4i.metalmc.MetalNative;

import org.jspecify.annotations.Nullable;
import org.lwjgl.sdl.SDLVideo;

/**
 * MetalMC's graphics backend for Minecraft's renderer (renderpearl). Put first in
 * PreferredGraphicsApi.getBackendsToTry (see PreferredGraphicsApiMixin); any failure while creating the device
 * throws BackendCreationException, so Minecraft goes on to OpenGL / Vulkan.
 */
public final class MetalBackend implements GpuBackend {
	@Override
	public String getName() {
		return "Metal (MetalMC)";
	}

	@Override
	public void loadLibrary() throws BackendCreationException {
		if (!MetalMC.isMetalActive()) {
			throw new BackendCreationException("MetalMC's native library or Metal device is not available",
					BackendCreationException.Reason.PLATFORM_ERROR);
		}
	}

	@Override
	public void unloadLibrary() {
	}

	@Override
	public long createWindow(final @Nullable String title, final int width, final int height, final long flags) {
		return SDLVideo.SDL_CreateWindow(title, width, height, SDLVideo.SDL_WINDOW_METAL | flags);
	}

	@Override
	public GpuDevice createDevice(final GpuDebugOptions debugOptions) throws BackendCreationException {
		if (Boolean.getBoolean("metalmc.testFailBackend")) {   // test hook: the fallback to OpenGL must work
			throw new BackendCreationException("Metal backend failure simulated (-Dmetalmc.testFailBackend=true)",
					BackendCreationException.Reason.OTHER);
		}
		try {
			String source = new String(MetalBackend.class.getResourceAsStream("/metalmc/shaders/backend.metal").readAllBytes(),
					java.nio.charset.StandardCharsets.UTF_8);
			String[] error = new String[1];
			long backend = MetalNative.nativeBackendCreate(MetalMC.device(), source, error);
			if (backend == 0) {
				throw new BackendCreationException("Metal backend: " + error[0], BackendCreationException.Reason.PLATFORM_ERROR);
			}
			MetalMC.LOGGER.info("Metal backend created");
			return new FrontendGpuDevice(new MetalDevice(backend, MetalMC.deviceInfo()));
		} catch (BackendCreationException e) {
			throw e;
		} catch (Throwable t) {
			MetalMC.LOGGER.error("Metal backend failed to start", t);
			throw new BackendCreationException("Metal backend failed to start: " + t, BackendCreationException.Reason.OTHER);
		}
	}
}
