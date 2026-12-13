package io.github.vassilidev.craftsync.client;

import io.github.vassilidev.craftsync.CraftSync;
import io.github.vassilidev.craftsync.github.Account;
import io.github.vassilidev.craftsync.sync.Game;
import io.github.vassilidev.craftsync.sync.Message;
import io.github.vassilidev.craftsync.sync.Sync;
import java.nio.file.Path;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.toasts.SystemToast;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.worldselection.CreateWorldScreen;
import net.minecraft.client.gui.screens.worldselection.SelectWorldScreen;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;

/** Connects the sync engine to the game: server events, menus and the HUD. */
public class CraftSyncClient implements ClientModInitializer {
	public static final Identifier CLOUD = id("cloud");
	public static final Identifier CLOUD_OFF = id("cloud_off");
	public static final Identifier SYNCING = id("syncing");

	static final Sync SYNC = new Sync(FabricLoader.getInstance().getGameDir().resolve("craftsync"), Account.STORAGE, CraftSyncClient::toast);

	@Override
	public void onInitializeClient() {
		SYNC.execute(() -> {
			Message loggedOut = Account.refresh();
			if (loggedOut != null) {
				toast(loggedOut);
			}
		});
		ServerLifecycleEvents.SERVER_STARTED.register(server -> SYNC.begin(worldPath(server), game(server)));
		ServerLifecycleEvents.AFTER_SAVE.register((server, flush, force) -> SYNC.onSave(flush));
		ServerLifecycleEvents.SERVER_STOPPED.register(server -> SYNC.end());
		ClientLifecycleEvents.CLIENT_STOPPING.register(client -> SYNC.onClientStopping(client.getSingleplayerServer() != null));

		ActivityIndicator.register();
		ScreenEvents.AFTER_INIT.register((client, screen, width, height) -> {
			if (screen instanceof SelectWorldScreen) {
				MenuButtons.addToWorldList(client, screen, width);
			} else if (screen instanceof CreateWorldScreen) {
				MenuButtons.addToCreateWorld(client, screen, width, height);
			} else if (screen instanceof PauseScreen pause && pause.showsPauseMenu() && client.getSingleplayerServer() != null) {
				PauseMenuButton.add(client, screen, width, height);
			}
		});
	}

	public static Identifier id(String path) {
		return Identifier.fromNamespaceAndPath(CraftSync.MOD_ID, path);
	}

	static Path worldPath(MinecraftServer server) {
		return server.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
	}

	static Game game(MinecraftServer server) {
		return new Game() {
			@Override
			public boolean running() {
				return server.isRunning();
			}

			@Override
			public String name() {
				return server.getWorldData().getLevelName();
			}

			@Override
			public void flushNow() {
				server.saveEverything(true, true, false);
			}

			@Override
			public void requestSave() {
				server.execute(() -> server.saveEverything(false, true, true));
			}
		};
	}

	static Component text(Message message) {
		return Component.translatable(message.key(), message.args());
	}

	static void toast(Message message) {
		toast(text(message));
	}

	static void toast(String key, Object... args) {
		toast(Component.translatable(key, args));
	}

	static void toast(Component message) {
		Minecraft mc = Minecraft.getInstance();
		mc.execute(() -> SystemToast.add(mc.gui.toastManager(), SystemToast.SystemToastId.PERIODIC_NOTIFICATION,
			Component.translatable("craftsync.title"), message));
	}
}
