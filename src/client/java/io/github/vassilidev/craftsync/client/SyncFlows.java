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
import java.util.concurrent.atomic.AtomicBoolean;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.PopupScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FileUtil;
import net.minecraft.world.level.storage.LevelStorageSource;
import org.eclipse.jgit.revwalk.RevCommit;
import org.jspecify.annotations.Nullable;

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
		runTask(back, title, task, then, null);
	}

	/** With {@code playLocal}, a failure while opening a world still lets the player play the copy already on this computer. */
	static void runTask(Screen back, Component title, Task task, Runnable then, @Nullable Runnable playLocal) {
		Minecraft mc = Minecraft.getInstance();
		mc.gui.setScreen(new ProgressScreen(title));
		WorldSync.IO.execute(() -> {
			try {
				task.run();
				mc.execute(then);
			} catch (Exception e) {
				mc.execute(() -> showError(back, e, () -> runTask(back, title, task, then, playLocal), playLocal));
			}
		});
	}

	static void showError(Screen back, Throwable error, Runnable retry) {
		showError(back, error, retry, null);
	}

	static void showError(Screen back, Throwable error, Runnable retry, @Nullable Runnable playLocal) {
		CraftSyncClient.LOGGER.warn("CraftSync action failed", error);
		Minecraft mc = Minecraft.getInstance();
		PopupScreen.Builder popup = new PopupScreen.Builder(back, Component.translatable("craftsync.error.title"))
			.setWidth(340)
			.addMessage(describe(error));
		SyncException known = find(error);
		switch (known != null ? known.next : SyncException.Next.RETRY) {
			case FIX_IN_MENU -> popup.addButton(Component.translatable("craftsync.error.fix"),
				p -> mc.gui.setScreen(back instanceof SyncScreen ? back : new SyncScreen(back)));
			case RETRY -> popup.addButton(Component.translatable("craftsync.retry"), p -> retry.run());
			case BACK -> {}
		}
		if (playLocal != null) {
			popup.addButton(Component.translatable("craftsync.play_local"), p -> playLocal.run());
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
		return Component.translatable("craftsync.error.generic");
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
			case DOWNLOAD -> () -> runTask(parent, downloading, () -> WorldSync.download(world, WorldSync.state(world), check.head()), open, open);
			case CONFLICT -> () -> {
				String when = info != null ? date(info.time()) : "?";
				String levelId = world.getFileName().toString();
				// Whichever version loses is kept as its own world: nothing is ever thrown away. Made once, even on retry.
				AtomicBoolean copied = new AtomicBoolean();
				mc.gui.setScreen(new PopupScreen.Builder(parent, Component.translatable("craftsync.conflict.title", state.name))
					.setWidth(420)
					.addMessage(Component.translatable("craftsync.conflict.message", host, when))
					.addButton(Component.translatable("craftsync.conflict.local"), p -> runTask(parent,
						Component.translatable("craftsync.activity.upload", state.name), () -> {
							if (!copied.get()) {
								copyRemote(levelId, check.head(), copyName(state.name, host));
								copied.set(true);
							}
							WorldSync.uploadClosedWorld(world, WorldSync.state(world), check.head());
						}, open, open))
					.addButton(Component.translatable("craftsync.conflict.remote", host), p -> runTask(parent, downloading, () -> {
							if (!copied.get()) {
								copyWorld(levelId, copyName(state.name, WorldSync.host()));
								copied.set(true);
							}
							WorldSync.download(world, WorldSync.state(world), check.head());
						}, open, open))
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

	private static String copyName(String name, String host) {
		return Component.translatable("craftsync.copy_suffix", name, host).getString();
	}

	/** Copies a world into a new, unsynced folder and renames it. */
	static void copyWorld(String levelId, String newName) throws IOException {
		LevelStorageSource source = Minecraft.getInstance().getLevelSource();
		String id = FileUtil.findAvailableName(source.getBaseDir(), levelId, "");
		WorldSync.copyTree(source.getLevelPath(levelId), source.getLevelPath(id));
		rename(source, id, newName);
	}

	/** Saves a version from GitHub as a new, unsynced world. */
	static void copyRemote(String levelId, RevCommit commit, String newName) throws Exception {
		LevelStorageSource source = Minecraft.getInstance().getLevelSource();
		String id = FileUtil.findAvailableName(source.getBaseDir(), levelId, "");
		WorldSync.extract(commit, source.getLevelPath(id));
		rename(source, id, newName);
	}

	private static void rename(LevelStorageSource source, String id, String newName) throws IOException {
		try (LevelStorageSource.LevelStorageAccess access = source.createAccess(id)) {
			access.renameLevel(newName);
		}
	}
}
