package io.github.vassilidev.craftsync.client;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.SpriteIconButton;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.components.toasts.SystemToast;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.worldselection.CreateWorldScreen;
import net.minecraft.client.gui.screens.worldselection.SelectWorldScreen;
import net.minecraft.client.gui.screens.worldselection.WorldOpenFlows;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class CraftSyncClient implements ClientModInitializer {
	public static final String MOD_ID = "craftsync";
	public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

	public static final Identifier CLOUD = id("cloud");
	public static final Identifier CLOUD_OFF = id("cloud_off");
	public static final Identifier SYNCING = id("syncing");

	private static volatile Set<String> syncedIds = Set.of();
	private static boolean bypassOpen;

	@Override
	public void onInitializeClient() {
		ServerLifecycleEvents.SERVER_STARTED.register(server -> WorldSync.begin(worldPath(server)));
		ServerLifecycleEvents.AFTER_SAVE.register((server, flush, force) -> WorldSync.onSave(server, flush));
		ServerLifecycleEvents.SERVER_STOPPED.register(server -> WorldSync.end());
		ClientLifecycleEvents.CLIENT_STOPPING.register(client -> WorldSync.onClientStopping(client.getSingleplayerServer() != null));

		HudElementRegistry.addLast(id("activity"), (graphics, delta) -> drawActivity(graphics, false));

		ScreenEvents.AFTER_INIT.register((client, screen, width, height) -> {
			if (screen instanceof SelectWorldScreen) {
				refreshSyncedIds(client);
				SpriteIconButton button = cloudButton(Component.translatable("craftsync.title"), () -> client.gui.setScreen(new SyncScreen(screen)));
				button.setPosition(width / 2 + 104, 22);
				Screens.getWidgets(screen).add(button);
				welcomeOnce();
			}
			if (screen instanceof CreateWorldScreen) {
				// With no world yet, "Singleplayer" lands here directly: this is where a new computer fetches its first world.
				SpriteIconButton button = cloudButton(Component.translatable("craftsync.fetch.tooltip"),
					() -> client.gui.setScreen(Account.connected() ? new RemoteWorldsScreen(screen) : new SyncScreen(screen)));
				int tabsRight = (width + Math.min(400, width) - 28) / 2;
				if (width - 24 >= tabsRight) {
					button.setPosition(width - 24, 2);
				} else {
					button.setPosition(4, height - 26);
				}
				Screens.getWidgets(screen).add(button);
				welcomeOnce();
			}
			if (screen instanceof SelectWorldScreen || screen instanceof TitleScreen) {
				ScreenEvents.afterExtract(screen).register((s, graphics, mouseX, mouseY, delta) -> drawActivity(graphics, true));
			}
		});
	}

	private static SpriteIconButton cloudButton(Component label, Runnable onPress) {
		SpriteIconButton button = SpriteIconButton.builder(label, b -> onPress.run(), true)
			.sprite(CLOUD, 16, 16)
			.width(20)
			.build();
		button.setTooltip(Tooltip.create(label));
		return button;
	}

	public static Identifier id(String path) {
		return Identifier.fromNamespaceAndPath(MOD_ID, path);
	}

	public static boolean isSynced(String levelId) {
		return syncedIds.contains(levelId);
	}

	static void refreshSyncedIds(Minecraft client) {
		Path saves = client.getLevelSource().getBaseDir();
		try (Stream<Path> worlds = Files.list(saves)) {
			syncedIds = worlds.filter(WorldSync::isSynced).map(p -> p.getFileName().toString()).collect(Collectors.toSet());
		} catch (IOException e) {
			syncedIds = Set.of();
		}
	}

	static void toast(String key, Object... args) {
		toast(Component.translatable(key, args));
	}

	static void toast(Component message) {
		Minecraft mc = Minecraft.getInstance();
		mc.execute(() -> SystemToast.add(mc.gui.toastManager(), SystemToast.SystemToastId.PERIODIC_NOTIFICATION,
			Component.translatable("craftsync.title"), message));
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
			LOGGER.warn("Could not write {}", flag, e);
		}
		toast("craftsync.toast.welcome");
	}

	private static Path worldPath(MinecraftServer server) {
		return server.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
	}

	private static void drawActivity(GuiGraphicsExtractor graphics, boolean withText) {
		Component activity = WorldSync.activity;
		if (activity == null) {
			return;
		}
		int x = graphics.guiWidth() - 20;
		graphics.blitSprite(RenderPipelines.GUI_TEXTURED, SYNCING, x, 4, 16, 16);
		if (withText) {
			Minecraft mc = Minecraft.getInstance();
			graphics.text(mc.font, activity, x - 4 - mc.font.width(activity), 8, 0xFFFFFFFF);
		}
	}

	/** Runs before vanilla opens a world: synced worlds are brought up to date first. */
	public static boolean interceptOpen(WorldOpenFlows flows, String levelId, Runnable onCancel) {
		if (bypassOpen) {
			bypassOpen = false;
			return false;
		}
		Minecraft mc = Minecraft.getInstance();
		Path world = mc.getLevelSource().getLevelPath(levelId);
		try {
			WorldSync.recover(world);
		} catch (IOException e) {
			SyncFlows.showError(mc.gui.screen(), e, () -> flows.openWorld(levelId, onCancel));
			return true;
		}
		WorldSync.State state = WorldSync.state(world);
		if (state == null || !Account.connected()) {
			return false;
		}

		Screen parent = mc.gui.screen();
		Runnable open = () -> {
			bypassOpen = true;
			flows.openWorld(levelId, onCancel);
		};
		// Whichever comes first wins: the check's answer, or the player choosing to play without waiting.
		AtomicBoolean settled = new AtomicBoolean();
		Runnable playLocal = () -> {
			if (settled.compareAndSet(false, true)) {
				open.run();
			}
		};
		mc.gui.setScreen(new ProgressScreen(Component.translatable("craftsync.checking", state.name), playLocal));
		WorldSync.IO.execute(() -> {
			try {
				WorldSync.Check check = WorldSync.check(world);
				mc.execute(() -> {
					if (settled.compareAndSet(false, true)) {
						SyncFlows.resolve(parent, world, check, open);
					}
				});
			} catch (Exception e) {
				LOGGER.warn("Sync check failed, opening the local copy", e);
				mc.execute(() -> {
					if (!settled.get()) {
						toast(SyncFlows.isOffline(e) ? Component.translatable("craftsync.toast.offline") : SyncFlows.describe(e));
					}
					playLocal.run();
				});
			}
		});
		return true;
	}
}
