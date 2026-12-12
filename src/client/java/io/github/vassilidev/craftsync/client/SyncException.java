package io.github.vassilidev.craftsync.client;

import java.io.IOException;
import net.minecraft.network.chat.Component;

/** A failure explained in words a player understands, with the next step that can actually help. */
final class SyncException extends IOException {
	enum Next {
		/** Trying again can work (network hiccup, expired login code). */
		RETRY,
		/** The CraftSync menu solves it (setup, login). */
		FIX_IN_MENU,
		/** Retrying the same thing can't help: go back and start over. */
		BACK
	}

	final Component text;
	final Next next;

	SyncException(Component text, Next next) {
		super(text.getString());
		this.text = text;
		this.next = next;
	}
}
