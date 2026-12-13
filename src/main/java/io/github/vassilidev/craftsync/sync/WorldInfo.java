package io.github.vassilidev.craftsync.sync;

import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Stored next to each version online: who played it, on which computer, when, and whether the game is still open there.
 * Also the game that saved it: its data version (0 before 0.3.5) and the mods that add blocks, items or creatures to it.
 */
public record WorldInfo(String name, String host, String pc, long time, boolean open, int dataVersion, @Nullable List<String> mods) {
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

	/**
	 * Mods of that game missing from this one. It can't tell which ones the world really uses: without them, what they added
	 * disappears, if anything.
	 */
	public List<String> missingMods(Collection<String> here) {
		return mods == null ? List.of() : mods.stream().filter(mod -> !here.contains(mod)).toList();
	}
}
