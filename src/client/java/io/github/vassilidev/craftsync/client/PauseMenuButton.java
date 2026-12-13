package io.github.vassilidev.craftsync.client;

import static io.github.vassilidev.craftsync.client.CraftSyncClient.SYNC;

import io.github.vassilidev.craftsync.github.Account;
import io.github.vassilidev.craftsync.sync.Sync;
import io.github.vassilidev.craftsync.sync.WorldState;
import java.nio.file.Path;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.PopupScreen;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

/** Under the pause menu: whether this world is synced, and a button to upload it right now or to turn sync on. */
final class PauseMenuButton {
	private PauseMenuButton() {}

	static void add(Minecraft client, Screen screen, int width, int height) {
		IntegratedServer server = client.getSingleplayerServer();
		Path world = CraftSyncClient.worldPath(server);
		int bottom = Screens.getWidgets(screen).stream().mapToInt(AbstractWidget::getBottom).max().orElse(height / 2);
		boolean below = bottom + 40 <= height;
		int buttonWidth = below ? 204 : 150;
		int x = below ? width / 2 - buttonWidth / 2 : 6;
		int y = below ? bottom + 12 : height - 26;
		String name = server.getWorldData().getLevelName();
		WorldState onDisk = WorldState.of(world);
		Button button = Button.builder(Component.empty(), b -> {
			if (!Account.connected()) {
				client.gui.setScreen(new SyncScreen(screen));
			} else if (SYNC.live() != Sync.Live.OFF) {
				SYNC.sendNow();
			} else if (WorldState.isSynced(world)) {
				SYNC.enableOpenWorld(world, name, CraftSyncClient.game(server));
			} else {
				confirmEnable(client, screen, server, world, name);
			}
		}).bounds(x, y, buttonWidth, 20).build();
		StringWidget status = new StringWidget(Component.empty(), client.font);
		Screens.getWidgets(screen).add(button);
		Screens.getWidgets(screen).add(status);

		Sync.Live[] shown = {null};
		Runnable update = () -> {
			boolean synced = onDisk != null || SYNC.liveState() != null;
			Sync.Live live = Account.connected() ? SYNC.live() : Sync.Live.OFF;
			button.active = live == Sync.Live.READY || live == Sync.Live.OFF;
			Component label = Component.translatable(switch (live) {
				case OFF -> !Account.connected() ? "craftsync.pause.login" : synced ? "craftsync.pause.send" : "craftsync.pause.enable";
				case READY -> "craftsync.pause.send";
				case BUSY -> "craftsync.pause.busy";
				case PAUSED -> "craftsync.pause.paused";
			});
			button.setMessage(live == Sync.Live.BUSY ? ActivityIndicator.withPercent(label) : label);
			if (shown[0] != live) {
				shown[0] = live;
				String tip = switch (live) {
					case BUSY -> "craftsync.pause.busy.tooltip";
					case PAUSED -> "craftsync.pause.paused.tooltip";
					default -> null;
				};
				button.setTooltip(tip == null ? null : Tooltip.create(Component.translatable(tip)));
			}
			WorldState state = SYNC.liveState();
			Component text = SyncFlows.status(state != null ? state : synced ? onDisk : null).copy().withStyle(ChatFormatting.GRAY);
			status.setMessage(text);
			status.setWidth(client.font.width(text));
			status.setPosition(below ? width / 2 - status.getWidth() / 2 : x, below ? y + 24 : y - 12);
		};
		update.run();
		ScreenEvents.afterTick(screen).register(s -> update.run());
	}

	/** Turning sync on puts the world on GitHub for good: never from a single click in the pause menu. */
	private static void confirmEnable(Minecraft client, Screen pause, IntegratedServer server, Path world, String name) {
		client.gui.setScreen(new PopupScreen.Builder(pause, Component.translatable("craftsync.enable.title", name))
			.addMessage(Component.translatable("craftsync.enable.message"))
			.addButton(Component.translatable("craftsync.sync.enable"), p -> {
				SYNC.enableOpenWorld(world, name, CraftSyncClient.game(server));
				client.gui.setScreen(pause);
			})
			.addButton(CommonComponents.GUI_CANCEL, p -> client.gui.setScreen(pause))
			.build());
	}
}
