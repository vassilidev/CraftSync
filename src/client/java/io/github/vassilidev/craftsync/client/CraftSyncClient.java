package io.github.vassilidev.craftsync.client;

import com.google.common.base.Suppliers;
import io.github.vassilidev.craftsync.CraftSync;
import io.github.vassilidev.craftsync.github.Account;
import io.github.vassilidev.craftsync.sync.Game;
import io.github.vassilidev.craftsync.sync.Message;
import io.github.vassilidev.craftsync.sync.Sync;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Supplier;
import java.util.stream.Stream;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.SharedConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.toasts.SystemToast;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.worldselection.CreateWorldScreen;
import net.minecraft.client.gui.screens.worldselection.SelectWorldScreen;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;

/** Connects the sync engine to the game: server events, menus and the HUD. */
public class CraftSyncClient implements ClientModInitializer {
	public static final Identifier CLOUD = id("cloud");
	public static final Identifier CLOUD_OFF = id("cloud_off");
	public static final Identifier SYNCING = id("syncing");
	static final Identifier HISTORY = id("history");

	static final Supplier<Sync.Here> HERE = Suppliers.memoize(CraftSyncClient::here);
	// What a world from another computer may need here: content namespaces and mod ids (a worldgen mod's biomes use its id).
	static final Supplier<Set<String>> INSTALLED = Suppliers.memoize(() -> {
		Set<String> installed = new HashSet<>(HERE.get().mods());
		FabricLoader.getInstance().getAllMods().forEach(mod -> installed.add(mod.getMetadata().getId()));
		return Set.copyOf(installed);
	});
	static final Sync SYNC = new Sync(FabricLoader.getInstance().getGameDir().resolve("craftsync"), Account.dataDir(), Account.STORAGE,
		CraftSyncClient::toast, HERE);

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
		ClientLifecycleEvents.CLIENT_STARTED.register(client -> SYNC.resumeUploads(client.getLevelSource().getBaseDir()));
		ClientLifecycleEvents.CLIENT_STOPPING.register(client -> SYNC.onClientStopping(client.getSingleplayerServer() != null));

		ActivityIndicator.register();
		ScreenEvents.AFTER_INIT.register((client, screen, width, height) -> {
			if (screen instanceof SelectWorldScreen) {
				MenuButtons.addToWorldList(client, screen, width);
			} else if (screen instanceof TitleScreen) {
				QuitButton.wrap(client, screen);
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

	/** This game's data version, and the mods that add blocks, items or creatures: a world saved with them needs them. */
	private static Sync.Here here() {
		Set<String> mods = new TreeSet<>();
		for (Registry<?> registry : List.of(BuiltInRegistries.BLOCK, BuiltInRegistries.ITEM, BuiltInRegistries.ENTITY_TYPE)) {
			for (Identifier key : registry.keySet()) {
				if (!key.getNamespace().equals(Identifier.DEFAULT_NAMESPACE)) {
					mods.add(key.getNamespace());
				}
			}
		}
		return new Sync.Here(SharedConstants.getCurrentVersion().dataVersion().version(), List.copyOf(mods));
	}

	/** Namespaces of the world's biomes, structures and dimensions, read from the server: datapack mods add them there. */
	private static Set<String> worldgenMods(MinecraftServer server) {
		Set<String> mods = new TreeSet<>();
		Stream.of(server.registryAccess().lookupOrThrow(Registries.BIOME).listElementIds(),
				server.registryAccess().lookupOrThrow(Registries.STRUCTURE).listElementIds(),
				server.levelKeys().stream())
			.flatMap(keys -> keys.map(key -> key.identifier().getNamespace()))
			.filter(namespace -> !namespace.equals(Identifier.DEFAULT_NAMESPACE))
			.forEach(mods::add);
		return Set.copyOf(mods);
	}

	static Path worldPath(MinecraftServer server) {
		return server.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
	}

	static Game game(MinecraftServer server) {
		Supplier<Set<String>> worldgen = Suppliers.memoize(() -> worldgenMods(server));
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

			@Override
			public Set<String> worldgenMods() {
				return worldgen.get();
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
