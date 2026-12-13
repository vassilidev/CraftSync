package io.github.vassilidev.craftsync.sync;

/** Stored next to each version online: who played it, on which computer, when, and whether the game is still open there. */
public record WorldInfo(String name, String host, String pc, long time, boolean open) {
	static final String FILE = "craftsync.json";
}
