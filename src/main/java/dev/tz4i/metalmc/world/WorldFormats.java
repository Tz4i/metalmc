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
	static final int PROGRAM_ENTITY_OVERLAY_CUTOUT = 4;
	static final int PROGRAM_ENTITY_OVERLAY_SOLID = 5;
	static final int PROGRAM_ENTITY_LIT_CUTOUT = 6;
	static final int PROGRAM_ENTITY_LIT = 7;
	static final int PROGRAM_ENTITY_SHADOW = 8;
	static final int PROGRAM_EYES = 9;
	static final int PROGRAM_TEXT = 10;
	static final int PROGRAM_END_PORTAL = 11;
	static final int PROGRAM_END_GATEWAY = 12;
	static final int PROGRAM_LINES = 13;
	static final int PROGRAM_PARTICLE = 14;
	static final int PROGRAM_CLOUDS = 15;
	static final int PROGRAM_SODIUM_CLOUDS = 16;
	static final int PROGRAM_CRUMBLING = 17;

	static final int FORMAT_NEW_ENTITY = 4;
	static final int FORMAT_POSITION_COLOR_TEX_LIGHTMAP = 5;
	static final int FORMAT_POSITION_COLOR_NORMAL = 6;
	static final int FORMAT_PARTICLE = 7;
	static final int FORMAT_POSITION_TEX_COLOR_NORMAL = 8;
	static final int FORMAT_BLOCK = 9;

	private WorldFormats() {
	}

	/** Vertex format id, or -1 if Metal can't draw it yet. */
	static int format(VertexFormat format) {
		if (format == DefaultVertexFormat.POSITION) return 0;
		if (format == DefaultVertexFormat.POSITION_COLOR) return 1;
		if (format == DefaultVertexFormat.POSITION_TEX) return 2;
		if (format == DefaultVertexFormat.POSITION_TEX_COLOR) return 3;
		if (format == DefaultVertexFormat.NEW_ENTITY) return FORMAT_NEW_ENTITY;
		if (format == DefaultVertexFormat.POSITION_COLOR_TEX_LIGHTMAP) return FORMAT_POSITION_COLOR_TEX_LIGHTMAP;
		if (format == DefaultVertexFormat.POSITION_COLOR_NORMAL) return FORMAT_POSITION_COLOR_NORMAL;
		if (format == DefaultVertexFormat.PARTICLE) return FORMAT_PARTICLE;
		if (format == DefaultVertexFormat.POSITION_TEX_COLOR_NORMAL) return FORMAT_POSITION_TEX_COLOR_NORMAL;
		if (format == DefaultVertexFormat.BLOCK) return FORMAT_BLOCK;
		return -1;
	}

	/** Primitive mode id, or -1 if unsupported. */
	static int mode(VertexFormat.Mode mode) {
		return switch (mode) {
			// LINES: BufferBuilder stores every end point twice, so a segment is 4 vertices drawn as a quad.
			case QUADS, LINES -> 0;
			case TRIANGLES -> 1;
			case TRIANGLE_STRIP -> 2;
			case TRIANGLE_FAN -> 3;
			default -> -1;
		};
	}

	/** The vertex format a program's Metal shader reads. */
	static int formatOf(int program) {
		if (program <= PROGRAM_POSITION_TEX_COLOR) return program;
		if (program == PROGRAM_END_PORTAL || program == PROGRAM_END_GATEWAY) return PROGRAM_POSITION;
		if (program == PROGRAM_LINES) return FORMAT_POSITION_COLOR_NORMAL;
		if (program == PROGRAM_PARTICLE) return FORMAT_PARTICLE;
		if (program == PROGRAM_CLOUDS) return FORMAT_POSITION_TEX_COLOR_NORMAL;
		if (program == PROGRAM_SODIUM_CLOUDS) return PROGRAM_POSITION_COLOR;   // POSITION_COLOR format
		if (program == PROGRAM_CRUMBLING) return FORMAT_BLOCK;
		return program == PROGRAM_TEXT ? FORMAT_POSITION_COLOR_TEX_LIGHTMAP : FORMAT_NEW_ENTITY;
	}

	/** Whether the program samples texture 0 / texture 1 (entity overlay, end portal) / the lightmap (texture 2). */
	static boolean usesTexture0(int program) {
		return program >= PROGRAM_POSITION_TEX && program != PROGRAM_LINES && program != PROGRAM_SODIUM_CLOUDS;
	}

	static boolean usesTexture1(int program) {
		return program == PROGRAM_ENTITY_OVERLAY_CUTOUT || program == PROGRAM_ENTITY_OVERLAY_SOLID
				|| program == PROGRAM_END_PORTAL || program == PROGRAM_END_GATEWAY;
	}

	static boolean usesLightmap(int program) {
		return program >= PROGRAM_ENTITY_OVERLAY_CUTOUT && program <= PROGRAM_ENTITY_LIT || program == PROGRAM_TEXT
				|| program == PROGRAM_PARTICLE;
	}

	/** Program id for a vanilla core shader (by identity), or -1 if Metal has no port of it yet. */
	static int program(ShaderInstance shader) {
		if (shader == null) return -1;
		if (shader == GameRenderer.getRendertypeEntityCutoutNoCullShader()
				|| shader == GameRenderer.getRendertypeEntityCutoutShader()
				|| shader == GameRenderer.getRendertypeEntityCutoutNoCullZOffsetShader()
				|| shader == GameRenderer.getRendertypeEntitySmoothCutoutShader()
				|| shader == GameRenderer.getRendertypeEntityTranslucentShader()) {
			return PROGRAM_ENTITY_OVERLAY_CUTOUT;
		}
		if (shader == GameRenderer.getRendertypeEntitySolidShader()) return PROGRAM_ENTITY_OVERLAY_SOLID;
		if (shader == GameRenderer.getRendertypeEntityTranslucentCullShader()
				|| shader == GameRenderer.getRendertypeItemEntityTranslucentCullShader()) {
			return PROGRAM_ENTITY_LIT_CUTOUT;
		}
		if (shader == GameRenderer.getRendertypeEntityNoOutlineShader()) return PROGRAM_ENTITY_LIT;
		if (shader == GameRenderer.getRendertypeEntityShadowShader()) return PROGRAM_ENTITY_SHADOW;
		if (shader == GameRenderer.getRendertypeEyesShader()) return PROGRAM_EYES;
		if (shader == GameRenderer.getRendertypeTextShader()) return PROGRAM_TEXT;
		if (shader == GameRenderer.getRendertypeEndPortalShader()) return PROGRAM_END_PORTAL;
		if (shader == GameRenderer.getRendertypeEndGatewayShader()) return PROGRAM_END_GATEWAY;
		if (shader == GameRenderer.getRendertypeLinesShader()) return PROGRAM_LINES;
		if (shader == GameRenderer.getParticleShader()) return PROGRAM_PARTICLE;
		if (shader == GameRenderer.getPositionTexColorNormalShader()) return PROGRAM_CLOUDS;
		// Same math as position_tex_color (texture x vertex color, alpha test 0.1, x shader color).
		if (shader == GameRenderer.getRendertypeCrumblingShader()) return PROGRAM_CRUMBLING;
		// Sodium's own cloud shader (not reachable through GameRenderer): it is the only core shader named so.
		if ("clouds".equals(shader.getName())) return PROGRAM_SODIUM_CLOUDS;
		if (shader == GameRenderer.getPositionShader()) return PROGRAM_POSITION;
		if (shader == GameRenderer.getPositionColorShader()) return PROGRAM_POSITION_COLOR;
		if (shader == GameRenderer.getPositionTexShader()) return PROGRAM_POSITION_TEX;
		if (shader == GameRenderer.getPositionTexColorShader()) return PROGRAM_POSITION_TEX_COLOR;
		return -1;
	}
}
