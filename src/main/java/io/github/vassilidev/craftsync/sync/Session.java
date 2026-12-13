package io.github.vassilidev.craftsync.sync;

import static io.github.vassilidev.craftsync.CraftSync.LOG;
import static io.github.vassilidev.craftsync.sync.WorldFolder.names;
import static io.github.vassilidev.craftsync.sync.WorldFolder.sameContent;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;
import java.util.Set;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectInserter;
import org.eclipse.jgit.revwalk.RevCommit;
import org.jspecify.annotations.Nullable;

/**
 * One play session of a synced world: every save becomes a snapshot that replaces the previous one, so the whole session
 * is a single commit on top of the version it started from. Without a game, it only carries one upload of a closed world.
 */
final class Session {
	private static final long MIN_SNAPSHOT_GAP_MS = 60 * 1000;

	private final Sync sync;
	final Path world;
	final WorldState state;
	private final @Nullable Game game;
	@Nullable RevCommit base;
	@Nullable ObjectId last;
	Map<String, FileMeta> manifest;
	volatile boolean busy = true;
	volatile boolean broken;
	// Set by "Upload now": the result of the next upload is shown to the player.
	private volatile boolean announce;
	private boolean warnedUnreadable;
	private long lastSnapshot;

	Session(Sync sync, Path world, WorldState state, @Nullable Game game) {
		this.sync = sync;
		this.world = world;
		this.state = state;
		this.game = game;
		this.manifest = state.files;
	}

	/** Runs on the sync thread when the world opens: marks it open online, or pauses uploads if another computer moved on. */
	void start() {
		GitStore git = sync.git;
		try {
			LOG.info("Session start: {} ({})", state.name, state.branch);
			ObjectId head = git.remoteHead(state.branch);
			if (head == null) {
				// The branch is gone (deleted, or another account): the first save sends the whole world.
				manifest = Map.of();
				LOG.info("{} is not online yet: the first save uploads all of it", state.name);
				return;
			}
			base = git.fetch(state.branch, head);
			WorldInfo info = git.readInfo(base);
			// Pruning rewrites the branch, so only do it while no other computer is in this world and could push.
			if ((info == null || !sync.openElsewhere(info)) && sync.prune(state.branch)) {
				head = git.remoteHead(state.branch);
				base = git.fetch(state.branch, head);
			}
			Map<String, ObjectId> files = git.readTree(base);
			if (Sync.movedElsewhere(state, head, names(files))) {
				// The world was opened without the latest version (offline, or "play anyway"): never upload over it.
				LOG.info("{} changed on another computer since this one last saw it: uploads paused", state.name);
				pause();
				return;
			}
			boolean recorded = sameContent(state.files, names(files));
			ObjectId commit;
			try (ObjectInserter ins = git.inserter()) {
				files.put(WorldInfo.FILE, sync.insertInfo(ins, state.name, true));
				commit = GitStore.insertCommit(ins, GitStore.writeTree(ins, files), base, "▶ " + sync.machine.host());
				ins.flush();
			}
			state.pending = commit.name();
			state.save(world);
			if (git.push(state.branch, commit, head)) {
				last = commit;
				// The head was our own unconfirmed push: keep it marked as ours until a real snapshot is recorded.
				if (recorded) {
					state.commit = commit.name();
					state.pending = null;
				}
				state.save(world);
				LOG.info("Session ready: {}", state.name);
			} else {
				LOG.info("{} was pushed from another computer meanwhile: uploads paused", state.name);
				pause();
			}
		} catch (Exception e) {
			broken = true;
			LOG.warn("Could not start sync session, playing offline", e);
			sync.notify.accept(SyncException.isOffline(e) ? new Message("craftsync.toast.offline") : SyncException.describe(e));
		} finally {
			busy = false;
		}
	}

	private void pause() {
		broken = true;
		sync.notify.accept(new Message("craftsync.toast.conflict_later"));
	}

	/** Called on the server thread after every save; vanilla autosaves don't flush chunk IO, so we force one. */
	void onSave(boolean flush) {
		if (busy || broken || !game.running() || System.currentTimeMillis() - lastSnapshot < MIN_SNAPSHOT_GAP_MS) {
			return;
		}
		if (!flush) {
			// Costs a short hitch every autosave, which is acceptable in singleplayer.
			game.flushNow();
			return;
		}

		busy = true;
		lastSnapshot = System.currentTimeMillis();
		try {
			// Copy what changed while the server thread is blocked: the game itself can't write to the world during the copy.
			Map<String, long[]> scan = WorldFolder.scan(world);
			Set<String> changed = WorldFolder.changedSince(scan, manifest);
			LOG.info("Save of {}: {} files changed since the session began", state.name, changed.size());
			if (changed.isEmpty() && last != null) {
				busy = false;
				if (announce) {
					announce = false;
					sync.notify.accept(new Message("craftsync.toast.up_to_date", state.name));
				}
				return;
			}
			Path stage = sync.home.resolve("staging");
			WorldFolder.deleteTree(stage);
			for (String path : changed) {
				Path target = stage.resolve(path);
				Files.createDirectories(target.getParent());
				Files.copy(world.resolve(path), target, StandardCopyOption.COPY_ATTRIBUTES);
			}
			// Some region files (points of interest) are still written by a background worker after the save returns.
			// If one moved while we copied, the copy may be torn: skip this snapshot and take the next one.
			if (!WorldFolder.unchanged(world, scan, changed)) {
				LOG.info("A file of {} was still being written: snapshot skipped", state.name);
				busy = false;
				lastSnapshot = 0;
				if (announce) {
					// Try again in a moment instead of dropping the player's request.
					game.requestSave();
				}
				return;
			}
			sync.io.execute(() -> uploadSnapshot(scan, changed, stage));
		} catch (IOException e) {
			busy = false;
			announce = false;
			LOG.warn("Could not snapshot world", e);
			if (!warnedUnreadable && sync.warnIfUnreadable(e)) {
				warnedUnreadable = true;
			}
		}
	}

	private void uploadSnapshot(Map<String, long[]> scan, Set<String> changed, Path stage) {
		boolean announced = announce;
		announce = false;
		try {
			if (!sync.upload(this, scan, changed, stage, true)) {
				pause();
			} else if (announced) {
				sync.notify.accept(new Message("craftsync.toast.sent", state.name));
			}
		} catch (Exception e) {
			LOG.warn("Autosave upload failed, will retry at next save", e);
			if (announced) {
				sync.notify.accept(SyncException.describe(e));
			}
		} finally {
			busy = false;
		}
	}

	void uploadNow() {
		LOG.info("Upload of {} requested from the pause menu", state.name);
		lastSnapshot = 0;
		announce = true;
		game.requestSave();
	}
}
