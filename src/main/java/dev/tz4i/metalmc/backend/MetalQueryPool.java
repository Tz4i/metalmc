package dev.tz4i.metalmc.backend;

import java.util.Arrays;
import java.util.OptionalLong;

import com.mojang.renderpearl.api.commands.GpuQueryPool;

/** Timestamp queries: not supported yet, every value is empty. */
record MetalQueryPool(int size) implements GpuQueryPool {
	@Override
	public OptionalLong getValue(int index) {
		return OptionalLong.empty();
	}

	@Override
	public OptionalLong[] getValues(int index, int count) {
		OptionalLong[] values = new OptionalLong[count];
		Arrays.fill(values, OptionalLong.empty());
		return values;
	}

	@Override
	public void close() {
	}
}
