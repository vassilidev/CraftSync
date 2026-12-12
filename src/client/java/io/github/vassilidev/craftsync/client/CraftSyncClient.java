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
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.PopupScreen;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.SpriteIconButton;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.components.toasts.SystemToast;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.worldselection.CreateWorldScreen;
import net.minecraft.client.gui.screens.worldselection.SelectWorldScreen;
import net.minecraft.client.gui.screens.worldselection.WorldOpenFlows;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class CraftSyncClient implements ClientModInitializer {
	public static final String MOD_ID = "craftsync";
	public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

	public static final Identifier CLOUD = id("cloud");
	public static final Identifier CLOUD_OFF = id("cloud_off");
	public static final Identifier SYNCING = id("syncing");

	private static final SystemToast.SystemToastId ACTIVITY = new SystemToast.SystemToastId(2000L);

	private static volatile Set<String> syncedIds = Set.of();
	private static int activityTicks;
	private static boolean bypassOpen;

	@Override
	public void onInitializeClient() {
		ServerLifecycleEvents.SERVER_STARTED.register(server -> WorldSync.begin(worldPath(server)));
		ServerLifecycleEvents.AFTER_SAVE.register((server, flush, force) -> WorldSync.onSave(server, flush));
		ServerLifecycleEvents.SERVER_STOPPED.register(server -> WorldSync.end());
		ClientLifecycleEvents.CLIENT_STOPPING.register(client -> WorldSync.onClientStopping(client.getSingleplayerServer() != null));

		HudElementRegistry.addLast(id("activity"), (graphics, delta) -> drawActivity(graphics));
		ClientTickEvents.END_CLIENT_TICK.register(CraftSyncClient::showActivity);

		ScreenEvents.AFTER_INIT.register((client, screen, width, height) -> {
			if (screen instanceof SelectWorldScreen) {
				refreshSyncedIds(client);
				Component label = Component.translatable("craftsync.title");
				int labelled = client.font.width(label) + 30;
				// Next to the search box, with its name when there is room for it.
				boolean room = width / 2 + 104 + labelled <= width - 4;
				SpriteIconButton button = SpriteIconButton.builder(label, b -> client.gui.setScreen(new SyncScreen(screen)), !room)
					.sprite(CLOUD, 16, 16)
					.width(room ? labelled : 20)
					.build();
				button.setTooltip(Tooltip.create(Component.translatable("craftsync.open.tooltip")));
				button.setPosition(width / 2 + 104, 22);
				Screens.getWidgets(screen).add(button);
				welcomeOnce();
			}
			if (screen instanceof PauseScreen pause && pause.showsPauseMenu() && client.getSingleplayerServer() != null) {
				addPauseButton(client, screen, width, height);
			}
			if (screen instanceof CreateWorldScreen) {
				// With no world yet, "Singleplayer" lands here directly: this is where a new computer fetches its first world.
				SpriteIconButton button = cloudButton(Component.translatable("craftsync.fetch.tooltip"), () -> client.gui.setScreen(new SyncScreen(screen)));
				int tabsRight = (width + Math.min(400, width) - 28) / 2;
				if (width - 24 >= tabsRight) {
					button.setPosition(width - 24, 2);
				} else {
					button.setPosition(4, height - 26);
				}
				Screens.getWidgets(screen).add(button);
				welcomeOnce();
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

	/** The badge on a world in the vanilla list: synced, or not (only shown once CraftSync is set up). */
	public static @Nullable Identifier badge(String levelId) {
		if (syncedIds.contains(levelId)) {
			return CLOUD;
		}
		return Account.connected() ? CLOUD_OFF : null;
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

	/** Under the pause menu: whether this world is synced, and a button to upload it right now or to turn sync on. */
	private static void addPauseButton(Minecraft client, Screen screen, int width, int height) {
		IntegratedServer server = client.getSingleplayerServer();
		Path world = worldPath(server);
		int bottom = Screens.getWidgets(screen).stream().mapToInt(AbstractWidget::getBottom).max().orElse(height / 2);
		boolean below = bottom + 40 <= height;
		int buttonWidth = below ? 204 : 150;
		int x = below ? width / 2 - buttonWidth / 2 : 6;
		int y = below ? bottom + 12 : height - 26;
		String name = server.getWorldData().getLevelName();
		WorldSync.State onDisk = WorldSync.state(world);
		Button button = Button.builder(Component.empty(), b -> {
			if (!Account.connected()) {
				client.gui.setScreen(new SyncScreen(screen));
			} else if (WorldSync.live() != WorldSync.Live.OFF) {
				WorldSync.sendNow(server);
			} else if (WorldSync.isSynced(world)) {
				WorldSync.enableOpenWorld(server, world, name);
			} else {
				confirmEnable(client, screen, server, world, name);
			}
		}).bounds(x, y, buttonWidth, 20).build();
		StringWidget status = new StringWidget(Component.empty(), client.font);
		Screens.getWidgets(screen).add(button);
		Screens.getWidgets(screen).add(status);

		WorldSync.Live[] shown = {null};
		Runnable update = () -> {
			boolean synced = onDisk != null || WorldSync.liveState() != null;
			WorldSync.Live live = Account.connected() ? WorldSync.live() : WorldSync.Live.OFF;
			button.active = live == WorldSync.Live.READY || live == WorldSync.Live.OFF;
			Component label = Component.translatable(switch (live) {
				case OFF -> !Account.connected() ? "craftsync.pause.login" : synced ? "craftsync.pause.send" : "craftsync.pause.enable";
				case READY -> "craftsync.pause.send";
				case BUSY -> "craftsync.pause.busy";
				case PAUSED -> "craftsync.pause.paused";
			});
			button.setMessage(live == WorldSync.Live.BUSY ? withPercent(label) : label);
			if (shown[0] != live) {
				shown[0] = live;
				String tip = switch (live) {
					case BUSY -> "craftsync.pause.busy.tooltip";
					case PAUSED -> "craftsync.pause.paused.tooltip";
					default -> null;
				};
				button.setTooltip(tip == null ? null : Tooltip.create(Component.translatable(tip)));
			}
			WorldSync.State state = WorldSync.liveState();
			Component text = SyncFlows.status(state != null ? state : synced ? onDisk : null).copy().withStyle(ChatFormatting.GRAY);
			status.setMessage(text);
			status.setWidth(client.font.width(text));
			status.setPosition(below ? width / 2 - status.getWidth() / 2 : x, below ? y + 24 : y - 12);
		};
		update.run();
		ScreenEvents.afterTick(screen).register(s -> update.run());
	}

	/** Turning sync on puts the world on GitHub for good: never from a single click in the pause menu. */
	private static void confirmEnable(Minecraft client, Screen pause, MinecraftServer server, Path world, String name) {
		client.gui.setScreen(new PopupScreen.Builder(pause, Component.translatable("craftsync.enable.title", name))
			.addMessage(Component.translatable("craftsync.enable.message"))
			.addButton(Component.translatable("craftsync.sync.enable"), p -> {
				WorldSync.enableOpenWorld(server, world, name);
				client.gui.setScreen(pause);
			})
			.addButton(CommonComponents.GUI_CANCEL, p -> client.gui.setScreen(pause))
			.build());
	}

	private static Path worldPath(MinecraftServer server) {
		return server.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
	}

	private static void drawActivity(GuiGraphicsExtractor graphics) {
		if (WorldSync.activity == null) {
			return;
		}
		int x = graphics.guiWidth() - 20;
		graphics.blitSprite(RenderPipelines.GUI_TEXTURED, SYNCING, x, 4, 16, 16);
		Component percent = percent();
		if (percent != null) {
			Font font = Minecraft.getInstance().font;
			graphics.text(font, percent, x - 2 - font.width(percent), 8, 0xFFFFFFFF);
		}
	}

	static @Nullable Component percent() {
		float progress = WorldSync.progress;
		return progress < 0 ? null : Component.translatable("craftsync.percent", (int) (progress * 100));
	}

	/** What CraftSync is doing, with how far along it is when that is known. */
	static Component withPercent(Component text) {
		Component percent = percent();
		return percent == null ? text : text.copy().append(" ").append(percent);
	}

	/** In the menus, an upload or download that takes a while shows as a toast; in game the HUD icon is enough. */
	private static void showActivity(Minecraft client) {
		Component activity = WorldSync.activity;
		activityTicks = activity == null ? 0 : activityTicks + 1;
		if (activityTicks > 20 && client.level == null && !(client.gui.screen() instanceof ProgressScreen)) {
			SystemToast.addOrUpdate(client.gui.toastManager(), ACTIVITY, Component.translatable("craftsync.title"), withPercent(activity));
		} else {
			SystemToast.forceHide(client.gui.toastManager(), ACTIVITY);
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
		Runnable back = () -> {
			if (settled.compareAndSet(false, true)) {
				onCancel.run();
			}
		};
		mc.gui.setScreen(new ProgressScreen(Component.translatable("craftsync.checking", state.name), playLocal, back));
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
