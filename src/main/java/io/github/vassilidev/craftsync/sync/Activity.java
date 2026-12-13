package io.github.vassilidev.craftsync.sync;

import java.util.function.BooleanSupplier;
import org.jspecify.annotations.Nullable;

/** What the engine is doing right now and how far along it is, read by the game every frame. */
public final class Activity {
	private static volatile @Nullable Message current;
	private static volatile float progress = -1;
	// The player's "Cancel" for the task running now; none for the uploads of a world being played.
	private static volatile @Nullable BooleanSupplier cancel;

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

	/** Called on the sync thread around a task the player can cancel, then with null. */
	public static void cancelWith(@Nullable BooleanSupplier value) {
		cancel = value;
	}

	static boolean cancelled() {
		BooleanSupplier value = cancel;
		return value != null && value.getAsBoolean();
	}

	/** Checked between files: stopping there leaves nothing half done, the world is only touched once everything is ready. */
	static void stopIfCancelled() throws SyncException {
		if (cancelled()) {
			throw new SyncException(new Message("craftsync.cancelled"), SyncException.Next.BACK);
		}
	}

	static void clear() {
		current = null;
		progress = -1;
	}
}
