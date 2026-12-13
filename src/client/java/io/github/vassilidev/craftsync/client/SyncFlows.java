package io.github.vassilidev.craftsync.client;

import static io.github.vassilidev.craftsync.CraftSync.LOG;
import static io.github.vassilidev.craftsync.client.CraftSyncClient.SYNC;

import io.github.vassilidev.craftsync.sync.Activity;
import io.github.vassilidev.craftsync.sync.Sync;
import io.github.vassilidev.craftsync.sync.SyncException;
import io.github.vassilidev.craftsync.sync.WorldFolder;
import io.github.vassilidev.craftsync.sync.WorldInfo;
import io.github.vassilidev.craftsync.sync.WorldState;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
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
	static Component status(@Nullable WorldState state) {
		if (state == null) {
			return Component.translatable("craftsync.status.local");
		}
		if (!state.uploaded()) {
			return Component.translatable("craftsync.status.never");
		}
		return state.synced() > 0
			? Component.translatable("craftsync.status.synced", ago(state.synced()))
			: Component.translatable("craftsync.status.synced_plain");
	}

	static void runTask(Screen back, Component title, Task task, Runnable then) {
		runTask(back, title, task, then, null);
	}

	/** With {@code playLocal}, a failure while opening a world still lets the player play the copy already on this computer. */
	static void runTask(Screen back, Component title, Task task, Runnable then, @Nullable Runnable playLocal) {
		Minecraft mc = Minecraft.getInstance();
		// "Cancel" leaves at once; the task stops at its next file, before the world is touched.
		AtomicBoolean cancelled = new AtomicBoolean();
		mc.gui.setScreen(new ProgressScreen(title, null, () -> {
			cancelled.set(true);
			mc.gui.setScreen(back);
		}));
		SYNC.execute(() -> {
			Activity.cancelWith(cancelled::get);
			try {
				task.run();
				if (!cancelled.get()) {
					mc.execute(then);
				}
			} catch (Exception e) {
				if (cancelled.get()) {
					LOG.info("CraftSync task cancelled: {}", e.toString());
				} else {
					mc.execute(() -> showError(back, e, () -> runTask(back, title, task, then, playLocal), playLocal));
				}
			} finally {
				Activity.cancelWith(null);
			}
		});
	}

	static void showError(Screen back, Throwable error, Runnable retry) {
		showError(back, error, retry, null);
	}

	static void showError(Screen back, Throwable error, Runnable retry, @Nullable Runnable playLocal) {
		LOG.warn("CraftSync action failed", error);
		Minecraft mc = Minecraft.getInstance();
		PopupScreen.Builder popup = new PopupScreen.Builder(back, Component.translatable("craftsync.error.title"))
			.setWidth(340)
			.addMessage(describe(error));
		SyncException known = SyncException.find(error);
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
		return CraftSyncClient.text(SyncException.describe(error));
	}

	/** Decides what happens before a synced world opens: play, download first, or ask which version wins. */
	static void resolve(Screen parent, Path world, Sync.Check check, Runnable open) {
		resolve(parent, world, check, open, open);
	}

	static void resolve(Screen parent, Path world, Sync.Check check, Runnable open, @Nullable Runnable playLocal) {
		Minecraft mc = Minecraft.getInstance();
		WorldState state = WorldState.of(world);
		WorldInfo info = check.info();

		Runnable proceed = switch (check.plan()) {
			case PLAY -> () -> checkGame(parent, state.name(), info, false, playLocal, open);
			case DOWNLOAD -> () -> checkGame(parent, state.name(), info, true, playLocal, () -> runTask(parent,
				Component.translatable("craftsync.activity.download", state.name()), () -> SYNC.download(world, check.head()), open, playLocal));
			case CONFLICT, OLDER -> () -> choose(parent, world, check, open, playLocal);
		};

		// Only when opening to play: playing in parallel is what splits a world in two.
		if (playLocal != null && info != null && SYNC.openElsewhere(info)) {
			mc.gui.setScreen(new PopupScreen.Builder(parent, Component.translatable("craftsync.open_elsewhere.title", state.name(), info.host()))
				.setWidth(340)
				.addMessage(Component.translatable("craftsync.open_elsewhere.message", date(info.time())))
				.addButton(Component.translatable("craftsync.open_elsewhere.play"), p -> proceed.run())
				.addButton(CommonComponents.GUI_CANCEL, p -> mc.gui.setScreen(parent))
				.build());
		} else {
			proceed.run();
		}
	}

	/**
	 * Before a version saved on another computer is downloaded or played here: a newer Minecraft's could break in this one,
	 * and without the mods it was played with, what they added disappears. Runs {@code then} once nothing stands in the way
	 * or the player chose to go on. Mods are only checked when opening: a download alone changes nothing in the game.
	 */
	private static void checkGame(Screen parent, String name, @Nullable WorldInfo info, boolean download, @Nullable Runnable playLocal, Runnable then) {
		Minecraft mc = Minecraft.getInstance();
		if (info != null && download && info.dataVersion() > CraftSyncClient.HERE.get().dataVersion()) {
			PopupScreen.Builder popup = new PopupScreen.Builder(parent, Component.translatable("craftsync.newer_game.title", name))
				.setWidth(360)
				.addMessage(Component.translatable("craftsync.newer_game.message", info.host()));
			if (playLocal != null) {
				popup.addButton(Component.translatable("craftsync.play_local"), p -> playLocal.run());
			}
			mc.gui.setScreen(popup.addButton(CommonComponents.GUI_BACK, p -> mc.gui.setScreen(parent)).build());
			return;
		}
		List<String> missing = info == null || playLocal == null ? List.of() : info.missingMods(CraftSyncClient.INSTALLED.get());
		if (missing.isEmpty()) {
			then.run();
			return;
		}
		mc.gui.setScreen(new PopupScreen.Builder(parent, Component.translatable("craftsync.missing_mods.title", name))
			.setWidth(360)
			.addMessage(Component.translatable("craftsync.missing_mods.message", info.host(), String.join(", ", missing)))
			.addButton(Component.translatable("craftsync.missing_mods.open"), p -> then.run())
			.addButton(CommonComponents.GUI_BACK, p -> mc.gui.setScreen(parent))
			.build());
	}

	/**
	 * Both sides changed, or the folder holds an older version than the one this computer last had: the player picks which
	 * one goes on. Whichever loses is kept as its own world: nothing is ever thrown away.
	 */
	private static void choose(Screen parent, Path world, Sync.Check check, Runnable open, @Nullable Runnable playLocal) {
		WorldState state = WorldState.of(world);
		WorldInfo info = check.info();
		String host = info != null ? info.host() : "?";
		String when = info != null ? date(info.time()) : "?";
		String levelId = world.getFileName().toString();
		boolean older = check.plan() == Sync.Plan.OLDER;
		// Made once, even on retry.
		AtomicBoolean copied = new AtomicBoolean();
		Runnable latest = () -> runTask(parent, Component.translatable("craftsync.activity.download", state.name()), () -> {
			if (!copied.get()) {
				copyWorld(levelId, copyName(state.name(), SYNC.host()));
				copied.set(true);
			}
			SYNC.download(world, check.head());
		}, open, playLocal);
		Minecraft.getInstance().gui.setScreen(new PopupScreen.Builder(parent, Component.translatable(older ? "craftsync.older.title" : "craftsync.conflict.title", state.name()))
			.setWidth(420)
			.addMessage(Component.translatable(older ? "craftsync.older.message" : "craftsync.conflict.message", host, when))
			.addButton(Component.translatable(older ? "craftsync.older.keep" : "craftsync.conflict.local"), p -> runTask(parent,
				Component.translatable("craftsync.activity.upload", state.name()), () -> {
					if (!copied.get()) {
						copyRemote(levelId, check.head(), copyName(state.name(), host));
						copied.set(true);
					}
					SYNC.uploadClosedWorld(world, check.head());
				}, open, playLocal))
			.addButton(Component.translatable(older ? "craftsync.older.latest" : "craftsync.conflict.remote", host),
				p -> checkGame(parent, state.name(), info, true, playLocal, latest))
			.build());
	}

	/** "Upload" in the world list: this computer's version goes to GitHub, but never over a newer one. */
	static void send(Screen back, Path world, Runnable done) {
		WorldState state = WorldState.of(world);
		if (state == null) {
			// No longer synced since the screen was drawn (another account's world): show it as it is now.
			done.run();
			return;
		}
		String name = state.name();
		checkThen(back, world, (check, localChanges) -> {
			switch (check.plan()) {
				case PLAY -> {
					AtomicBoolean sent = new AtomicBoolean();
					runTask(back, Component.translatable("craftsync.activity.upload", name), () -> sent.set(SYNC.send(world)), () -> {
						CraftSyncClient.toast(sent.get() ? "craftsync.toast.sent" : "craftsync.toast.up_to_date", name);
						done.run();
					});
				}
				case DOWNLOAD -> {
					WorldInfo info = check.info();
					Minecraft.getInstance().gui.setScreen(new PopupScreen.Builder(back, Component.translatable("craftsync.newer.title"))
						.setWidth(340)
						.addMessage(Component.translatable("craftsync.newer.message", name, info != null ? info.host() : "?", info != null ? date(info.time()) : "?"))
						.addButton(Component.translatable("craftsync.receive"), p -> resolve(back, world, check, received(name, done), null))
						.addButton(CommonComponents.GUI_BACK, p -> Minecraft.getInstance().gui.setScreen(back))
						.build());
				}
				case CONFLICT, OLDER -> resolve(back, world, check, done, null);
			}
		});
	}

	/** "Download" in the world list: the GitHub version comes down, but never over changes GitHub doesn't have yet. */
	static void receive(Screen back, Path world, Runnable done) {
		WorldState state = WorldState.of(world);
		if (state == null) {
			done.run();
			return;
		}
		String name = state.name();
		checkThen(back, world, (check, localChanges) -> {
			if (check.plan() != Sync.Plan.PLAY) {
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
		void accept(Sync.Check check, boolean localChanges);
	}

	/** Cancellable like any task: the check waits behind whatever the sync thread is doing, an upload over a bad network say. */
	private static void checkThen(Screen back, Path world, CheckResult then) {
		AtomicReference<Sync.Check> check = new AtomicReference<>();
		AtomicBoolean localChanges = new AtomicBoolean();
		runTask(back, Component.translatable("craftsync.checking", WorldState.of(world).name()), () -> {
			check.set(SYNC.check(world));
			localChanges.set(check.get().plan() == Sync.Plan.PLAY && SYNC.hasLocalChanges(world));
		}, () -> then.accept(check.get(), localChanges.get()));
	}

	/** Downloads a world that is on GitHub but not on this computer; it stays synced. */
	static void download(Screen back, Sync.RemoteWorld remote, Runnable done) {
		String name = remote.info().name();
		LevelStorageSource source = Minecraft.getInstance().getLevelSource();
		runTask(back, Component.translatable("craftsync.activity.download", name), () -> {
			Files.createDirectories(source.getBaseDir());
			String id = FileUtil.findAvailableName(source.getBaseDir(), name, "");
			SYNC.clone(source.getLevelPath(id), remote);
		}, () -> {
			CraftSyncClient.toast("craftsync.toast.got", name);
			done.run();
		});
	}

	/** Downloads the GitHub version of a world as a separate, unsynced world. */
	static void copy(Screen back, Sync.RemoteWorld remote, Runnable done) {
		String name = Component.translatable("craftsync.copy.name", remote.info().name()).getString();
		LevelStorageSource source = Minecraft.getInstance().getLevelSource();
		runTask(back, Component.translatable("craftsync.activity.copy", remote.info().name()), () -> {
			Files.createDirectories(source.getBaseDir());
			String id = FileUtil.findAvailableName(source.getBaseDir(), name, "");
			SYNC.extract(SYNC.latest(remote.branch()), source.getLevelPath(id));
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
		WorldFolder.copyTree(source.getLevelPath(levelId), source.getLevelPath(id));
		rename(source, id, newName);
	}

	/** Saves a version from GitHub as a new, unsynced world. */
	static void copyRemote(String levelId, RevCommit commit, String newName) throws Exception {
		LevelStorageSource source = Minecraft.getInstance().getLevelSource();
		String id = FileUtil.findAvailableName(source.getBaseDir(), levelId, "");
		SYNC.extract(commit, source.getLevelPath(id));
		rename(source, id, newName);
	}

	private static void rename(LevelStorageSource source, String id, String newName) throws IOException {
		try (LevelStorageSource.LevelStorageAccess access = source.createAccess(id)) {
			access.renameLevel(newName);
		}
	}
}
