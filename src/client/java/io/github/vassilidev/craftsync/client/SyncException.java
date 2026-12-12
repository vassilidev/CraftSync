package io.github.vassilidev.craftsync.client;

import java.io.IOException;
import net.minecraft.network.chat.Component;

/** A failure explained in words a player understands; {@code fixInMenu} means the CraftSync menu can solve it (login, setup). */
final class SyncException extends IOException {
	final Component text;
	final boolean fixInMenu;

	SyncException(Component text, boolean fixInMenu) {
		super(text.getString());
		this.text = text;
		this.fixInMenu = fixInMenu;
	}
}
