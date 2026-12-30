package dev.tz4i.metalmc.backend;

import com.mojang.renderpearl.api.GpuFormat;

import org.lwjgl.system.MemoryUtil;

/**
 * Metal has no 3-component pixel formats. The RGB formats are stored as their RGBA version (see storageFormatFor in
 * backend.m) with alpha kept at 1, as OpenGL and Vulkan read it: pipelines don't write alpha, clears use 1, and
 * uploads are padded here. The frontend still sizes data with the RGB block size (3, 6 or 12 bytes per pixel).
 */
final class MetalFormats {
	private MetalFormats() {
	}

	/** True for the RGB formats that are stored padded to RGBA. */
	static boolean isPaddedRgb(GpuFormat format) {
		return switch (format) {
			case RGB8_UNORM, RGB8_SNORM, RGB8_UINT, RGB8_SINT, RGB16_UNORM, RGB16_SNORM, RGB16_UINT, RGB16_SINT, RGB16_FLOAT, RGB32_UINT, RGB32_SINT,
					RGB32_FLOAT -> true;
			default -> false;
		};
	}

	/** Bytes per pixel as stored on the GPU. */
	static int storedBlockSize(GpuFormat format) {
		return isPaddedRgb(format) ? format.blockSize() / 3 * 4 : format.blockSize();
	}

	/** The alpha a clear may use: always 1 for padded RGB formats. */
	static float clearAlpha(GpuFormat format, float alpha) {
		return isPaddedRgb(format) ? 1.0f : alpha;
	}

	/** Copies `pixels` tightly packed RGB pixels from `src` to RGBA at `dst`, alpha = 1 in the format's encoding. */
	static void expand(GpuFormat format, long src, long dst, long pixels) {
		int component = format.blockSize() / 3;
		int one = switch (format) {
			case RGB8_UNORM -> 0xFF;
			case RGB8_SNORM -> 0x7F;
			case RGB16_UNORM -> 0xFFFF;
			case RGB16_SNORM -> 0x7FFF;
			case RGB16_FLOAT -> 0x3C00;
			case RGB32_FLOAT -> Float.floatToRawIntBits(1.0f);
			default -> 1;   // integer formats
		};
		for (long i = 0; i < pixels; i++) {
			MemoryUtil.memCopy(src + i * 3 * component, dst + i * 4 * component, 3L * component);
			long alpha = dst + i * 4 * component + 3L * component;
			switch (component) {
				case 1 -> MemoryUtil.memPutByte(alpha, (byte) one);
				case 2 -> MemoryUtil.memPutShort(alpha, (short) one);
				default -> MemoryUtil.memPutInt(alpha, one);
			}
		}
	}
}
