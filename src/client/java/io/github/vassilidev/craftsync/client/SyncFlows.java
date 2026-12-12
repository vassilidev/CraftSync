package io.github.vassilidev.craftsync.client;

import java.io.IOException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.net.http.HttpTimeoutException;
import java.nio.channels.UnresolvedAddressException;
import java.nio.file.Files;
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

	/** "5 min ago", or the date once it's older than a day. */
	static Component ago(long millis) {
		long minutes = Math.max(0, System.currentTimeMillis() - millis) / 60_000;
		if (minutes < 1) {
			return Component.translatable("craftsync.ago.now");
		}
		if (minutes < 60) {
			return Component.translatable("craftsync.ago.minutes", minutes);
		}
		if (minutes < 24 * 60) {
			return Component.translatable("craftsync.ago.hours", minutes / 60);
		}
		return Component.literal(date(millis));
	}

	/** The line under a world's name: only on this computer, not uploaded yet, or when it last matched GitHub. */
	static Component status(WorldSync.@Nullable State state) {
		if (state == null) {
			return Component.translatable("craftsync.status.local");
		}
		if (state.commit == null) {
			return Component.translatable("craftsync.status.never");
		}
		return state.synced > 0
			? Component.translatable("craftsync.status.synced", ago(state.synced))
			: Component.translatable("craftsync.status.synced_plain");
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
		resolve(parent, world, check, open, open);
	}

	static void resolve(Screen parent, Path world, WorldSync.Check check, Runnable open, @Nullable Runnable playLocal) {
		Minecraft mc = Minecraft.getInstance();
		WorldSync.State state = WorldSync.state(world);
		WorldSync.Info info = check.info();
		String host = info != null ? info.host() : "?";
		Component downloading = Component.translatable("craftsync.activity.download", state.name);

		Runnable proceed = switch (check.plan()) {
			case PLAY -> open;
			case DOWNLOAD -> () -> runTask(parent, downloading, () -> WorldSync.download(world, WorldSync.state(world), check.head()), open, playLocal);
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
						}, open, playLocal))
					.addButton(Component.translatable("craftsync.conflict.remote", host), p -> runTask(parent, downloading, () -> {
							if (!copied.get()) {
								copyWorld(levelId, copyName(state.name, WorldSync.host()));
								copied.set(true);
							}
							WorldSync.download(world, WorldSync.state(world), check.head());
						}, open, playLocal))
					.build());
			};
		};

		// Only when opening to play: playing in parallel is what splits a world in two.
		if (playLocal != null && info != null && info.openElsewhere()) {
			mc.gui.setScreen(new PopupScreen.Builder(parent, Component.translatable("craftsync.open_elsewhere.title", state.name, host))
				.addMessage(Component.translatable("craftsync.open_elsewhere.message"))
				.addButton(Component.translatable("craftsync.open_elsewhere.play"), p -> proceed.run())
				.addButton(CommonComponents.GUI_CANCEL, p -> mc.gui.setScreen(parent))
				.build());
		} else {
			proceed.run();
		}
	}

	/** "Upload" in the world list: this computer's version goes to GitHub, but never over a newer one. */
	static void send(Screen back, Path world, Runnable done) {
		String name = WorldSync.state(world).name;
		checkThen(back, world, (check, localChanges) -> {
			switch (check.plan()) {
				case PLAY -> {
					AtomicBoolean sent = new AtomicBoolean();
					runTask(back, Component.translatable("craftsync.activity.upload", name), () -> sent.set(WorldSync.send(world)), () -> {
						CraftSyncClient.toast(sent.get() ? "craftsync.toast.sent" : "craftsync.toast.up_to_date", name);
						done.run();
					});
				}
				case DOWNLOAD -> {
					WorldSync.Info info = check.info();
					Minecraft.getInstance().gui.setScreen(new PopupScreen.Builder(back, Component.translatable("craftsync.newer.title"))
						.setWidth(340)
						.addMessage(Component.translatable("craftsync.newer.message", name, info != null ? info.host() : "?", info != null ? date(info.time()) : "?"))
						.addButton(Component.translatable("craftsync.receive"), p -> resolve(back, world, check, received(name, done), null))
						.addButton(CommonComponents.GUI_BACK, p -> Minecraft.getInstance().gui.setScreen(back))
						.build());
				}
				case CONFLICT -> resolve(back, world, check, done, null);
			}
		});
	}

	/** "Download" in the world list: the GitHub version comes down, but never over changes GitHub doesn't have yet. */
	static void receive(Screen back, Path world, Runnable done) {
		String name = WorldSync.state(world).name;
		checkThen(back, world, (check, localChanges) -> {
			if (check.plan() != WorldSync.Plan.PLAY) {
				resolve(back, world, check, received(name, done), null);
			} else if (localChanges) {
				Minecraft.getInstance().gui.setScreen(new PopupScreen.Builder(back, Component.translatable("craftsync.local_newer.title"))
					.setWidth(340)
					.addMessage(Component.translatable("craftsync.local_newer.message", name))
					.addButton(Component.translatable("craftsync.send"), p -> send(back, world, done))
					.addButton(CommonComponents.GUI_BACK, p -> Minecraft.getInstance().gui.setScreen(back))
					.build());
			} else {
				CraftSyncClient.toast("craftsync.toast.up_to_date", name);
				done.run();
			}
		});
	}

	private static Runnable received(String name, Runnable done) {
		return () -> {
			CraftSyncClient.toast("craftsync.toast.received", name);
			done.run();
		};
	}

	private interface CheckResult {
		void accept(WorldSync.Check check, boolean localChanges);
	}

	private static void checkThen(Screen back, Path world, CheckResult then) {
		Minecraft mc = Minecraft.getInstance();
		mc.gui.setScreen(new ProgressScreen(Component.translatable("craftsync.checking", WorldSync.state(world).name)));
		WorldSync.IO.execute(() -> {
			try {
				WorldSync.Check check = WorldSync.check(world);
				boolean localChanges = check.plan() == WorldSync.Plan.PLAY && WorldSync.hasLocalChanges(world);
				mc.execute(() -> then.accept(check, localChanges));
			} catch (Exception e) {
				mc.execute(() -> showError(back, e, () -> checkThen(back, world, then)));
			}
		});
	}

	/** Downloads a world that is on GitHub but not on this computer; it stays synced. */
	static void download(Screen back, WorldSync.RemoteWorld remote, Runnable done) {
		String name = remote.info().name();
		LevelStorageSource source = Minecraft.getInstance().getLevelSource();
		runTask(back, Component.translatable("craftsync.activity.download", name), () -> {
			Files.createDirectories(source.getBaseDir());
			String id = FileUtil.findAvailableName(source.getBaseDir(), name, "");
			WorldSync.clone(source.getLevelPath(id), remote);
		}, () -> {
			CraftSyncClient.toast("craftsync.toast.got", name);
			done.run();
		});
	}

	/** Downloads the GitHub version of a world as a separate, unsynced world. */
	static void copy(Screen back, WorldSync.RemoteWorld remote, Runnable done) {
		String name = Component.translatable("craftsync.copy.name", remote.info().name()).getString();
		LevelStorageSource source = Minecraft.getInstance().getLevelSource();
		runTask(back, Component.translatable("craftsync.activity.copy", remote.info().name()), () -> {
			Files.createDirectories(source.getBaseDir());
			String id = FileUtil.findAvailableName(source.getBaseDir(), name, "");
			WorldSync.extract(WorldSync.latest(remote.branch()), source.getLevelPath(id));
			rename(source, id, name);
		}, () -> {
			CraftSyncClient.toast("craftsync.toast.copied", name);
			done.run();
		});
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
