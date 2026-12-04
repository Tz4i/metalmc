package dev.tz4i.metalmc.world;

import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexFormat;

import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.ShaderInstance;

/** Maps Minecraft's shaders, vertex formats and primitive modes to the ids in world.h / world.metal. */
final class WorldFormats {
	static final int PROGRAM_POSITION = 0;
	static final int PROGRAM_POSITION_COLOR = 1;
	static final int PROGRAM_POSITION_TEX = 2;
	static final int PROGRAM_POSITION_TEX_COLOR = 3;

	private WorldFormats() {
	}

	/** Vertex format id (same numbering as the programs), or -1 if Metal can't draw it yet. */
	static int format(VertexFormat format) {
		if (format == DefaultVertexFormat.POSITION) return 0;
		if (format == DefaultVertexFormat.POSITION_COLOR) return 1;
		if (format == DefaultVertexFormat.POSITION_TEX) return 2;
		if (format == DefaultVertexFormat.POSITION_TEX_COLOR) return 3;
		return -1;
	}

	/** Primitive mode id, or -1 if unsupported. */
	static int mode(VertexFormat.Mode mode) {
		return switch (mode) {
			case QUADS -> 0;
			case TRIANGLES -> 1;
			case TRIANGLE_STRIP -> 2;
			case TRIANGLE_FAN -> 3;
			default -> -1;
		};
	}

	/** Program id for a vanilla core shader (by identity), or -1 if Metal has no port of it yet. */
	static int program(ShaderInstance shader) {
		if (shader == null) return -1;
		if (shader == GameRenderer.getPositionShader()) return PROGRAM_POSITION;
		if (shader == GameRenderer.getPositionColorShader()) return PROGRAM_POSITION_COLOR;
		if (shader == GameRenderer.getPositionTexShader()) return PROGRAM_POSITION_TEX;
		if (shader == GameRenderer.getPositionTexColorShader()) return PROGRAM_POSITION_TEX_COLOR;
		return -1;
	}
}
