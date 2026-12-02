package com.voxymap;

/**
 * Compile-time stubs so {@link MapPerf} can be built and *initialized* outside Minecraft.
 * {@link MapPerf} only touches these members from its debug-panel formatting code.
 */
public final class VoxyMapConfig {
    public static final Value<Integer> GPU_TEXTURE_BUDGET_MB = new Value<>(512);
    public static final Value<Integer> DISK_CACHE_MAX_MB = new Value<>(8192);

    private VoxyMapConfig() {
    }

    public static final class Value<T> {
        private final T value;

        Value(T value) {
            this.value = value;
        }

        public T get() {
            return value;
        }
    }
}
