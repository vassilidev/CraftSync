package io.github.vassilidev.craftsync.client;

import static io.github.vassilidev.craftsync.client.CraftSyncClient.SYNC;

import java.util.List;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;

/**
 * "Quit Game" waits for a world still going up: quitting at once would leave the other computers with its last snapshot,
 * up to a quarter of an hour old, until this one starts the game again.
 */
final class QuitButton {
	private QuitButton() {}

	static void wrap(Minecraft client, Screen title) {
		List<AbstractWidget> widgets = Screens.getWidgets(title);
		for (int i = 0; i < widgets.size(); i++) {
			if (widgets.get(i) instanceof Button quit && quit.getMessage().getContents() instanceof TranslatableContents text
				&& text.getKey().equals("menu.quit")) {
				widgets.set(i, Button.builder(quit.getMessage(), b -> quit(client, title))
					.bounds(quit.getX(), quit.getY(), quit.getWidth(), quit.getHeight())
					.build());
				return;
			}
		}
	}

	private static void quit(Minecraft client, Screen title) {
		if (SYNC.uploading()) {
			client.gui.setScreen(new Waiting(title));
		} else {
			client.stop();
		}
	}

	/** Quits once the upload is done; "Quit anyway" leaves what isn't up for the next start. */
	private static final class Waiting extends ProgressScreen {
		private final Screen title;

		Waiting(Screen title) {
			super(Component.translatable("craftsync.quit.waiting"), null, () -> Minecraft.getInstance().stop(),
				Component.translatable("craftsync.quit.anyway"));
			this.title = title;
		}

		@Override
		public void tick() {
			super.tick();
			if (!SYNC.uploading()) {
				minecraft.stop();
			}
		}

		@Override
		public void onClose() {
			minecraft.gui.setScreen(title);
		}
	}
}
