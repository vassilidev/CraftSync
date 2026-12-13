package io.github.vassilidev.craftsync.sync;

import java.util.Set;

/** The world being played, as the sync engine needs it: saving is the game's job. */
public interface Game {
	boolean running();

	/** The world's name, as the player last set it. */
	String name();

	/** Called on the server thread during a save: writes every chunk to disk now, which ends in another save event. */
	void flushNow();

	/** Asks the server for a full save as soon as it can. */
	void requestSave();

	/** Mods the world draws biomes, structures or dimensions from, which a game's blocks, items and creatures don't show. */
	Set<String> worldgenMods();
}
