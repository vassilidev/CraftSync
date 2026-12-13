package io.github.vassilidev.craftsync.sync;

import java.nio.charset.StandardCharsets;
import org.jspecify.annotations.Nullable;

/** Stored next to each version online: who played it, on which computer, when, and whether the game is still open there. */
public record WorldInfo(String name, String host, String pc, long time, boolean open) {
	static final String FILE = "craftsync.json";

	/** Null when the file is broken or incomplete: it comes from the repository, so it is never trusted to be well formed. */
	static @Nullable WorldInfo parse(byte[] json) {
		try {
			WorldInfo info = Json.GSON.fromJson(new String(json, StandardCharsets.UTF_8), WorldInfo.class);
			return info != null && info.name != null && info.host != null && info.pc != null ? info : null;
		} catch (RuntimeException e) {
			return null;
		}
	}
}
