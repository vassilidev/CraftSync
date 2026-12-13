package io.github.vassilidev.craftsync.sync;

import static io.github.vassilidev.craftsync.CraftSync.LOG;
import static io.github.vassilidev.craftsync.sync.WorldFolder.names;
import static io.github.vassilidev.craftsync.sync.WorldFolder.sameContent;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectInserter;
import org.eclipse.jgit.revwalk.RevCommit;
import org.jspecify.annotations.Nullable;

/**
 * One play session of a synced world: every save becomes a snapshot that replaces the previous one, so the whole session
 * is a single commit on top of the version it started from. Without a game, it only carries one upload of a closed world.
 */
final class Session {
	// Each snapshot replaces the previous one online, but GitHub keeps the region files it sent until its own cleanup. What
	// isn't up when the game stops goes up when it closes, or at the next start after a crash.
	private static final long MIN_SNAPSHOT_GAP_MS = 15 * 60 * 1000;

	private final Sync sync;
	final Path world;
	final WorldState state;
	final @Nullable Game game;
	@Nullable RevCommit base;
	@Nullable ObjectId last;
	Map<String, FileMeta> manifest;
	volatile boolean busy = true;
	// False until start() reached GitHub: offline when the world opened, it tries again at each save.
	volatile boolean started;
	volatile boolean broken;
	// Set by "Upload now": the result of the next upload is shown to the player.
	private volatile boolean announce;
	private boolean warnedUnreadable;
	private boolean warnedOffline;
	// The last upload found no network: saves stop copying the world, which would only grow until it comes back.
	private volatile boolean offline;
	// prime() took in changes that aren't online yet: a save with nothing new since still has them to send.
	private volatile boolean ahead;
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
			if (game != null && !game.name().equals(state.name)) {
				// Renamed in the game since it was turned on: the other computers get the new name with the next upload.
				state.name = game.name();
			}
			LOG.info("Session start: {} ({})", state.name, state.branch);
			ObjectId head = git.remoteHead(state.branch);
			boolean foreign = WorldState.foreign(state);
			// Checked again now that the account id is surely known: the world may have opened before it was.
			if (!WorldState.ours(state) || !WorldState.claim(world, state, head)) {
				LOG.info("{} is synced by another GitHub account: not synced here", state.name);
				// The world may already be closing, with its last upload queued behind this.
				broken = true;
				sync.drop(this);
				return;
			}
			if (head == null && state.uploaded()) {
				// Deleted online after it was uploaded: the player removed it there.
				LOG.info("{} is no longer online: sync turned off here", state.name);
				broken = true;
				sync.drop(this);
				WorldState.unlink(world);
				sync.notify.accept(new Message("craftsync.error.world_removed", state.name));
				return;
			}
			if (head == null) {
				// Never uploaded yet (a first upload cancelled): the first save sends the whole world.
				manifest = Map.of();
				LOG.info("{} is not online yet: the first save uploads all of it", state.name);
				started = true;
				prime();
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
			// A folder this game never synced (see WorldState.foreign): its changes aren't taken as this computer's progress.
			boolean changedElsewhere = foreign && !sameContent(WorldFolder.manifest(world, state.files), names(files));
			if (changedElsewhere || Sync.movedElsewhere(state, head, names(files))) {
				// The world was opened without the latest version (offline, or "play anyway"): never upload over it.
				LOG.info("{} changed on another computer since this one last saw it: uploads paused", state.name);
				pause();
				return;
			}
			boolean recorded = sameContent(state.files, names(files));
			ObjectId commit;
			try (ObjectInserter ins = git.inserter()) {
				files.put(WorldInfo.FILE, sync.insertInfo(ins, state.name, true, game));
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
				started = true;
				prime();
				LOG.info("Session ready: {}", state.name);
			} else {
				LOG.info("{} was pushed from another computer meanwhile: uploads paused", state.name);
				pause();
			}
		} catch (Exception e) {
			LOG.warn("Could not start sync session, trying again at the next save", e);
			if (SyncException.find(e) != null) {
				// Login gone, repository gone: another try can't do better, the message says what to do.
				broken = true;
				sync.notify.accept(SyncException.describe(e));
			} else if (!warnedOffline || announce) {
				warnedOffline = true;
				announce = false;
				sync.notify.accept(SyncException.isOffline(e) ? new Message("craftsync.toast.offline") : SyncException.describe(e));
			}
		} finally {
			busy = false;
		}
	}

	/**
	 * Hashes what changed since the last upload here, on the sync thread, so the next save only copies on the server thread
	 * what the game wrote since. Without it, turning sync on mid-game copies the whole world while the game is frozen.
	 */
	private void prime() {
		Map<String, long[]> scan;
		try {
			scan = WorldFolder.scan(world);
		} catch (IOException e) {
			return;
		}
		Set<String> changed = WorldFolder.changedSince(scan, manifest);
		if (changed.isEmpty()) {
			return;
		}
		long start = System.currentTimeMillis();
		Map<String, FileMeta> primed = new TreeMap<>(manifest);
		Activity.set(new Message("craftsync.activity.prepare", state.name));
		try (ObjectInserter ins = sync.git.inserter()) {
			int done = 0;
			for (String path : changed) {
				Activity.progress((float) done++ / changed.size());
				long[] stat = scan.get(path);
				try (InputStream in = Files.newInputStream(world.resolve(path))) {
					String sha = ins.insert(Constants.OBJ_BLOB, stat[0], in).name();
					// Written by the game while we read it: the copy may be torn, the next save takes it instead.
					if (WorldFolder.unchanged(world, scan, Set.of(path))) {
						primed.put(path, FileMeta.of(stat, sha));
					}
				} catch (IOException e) {
					LOG.debug("Left {} to the next save", path, e);
				}
			}
			ins.flush();
		} catch (Exception e) {
			LOG.warn("Could not prepare {} ahead of the first save", state.name, e);
			return;
		} finally {
			Activity.clear();
		}
		manifest = primed;
		ahead = true;
		LOG.info("{}: {} files prepared ahead of the first save in {} ms", state.name, changed.size(), System.currentTimeMillis() - start);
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
		if (!started) {
			busy = true;
			lastSnapshot = System.currentTimeMillis();
			sync.io.execute(() -> {
				start();
				if (started && announce) {
					// "Upload now" pressed while offline: the save that asked for it came too early.
					lastSnapshot = 0;
					game.requestSave();
				}
			});
			return;
		}
		if (offline) {
			// Nothing can go up: rather than copy more of the world at every save, look for the network in the background.
			busy = true;
			lastSnapshot = System.currentTimeMillis();
			sync.io.execute(this::lookForNetwork);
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
			// On purpose, on the server thread: while it is blocked the game can't write to the world, so this is the only moment
			// a copy is sure to be whole. Copying from another thread would race the game's own writes. The cost is a short
			// hitch after a save; prime() keeps it to what changed since the last save, not the whole world.
			Map<String, long[]> scan = WorldFolder.scan(world);
			Set<String> changed = WorldFolder.changedSince(scan, manifest);
			LOG.info("Save of {}: {} files changed since the session began", state.name, changed.size());
			if (changed.isEmpty() && last != null && !ahead) {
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
			// If one moved while we copied, the copy may be torn: skip this snapshot and take the next one. Mods that write
			// chunks on their own threads (C2ME, Moonrise) may cause this at most saves, untested: then the session goes up
			// whole with the final upload, made once the world is closed.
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
			} else {
				ahead = false;
			}
			if (!broken && announced) {
				sync.notify.accept(new Message("craftsync.toast.sent", state.name));
			}
		} catch (Exception e) {
			SyncException known = SyncException.find(e);
			if (known != null) {
				// Too big for GitHub, login gone: the next save can't do better, so say it once and stop.
				LOG.warn("Upload of {} stopped for this session", state.name, e);
				broken = true;
				sync.notify.accept(known.text);
			} else {
				LOG.warn("Autosave upload failed, will retry at next save", e);
				offline = SyncException.isOffline(e);
				if (announced) {
					sync.notify.accept(SyncException.describe(e));
				}
			}
		} finally {
			busy = false;
		}
	}

	/** Back online, the next save copies and sends everything that changed meanwhile; the final upload would anyway. */
	private void lookForNetwork() {
		try {
			sync.git.remoteHead(state.branch);
			LOG.info("{}: network back, the next save goes up", state.name);
			offline = false;
			lastSnapshot = 0;
			game.requestSave();
		} catch (Exception e) {
			LOG.debug("Still offline", e);
			if (announce) {
				announce = false;
				sync.notify.accept(new Message("craftsync.toast.offline"));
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
