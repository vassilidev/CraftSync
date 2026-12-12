package io.github.vassilidev.craftsync.client;

import java.io.IOException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.net.http.HttpTimeoutException;
import java.nio.channels.UnresolvedAddressException;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.util.Objects;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.PopupScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FileUtil;
import net.minecraft.world.level.storage.LevelStorageSource;

/** Flows shared by the screens: background tasks, errors, and what to do when a synced world is opened. */
final class SyncFlows {
	private static final DateTimeFormatter DATE = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT).withZone(ZoneId.systemDefault());

	interface Task {
		void run() throws Exception;
	}

	private SyncFlows() {}

	static String date(long millis) {
		return DATE.format(Instant.ofEpochMilli(millis));
	}

	static void runTask(Screen back, Component title, Task task, Runnable then) {
		Minecraft mc = Minecraft.getInstance();
		mc.gui.setScreen(new ProgressScreen(title));
		WorldSync.IO.execute(() -> {
			try {
				task.run();
				mc.execute(then);
			} catch (Exception e) {
				mc.execute(() -> showError(back, e, () -> runTask(back, title, task, then)));
			}
		});
	}

	static void showError(Screen back, Throwable error, Runnable retry) {
		CraftSyncClient.LOGGER.warn("CraftSync action failed", error);
		Minecraft mc = Minecraft.getInstance();
		PopupScreen.Builder popup = new PopupScreen.Builder(back, Component.translatable("craftsync.error.title")).addMessage(describe(error));
		SyncException known = find(error);
		if (known != null && known.fixInMenu) {
			popup.addButton(Component.translatable("craftsync.error.fix"), p -> mc.gui.setScreen(back instanceof SyncScreen ? back : new SyncScreen(back)));
		} else {
			popup.addButton(Component.translatable("craftsync.retry"), p -> retry.run());
		}
		popup.addButton(CommonComponents.GUI_BACK, p -> mc.gui.setScreen(back));
		mc.gui.setScreen(popup.build());
	}

	static Component describe(Throwable error) {
		SyncException known = find(error);
		if (known != null) {
			return known.text;
		}
		if (isOffline(error)) {
			return Component.translatable("craftsync.error.network");
		}
		return Component.translatable("craftsync.error.generic", Objects.toString(error.getMessage(), error.getClass().getSimpleName()));
	}

	static boolean isOffline(Throwable error) {
		for (Throwable t = error; t != null; t = t.getCause()) {
			if (t instanceof SocketException || t instanceof UnknownHostException || t instanceof SocketTimeoutException
				|| t instanceof HttpTimeoutException || t instanceof UnresolvedAddressException) {
				return true;
			}
		}
		return false;
	}

	private static SyncException find(Throwable error) {
		for (Throwable t = error; t != null; t = t.getCause()) {
			if (t instanceof SyncException e) {
				return e;
			}
		}
		return null;
	}

	/** Decides what happens before a synced world opens: play, download first, or ask which version wins. */
	static void resolve(Screen parent, Path world, WorldSync.Check check, Runnable open) {
		Minecraft mc = Minecraft.getInstance();
		WorldSync.State state = WorldSync.state(world);
		WorldSync.Info info = check.info();
		String host = info != null ? info.host() : "?";
		Component downloading = Component.translatable("craftsync.activity.download", state.name);

		Runnable proceed = switch (check.plan()) {
			case PLAY -> open;
			case DOWNLOAD -> () -> runTask(parent, downloading, () -> WorldSync.download(world, WorldSync.state(world), check.head()), open);
			case CONFLICT -> () -> {
				String when = info != null ? date(info.time()) : "?";
				String copyName = Component.translatable("craftsync.copy_suffix", state.name, WorldSync.host()).getString();
				mc.gui.setScreen(new PopupScreen.Builder(parent, Component.translatable("craftsync.conflict.title", state.name))
					.setWidth(420)
					.addMessage(Component.translatable("craftsync.conflict.message", host, when))
					.addButton(Component.translatable("craftsync.conflict.local"), p -> runTask(parent,
						Component.translatable("craftsync.activity.upload", state.name),
						() -> WorldSync.uploadClosedWorld(world, WorldSync.state(world), check.head()), open))
					.addButton(Component.translatable("craftsync.conflict.remote", host), p -> runTask(parent, downloading,
						() -> WorldSync.download(world, WorldSync.state(world), check.head()), open))
					.addButton(Component.translatable("craftsync.conflict.both"), p -> runTask(parent, downloading, () -> {
						copyWorld(world.getFileName().toString(), copyName);
						WorldSync.download(world, WorldSync.state(world), check.head());
					}, open))
					.build());
			};
		};

		if (info != null && info.openElsewhere()) {
			mc.gui.setScreen(new PopupScreen.Builder(parent, Component.translatable("craftsync.open_elsewhere.title", state.name, host))
				.addMessage(Component.translatable("craftsync.open_elsewhere.message"))
				.addButton(Component.translatable("craftsync.open_elsewhere.play"), p -> proceed.run())
				.addButton(CommonComponents.GUI_CANCEL, p -> mc.gui.setScreen(parent))
				.build());
		} else {
			proceed.run();
		}
	}

	/** Copies a world into a new, unsynced folder and renames it. */
	static void copyWorld(String levelId, String newName) throws IOException {
		LevelStorageSource source = Minecraft.getInstance().getLevelSource();
		String id = FileUtil.findAvailableName(source.getBaseDir(), levelId, "");
		WorldSync.copyTree(source.getLevelPath(levelId), source.getLevelPath(id));
		try (LevelStorageSource.LevelStorageAccess access = source.createAccess(id)) {
			access.renameLevel(newName);
		}
	}
}
