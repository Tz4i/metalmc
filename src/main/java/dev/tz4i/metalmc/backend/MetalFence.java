package dev.tz4i.metalmc.backend;

import com.mojang.renderpearl.api.commands.GpuFence;

import dev.tz4i.metalmc.MetalNative;

/** Completes when the command buffer that was being recorded at creation has finished on the GPU. */
final class MetalFence implements GpuFence {
	private long handle;
	private boolean completed;

	MetalFence(long encoder) {
		this.handle = MetalNative.nativeFenceCreate(encoder);
	}

	@Override
	public void close() {
		if (handle != 0) {
			MetalNative.nativeRelease(handle);
			handle = 0;
		}
	}

	@Override
	public boolean awaitCompletion(long timeoutNS) {
		if (completed || handle == 0) {
			return true;
		}
		long t = System.nanoTime();
		completed = MetalNative.nativeFenceWait(handle, timeoutNS);
		MetalStats.fenceWaitNanos += System.nanoTime() - t;
		return completed;
	}
}
