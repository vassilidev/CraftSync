package io.github.vassilidev.craftsync.client;

import static io.github.vassilidev.craftsync.CraftSync.LOG;

import io.github.vassilidev.craftsync.github.Account;
import io.github.vassilidev.craftsync.sync.WorldState;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.SpriteIconButton;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import org.jspecify.annotations.Nullable;

/** The ways into CraftSync from the vanilla menus, and the cloud badge in the world list. */
public final class MenuButtons {
	private static volatile Set<String> syncedIds = Set.of();

	private MenuButtons() {}

	/** The cloud next to the search box of the world list. */
	static void addToWorldList(Minecraft client, Screen screen, int width) {
		refreshSyncedIds(client);
		SpriteIconButton button = SpriteIconButton.builder(Component.translatable("craftsync.title"), b -> client.gui.setScreen(new SyncScreen(screen)), true)
			.sprite(CraftSyncClient.CLOUD, 16, 16)
			.width(20)
			.build();
		button.setTooltip(Tooltip.create(Component.translatable("craftsync.open.tooltip")));
		button.setPosition(width / 2 + 104, 22);
		Screens.getWidgets(screen).add(button);
		welcomeOnce();
	}

	/** With no world yet, "Singleplayer" lands on "create a world" directly: this is where a new computer fetches its first world. */
	static void addToCreateWorld(Minecraft client, Screen screen, int width, int height) {
		Component label = Component.translatable("craftsync.fetch.tooltip");
		SpriteIconButton button = SpriteIconButton.builder(label, b -> client.gui.setScreen(new SyncScreen(screen)), true)
			.sprite(CraftSyncClient.CLOUD, 16, 16)
			.width(20)
			.build();
		button.setTooltip(Tooltip.create(label));
		int tabsRight = (width + Math.min(400, width) - 28) / 2;
		if (width - 24 >= tabsRight) {
			button.setPosition(width - 24, 2);
		} else {
			button.setPosition(4, height - 26);
		}
		Screens.getWidgets(screen).add(button);
		welcomeOnce();
	}

	/** The badge on a world in the vanilla list: synced, or not (only shown once CraftSync is set up). */
	public static @Nullable Identifier badge(String levelId) {
		if (syncedIds.contains(levelId)) {
			return CraftSyncClient.CLOUD;
		}
		return Account.connected() ? CraftSyncClient.CLOUD_OFF : null;
	}

	private static void refreshSyncedIds(Minecraft client) {
		Path saves = client.getLevelSource().getBaseDir();
		// Off the render thread: the state of a big world lists thousands of files.
		CompletableFuture.runAsync(() -> {
			try (Stream<Path> worlds = Files.list(saves)) {
				syncedIds = worlds.filter(WorldState::isSynced).map(p -> p.getFileName().toString()).collect(Collectors.toSet());
			} catch (IOException e) {
				syncedIds = Set.of();
			}
		}, Thread::startVirtualThread);
	}

	private static void welcomeOnce() {
		if (Account.connected()) {
			return;
		}
		Path flag = FabricLoader.getInstance().getGameDir().resolve("craftsync/welcomed");
		if (Files.exists(flag)) {
			return;
		}
		try {
			Files.createDirectories(flag.getParent());
			Files.writeString(flag, "");
		} catch (IOException e) {
			LOG.warn("Could not write {}", flag, e);
		}
		CraftSyncClient.toast("craftsync.toast.welcome");
	}
}
