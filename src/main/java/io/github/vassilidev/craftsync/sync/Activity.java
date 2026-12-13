package io.github.vassilidev.craftsync.sync;

import org.jspecify.annotations.Nullable;

/** What the engine is doing right now and how far along it is, read by the game every frame. */
public final class Activity {
	private static volatile @Nullable Message current;
	private static volatile float progress = -1;

	private Activity() {}

	public static @Nullable Message current() {
		return current;
	}

	/** Between 0 and 1, or -1 when unknown. */
	public static float progress() {
		return progress;
	}

	static void set(@Nullable Message message) {
		current = message;
	}

	static void progress(float value) {
		progress = value;
	}

	static void clear() {
		current = null;
		progress = -1;
	}
}
