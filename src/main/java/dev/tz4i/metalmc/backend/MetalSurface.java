package dev.tz4i.metalmc.backend;

import java.util.Collection;
import java.util.List;
import java.util.function.BooleanSupplier;

import com.mojang.renderpearl.api.device.GpuSurface;
import com.mojang.renderpearl.api.device.SurfaceException;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.api.CommandEncoderBackend;
import com.mojang.renderpearl.backend.api.GpuSurfaceBackend;

import dev.tz4i.metalmc.MetalNative;

import org.lwjgl.sdl.SDLMetal;

/**
 * The window: SDL's Metal view (a CAMetalLayer). Acquire = next drawable, blit = draw Minecraft's main target
 * into it, present = present the drawable.
 */
final class MetalSurface implements GpuSurfaceBackend {
	private final BooleanSupplier isIconified;
	private final long view;
	private final long surface;
	private boolean acquired;

	MetalSurface(MetalDevice device, long windowHandle, BooleanSupplier isIconified) {
		this.isIconified = isIconified;
		this.view = SDLMetal.SDL_Metal_CreateView(windowHandle);
		if (view == 0) {
			throw new IllegalStateException("SDL_Metal_CreateView failed");
		}
		long layer = SDLMetal.SDL_Metal_GetLayer(view);
		this.surface = MetalNative.nativeSurfaceCreate(device.backend(), layer);
		if (surface == 0) {
			throw new IllegalStateException("The SDL Metal view has no CAMetalLayer");
		}
	}

	@Override
	public void configure(GpuSurface.Configuration config) throws SurfaceException {
		if (config.width() <= 0 || config.height() <= 0) {
			throw new SurfaceException("Surface size " + config.width() + "x" + config.height());
		}
		MetalNative.nativeSurfaceConfigure(surface, config.width(), config.height(), config.presentMode() == GpuSurface.PresentMode.FIFO);
	}

	@Override
	public boolean isSuboptimal() {
		return false;
	}

	@Override
	public void acquireNextTexture() throws SurfaceException {
		if (isIconified.getAsBoolean()) {
			acquired = false;
			return;
		}
		acquired = MetalNative.nativeSurfaceAcquire(surface);   // the drawable itself is taken late, in blitFromTexture
		if (!acquired) {
			throw new SurfaceException("CAMetalLayer has no size");
		}
	}

	@Override
	public void blitFromTexture(CommandEncoderBackend commandEncoder, GpuTextureView textureView) {
		if (acquired) {
			long t = System.nanoTime();
			MetalNative.nativeSurfaceBlit(surface, ((MetalCommandEncoder) commandEncoder).handle(), ((MetalTextureView) textureView).handle());
			MetalStats.acquireNanos += System.nanoTime() - t;   // mostly the nextDrawable wait
		}
	}

	@Override
	public void present() {
		if (acquired) {
			long t = System.nanoTime();
			MetalNative.nativeSurfacePresent(surface);
			MetalStats.presentNanos += System.nanoTime() - t;
			acquired = false;
		}
		if (MetalStats.ENABLED) {
			MetalStats.frame();
		}
	}

	@Override
	public Collection<GpuSurface.PresentMode> supportedPresentModes() {
		return List.of(GpuSurface.PresentMode.FIFO, GpuSurface.PresentMode.IMMEDIATE);
	}

	@Override
	public void close() {
		MetalNative.nativeRelease(surface);
		SDLMetal.SDL_Metal_DestroyView(view);
	}
}
