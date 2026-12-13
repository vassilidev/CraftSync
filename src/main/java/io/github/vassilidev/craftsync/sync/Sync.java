package io.github.vassilidev.craftsync.sync;

import static io.github.vassilidev.craftsync.CraftSync.LOG;
import static io.github.vassilidev.craftsync.sync.WorldFolder.names;
import static io.github.vassilidev.craftsync.sync.WorldFolder.sameContent;
import static io.github.vassilidev.craftsync.sync.WorldFolder.shas;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectInserter;
import org.eclipse.jgit.revwalk.RevCommit;
import org.jspecify.annotations.Nullable;

/**
 * The sync engine. Upload after saves, download before playing, never upload over a version this computer hasn't
 * seen, and never throw a version away: the one that isn't kept stays in the history or becomes its own world.
 */
public final class Sync {
	// GitHub as storage is a deliberate trade-off: region files are already compressed, so each session adds a copy of
	// the ones it changed, GitHub frees the space of pruned versions only later, and it advises repositories under 1 to
	// 5 GB. Keeping 10 versions bounds it; the README's FAQ tells players the sizes. Pruning rewrites every commit, which
	// costs a full download to a computer that comes back after GitHub dropped the old ones: it waits for 5 more.
	private static final int KEEP = 10;
	private static final int PRUNE_AT = KEEP + 5;
	private static final String RESTORED = "↺";
	private static final String MOVED = "craftsync.error.moved";
	// GitHub refuses a file over 100 MiB and a push over 2 GB: a bigger upload goes in parts of at most maxPush.
	private static final long MAX_FILE = 100L << 20;
	static long maxPush = 1_000_000_000L;

	/** OLDER: the folder holds an older version than the one this computer last had, put back from a backup most often. */
	public enum Plan { PLAY, DOWNLOAD, CONFLICT, OLDER }

	/**
	 * What opening a world needs first; {@code head} is the version online when there is one to download or choose, and
	 * {@code info} tells about the game that saved the latest version, when it is known without downloading it.
	 */
	public record Check(Plan plan, @Nullable RevCommit head, @Nullable WorldInfo info) {}

	/** The game this is: written next to each version, so that another computer can tell before opening it. */
	public record Here(int dataVersion, List<String> mods) {}

	/** One version of a world online: one play session, or a version brought back. */
	public record Version(String id, long time, String host, boolean restored) {}

	public record RemoteWorld(String branch, WorldInfo info) {}

	/** What the pause menu shows for the world being played. */
	public enum Live { OFF, READY, BUSY, PAUSED }

	final Path home;
	final GitStore git;
	final Machine machine;
	final Consumer<Message> notify;
	private final Storage storage;
	private final Supplier<Here> here;
	final ExecutorService io = Executors.newSingleThreadExecutor(r -> {
		Thread thread = new Thread(r, "CraftSync");
		thread.setDaemon(true);
		return thread;
	});

	private volatile @Nullable Session session;
	private volatile boolean closing;
	private volatile boolean finishing;
	private volatile boolean resuming;

	/**
	 * {@code home} holds the local cache, {@code data} what the computer knows of its worlds (see {@link WorldState#keepIn});
	 * {@code notify} shows a message to the player from any thread.
	 */
	public Sync(Path home, Path data, Storage storage, Consumer<Message> notify, Supplier<Here> here) {
		this.home = home;
		this.storage = storage;
		this.notify = notify;
		this.here = here;
		this.git = new GitStore(home, storage);
		this.machine = new Machine(home);
		WorldState.account = storage::accountId;
		WorldState.keepIn(data, home);
	}

	/** Runs a task on the sync thread, after every task queued before it. */
	public void execute(Runnable task) {
		io.execute(task);
	}

	/** True until the last upload of a world that was just closed has read its files: it must not be opened meanwhile. */
	public boolean finishing() {
		return finishing;
	}

	/** An upload no screen waits for is running: the last one of a session, or one resumed at startup. */
	public boolean uploading() {
		return finishing || resuming;
	}

	public String host() {
		return machine.host();
	}

	/** The game is still open on another computer, according to the last version it uploaded. */
	public boolean openElsewhere(WorldInfo info) {
		// No time limit: a paused game saves nothing, and two computers' clocks needn't agree. After a crash the flag stays
		// until the world is played again, which only costs a click on "Play anyway".
		return info.open() && !info.pc().equals(machine.id());
	}

	/** True when the remote holds something this computer never had: uploading over it would erase another computer's game. */
	static boolean movedElsewhere(WorldState state, ObjectId head, Map<String, String> remote) {
		// Contents are compared too: pruning the history rewrites commit ids without changing any file.
		return !head.name().equals(state.commit)
			&& !head.name().equals(state.pending)
			&& !sameContent(state.files, remote);
	}

	public Check check(Path world) throws Exception {
		WorldState state = WorldState.of(world);
		ObjectId head = git.remoteHead(state.branch);
		boolean foreign = WorldState.foreign(state);
		if (!WorldState.ours(state) || !WorldState.claim(world, state, head)) {
			// Not PLAY: the world just stopped being synced here, and every caller expects a synced one. Opening it plays it anyway.
			throw new SyncException(new Message("craftsync.error.other_account"), SyncException.Next.BACK);
		}
		if (head == null) {
			if (state.uploaded()) {
				throw removed(world, state);
			}
			return new Check(Plan.PLAY, null, null);
		}
		if (head.name().equals(state.commit)) {
			if (foreign && hasLocalChanges(world)) {
				LOG.info("Check {}: changed in a folder this game didn't sync, the player chooses", state.name);
				RevCommit commit = git.fetch(state.branch, head);
				return new Check(Plan.CONFLICT, commit, git.readInfo(commit));
			}
			return new Check(Plan.PLAY, null, git.localInfo(head));
		}

		LOG.info("Check {}: a newer version is online", state.name);
		RevCommit commit = git.fetch(state.branch, head);
		WorldInfo info = git.readInfo(commit);
		Map<String, FileMeta> local = WorldFolder.manifest(world, state.files);
		if (sameContent(local, shas(state.files))) {
			// Downloading would silently undo the player putting a backup back: they choose.
			return new Check(WorldState.putBack(world, state) ? Plan.OLDER : Plan.DOWNLOAD, commit, info);
		}

		Map<String, String> remote = names(git.readTree(commit));
		if (sameContent(local, remote)) {
			state.commit = head.name();
			state.files = local;
			state.synced = System.currentTimeMillis();
			state.save(world);
			return new Check(Plan.PLAY, null, info);
		}
		if (!foreign && !movedElsewhere(state, head, remote)) {
			// Only this computer's own progress is new: it goes up at the next save.
			return new Check(Plan.PLAY, null, info);
		}
		return new Check(Plan.CONFLICT, commit, info);
	}

	/** The world's branch was deleted online after it was uploaded: the player removed it there, so it stops syncing here. */
	private SyncException removed(Path world, WorldState state) throws IOException {
		LOG.info("{} is no longer online: sync turned off here", state.name);
		WorldState.unlink(world);
		return new SyncException(new Message("craftsync.error.world_removed", state.name), SyncException.Next.BACK);
	}

	/** Replaces the world with {@code head}; the world is only touched once every file is on disk. */
	public void download(Path world, RevCommit head) throws Exception {
		download(world, WorldState.of(world), head);
	}

	private void download(Path world, WorldState state, RevCommit head) throws Exception {
		Activity.set(new Message("craftsync.activity.download", state.name));
		try {
			Map<String, ObjectId> remote = git.readTree(head);
			if (!remote.containsKey("level.dat")) {
				throw new SyncException(new Message("craftsync.error.incomplete"), SyncException.Next.BACK);
			}
			state.commit = head.name();
			state.synced = System.currentTimeMillis();
			if (!Files.exists(world)) {
				LOG.info("Download of {}: {} files into a new folder", state.name, remote.size());
				create(world, remote, state);
				return;
			}
			Map<String, FileMeta> local = WorldFolder.manifest(world, state.files);

			List<String> todo = remote.keySet().stream()
				.filter(path -> local.get(path) == null || !local.get(path).sha().equals(remote.get(path).name()))
				.toList();
			List<String> gone = local.keySet().stream().filter(path -> !remote.containsKey(path)).toList();

			// Everything lands in a temp folder first so a failed download never touches the world.
			LOG.info("Download of {}: {} files to write, {} to delete", state.name, todo.size(), gone.size());
			Path tmp = home.resolve("download");
			WorldFolder.deleteTree(tmp);
			for (int i = 0; i < todo.size(); i++) {
				Activity.progress((float) i / todo.size());
				Activity.stopIfCancelled();
				git.copyBlob(remote.get(todo.get(i)), tmp.resolve(todo.get(i)));
			}
			WorldFolder.swapIn(world, tmp, todo, gone);
			WorldFolder.deleteTree(tmp);
			state.files = recorded(world, remote);
			state.save(world);
		} finally {
			Activity.clear();
		}
	}

	/**
	 * Writes a new world folder, with {@code state} when it is synced. It is put together aside and moved in at once: a crash
	 * never leaves half a world that passes for a whole one.
	 */
	private void create(Path world, Map<String, ObjectId> files, @Nullable WorldState state) throws Exception {
		Path tmp = home.resolve("download");
		WorldFolder.deleteTree(tmp);
		// Named like the world: the state written in it names the folder it belongs to.
		Path ready = tmp.resolve(world.getFileName().toString());
		List<String> paths = List.copyOf(files.keySet());
		for (int i = 0; i < paths.size(); i++) {
			Activity.progress((float) i / paths.size());
			Activity.stopIfCancelled();
			git.copyBlob(files.get(paths.get(i)), ready.resolve(paths.get(i)));
		}
		if (state != null) {
			state.files = recorded(ready, files);
			state.save(ready);
		}
		Files.createDirectories(world.getParent());
		try {
			Files.move(ready, world, StandardCopyOption.ATOMIC_MOVE);
		} catch (AtomicMoveNotSupportedException e) {
			// The worlds are on another disk than the game: file by file. The game doesn't list a folder without level.dat,
			// so it goes last: a crash meanwhile leaves nothing that passes for a world.
			Files.createDirectories(world);
			List<String> levelLast = paths.stream()
				.sorted(Comparator.comparing(path -> path.equals("level.dat") || path.equals("level.dat_old")))
				.toList();
			WorldFolder.swapIn(world, ready, levelLast, List.of());
		}
		if (state != null) {
			// Again in its place: what this folder holds is recorded under its own path (see WorldState.putBack).
			state.save(world);
		}
		WorldFolder.deleteTree(tmp);
	}

	private static Map<String, FileMeta> recorded(Path dir, Map<String, ObjectId> files) throws IOException {
		Map<String, FileMeta> out = new TreeMap<>();
		for (Map.Entry<String, ObjectId> e : files.entrySet()) {
			long[] stat = WorldFolder.stat(Files.readAttributes(dir.resolve(e.getKey()), BasicFileAttributes.class));
			out.put(e.getKey(), FileMeta.of(stat, e.getValue().name()));
		}
		return out;
	}

	/** Uploads the closed world as a new commit on top of {@code head}: used to keep the local copy in a conflict. */
	public void uploadClosedWorld(Path world, @Nullable RevCommit head) throws Exception {
		uploadClosedWorld(world, WorldState.of(world), head);
	}

	private void uploadClosedWorld(Path world, WorldState state, @Nullable RevCommit head) throws Exception {
		Session s = new Session(this, world, state, null);
		s.base = head;
		s.last = head;
		s.manifest = Map.of();
		if (!uploadFolder(s)) {
			throw new SyncException(new Message(MOVED), SyncException.Next.BACK);
		}
	}

	/** Writes a version's files into a new folder, without any sync state: used to keep the version not chosen in a conflict. */
	public void extract(RevCommit commit, Path target) throws Exception {
		try {
			create(target, git.readTree(commit), null);
		} finally {
			Activity.progress(-1);
		}
	}

	public void enable(Path world, String name) throws Exception {
		if (WorldState.resumable(world)) {
			// Synced before: pick up the same branch again, the next opening brings both sides together.
			WorldState state = resume(world);
			if (!state.uploaded()) {
				uploadClosedWorld(world, state, null);
			}
			return;
		}
		WorldState state = WorldState.create(name);
		try {
			uploadClosedWorld(world, state, null);
		} catch (Exception e) {
			if (Activity.cancelled() && !state.uploaded() && !landed(world, state)) {
				// Cancelled by the player: the world isn't synced, rather than synced and waiting for the next game.
				Files.deleteIfExists(world.resolve(WorldState.FILE));
			}
			throw e;
		}
	}

	/** Turns sync back on with the branch it had; removed online since, the world goes up again as a new one there. */
	private WorldState resume(Path world) throws Exception {
		WorldState.resume(world);
		WorldState state = WorldState.of(world);
		if (state.uploaded() && git.remoteHead(state.branch) == null) {
			state.commit = null;
			state.pending = null;
			state.files = new TreeMap<>();
			state.save(world);
		}
		return state;
	}

	/** The push of a first upload may have landed just before "Cancel": then the world is synced, not left alone online. */
	private boolean landed(Path world, WorldState state) {
		try {
			ObjectId head = state.pending == null ? null : git.remoteHead(state.branch);
			if (head != null && head.name().equals(state.pending)) {
				state.commit = state.pending;
				state.pending = null;
				state.synced = System.currentTimeMillis();
				state.save(world);
				return true;
			}
		} catch (Exception e) {
			LOG.warn("Could not tell whether the cancelled upload of {} landed", state.name, e);
		}
		return false;
	}

	/** "Upload" for a closed world: puts this computer's version online; false when the repository already has it. */
	public boolean send(Path world) throws Exception {
		WorldState state = WorldState.of(world);
		ObjectId head = git.remoteHead(state.branch);
		boolean foreign = WorldState.foreign(state);
		if (!WorldState.ours(state) || !WorldState.claim(world, state, head)) {
			throw new SyncException(new Message("craftsync.error.other_account"), SyncException.Next.BACK);
		}
		if (head == null && state.uploaded()) {
			throw removed(world, state);
		}
		boolean changed = hasLocalChanges(world);
		if (head != null && head.name().equals(state.commit) && !changed) {
			return false;
		}
		RevCommit base = head == null ? null : git.fetch(state.branch, head);
		if (base != null && (foreign && changed || movedElsewhere(state, head, names(git.readTree(base))))) {
			throw new SyncException(new Message(MOVED), SyncException.Next.BACK);
		}
		uploadClosedWorld(world, state, base);
		return true;
	}

	/**
	 * Sends the worlds whose last upload didn't finish: the game may have closed before it did. Run at startup, so the other
	 * computers get them without waiting for this one to open them again.
	 */
	public void resumeUploads(Path saves) {
		io.execute(() -> {
			if (!storage.connected() || !Files.isDirectory(saves)) {
				return;
			}
			List<Path> worlds;
			try (Stream<Path> dirs = Files.list(saves)) {
				worlds = dirs.filter(Files::isDirectory).toList();
			} catch (IOException e) {
				LOG.warn("Could not list the worlds to finish uploading", e);
				return;
			}
			resuming = true;
			try {
				for (Path world : worlds) {
					if (!resumeUpload(world)) {
						return;
					}
				}
			} finally {
				resuming = false;
			}
		});
	}

	/** False once offline: the other worlds wait for the next start too. */
	private boolean resumeUpload(Path world) {
		WorldState state = WorldState.of(world);
		try {
			if (state == null || !state.uploaded() || state.pending == null && !hasLocalChanges(world)) {
				return true;
			}
			LOG.info("{} has changes that didn't go up before the game closed: sending them", state.name);
			if (send(world)) {
				notify.accept(new Message("craftsync.toast.sent", state.name));
			}
		} catch (Exception e) {
			LOG.warn("Unsent changes of {} left for its next opening", state.name, e);
			if (SyncException.isOffline(e)) {
				return false;
			}
			SyncException known = SyncException.find(e);
			if (known != null) {
				notify.accept(known.text.key().equals(MOVED) ? new Message("craftsync.toast.choose_later", state.name) : known.text);
			}
		}
		return true;
	}

	/** The versions of a world online, newest first: one per play session, and the versions brought back. */
	public List<Version> versions(Path world) throws Exception {
		List<Version> versions = new ArrayList<>();
		for (Storage.Commit commit : storage.history(WorldState.of(world).branch, PRUNE_AT)) {
			String message = commit.message().strip();
			int space = message.indexOf(' ');
			versions.add(new Version(commit.id(), commit.time(), space < 0 ? message : message.substring(space + 1), message.startsWith(RESTORED)));
		}
		return versions;
	}

	/**
	 * Brings an older version back as the latest one, on every computer; the one it replaces stays in the history. This
	 * computer's changes that aren't online yet go up first, so nothing is lost.
	 */
	public void restore(Path world, Version version) throws Exception {
		Check check = check(world);
		Plan plan = check.plan();
		if (plan == Plan.CONFLICT || plan == Plan.OLDER) {
			throw new SyncException(new Message("craftsync.error.restore_first"), SyncException.Next.BACK);
		}
		if (check.info() != null && openElsewhere(check.info())) {
			// That game would go on from the version replaced, and its next save would split the world in two.
			throw new SyncException(new Message("craftsync.error.restore_open", check.info().host()), SyncException.Next.BACK);
		}
		if (plan == Plan.PLAY && hasLocalChanges(world)) {
			send(world);
		}
		WorldState state = WorldState.of(world);
		ObjectId head = git.remoteHead(state.branch);
		if (head == null) {
			throw new SyncException(new Message("craftsync.error.world_gone"), SyncException.Next.BACK);
		}
		// The game that saved it is the one written: another computer must be warned the same way as before.
		byte[] json = storage.readFile(version.id(), WorldInfo.FILE);
		WorldInfo was = json == null ? null : WorldInfo.parse(json);
		WorldInfo info = new WorldInfo(state.name, machine.host(), machine.id(), System.currentTimeMillis(), false,
			was == null ? 0 : was.dataVersion(), was == null ? null : was.mods());
		String restored = storage.restore(state.branch, version.id(), head.name(),
			Json.GSON.toJson(info).getBytes(StandardCharsets.UTF_8), RESTORED + " " + machine.host());
		if (restored == null) {
			throw new SyncException(new Message(MOVED), SyncException.Next.BACK);
		}
		LOG.info("{} brought back to the version of {}", state.name, version.time());
		download(world, state, git.fetch(state.branch, ObjectId.fromString(restored)));
	}

	/** True when the world changed on this computer since it last matched the repository. */
	public boolean hasLocalChanges(Path world) throws IOException {
		WorldState state = WorldState.of(world);
		return !sameContent(WorldFolder.manifest(world, state.files), shas(state.files));
	}

	/** Every world online, most recently played first. */
	public List<RemoteWorld> remoteWorlds() throws Exception {
		// One request per world, a few at a time (GitHub limits concurrent requests); one that fails only leaves that world out,
		// unless they all fail.
		List<Callable<Object>> tasks = git.remoteBranches().stream().<Callable<Object>>map(branch -> () -> {
			try {
				byte[] json = storage.readFile(branch, WorldInfo.FILE);
				WorldInfo info = json == null ? null : WorldInfo.parse(json);
				return info == null ? branch : new RemoteWorld(branch, info);
			} catch (Exception e) {
				return e;
			}
		}).toList();
		List<Object> reads = new ArrayList<>();
		// Virtual threads: a slow GitHub doesn't hold the thread pool the game and the other mods share.
		try (ExecutorService pool = Executors.newFixedThreadPool(8, Thread.ofVirtual().factory())) {
			for (Future<Object> read : pool.invokeAll(tasks)) {
				reads.add(read.get());
			}
		}
		List<RemoteWorld> worlds = new ArrayList<>();
		Exception failed = null;
		for (Object read : reads) {
			if (read instanceof RemoteWorld world) {
				worlds.add(world);
			} else if (read instanceof Exception e) {
				LOG.warn("Could not read a world online", e);
				failed = e;
			}
		}
		if (failed != null && worlds.isEmpty()) {
			throw failed;
		}
		worlds.sort(Comparator.comparingLong((RemoteWorld w) -> w.info().time()).reversed());
		return worlds;
	}

	/** The latest version of a world online, fetched into the local cache. */
	public RevCommit latest(String branch) throws Exception {
		ObjectId head = git.remoteHead(branch);
		if (head == null) {
			throw new SyncException(new Message("craftsync.error.world_gone"), SyncException.Next.BACK);
		}
		return git.fetch(branch, head);
	}

	/** Downloads a world that is only online into {@code world}; it stays synced. */
	public void clone(Path world, RemoteWorld remote) throws Exception {
		RevCommit head = latest(remote.branch());
		download(world, new WorldState(remote.branch(), remote.info().name()), head);
	}

	/** The world was just opened: start a session if it is synced. */
	public void begin(Path world, Game game) {
		WorldState state = WorldState.of(world);
		if (state == null || !storage.connected()) {
			return;
		}
		Session s = new Session(this, world, state, game);
		session = s;
		io.execute(s::start);
	}

	/** The session's world turned out to be synced by another account: nothing goes up when it closes. */
	void drop(Session s) {
		if (session == s) {
			session = null;
		}
	}

	/** Called on the server thread after every save. */
	public void onSave(boolean flush) {
		Session s = session;
		if (s != null) {
			s.onSave(flush);
		}
	}

	/** "Upload now" in the pause menu: forces a full save, whose snapshot goes up right away. */
	public void sendNow() {
		Session s = session;
		if (s != null && !s.busy && !s.broken) {
			s.uploadNow();
		}
	}

	/** Turns sync on for the world being played: the save forced right after uploads all of it. */
	public void enableOpenWorld(Path world, String name, Game game) {
		LOG.info("Sync turned on for {} from the pause menu", name);
		io.execute(() -> {
			try {
				// Already synced means the session just never started (logged in mid-game): nothing to set up.
				if (!WorldState.isSynced(world)) {
					if (WorldState.resumable(world)) {
						resume(world);
					} else {
						WorldState.create(name).save(world);
					}
				}
				begin(world, game);
				// Queued behind the session's own start, so it is ready when the save comes.
				io.execute(this::sendNow);
			} catch (Exception e) {
				LOG.warn("Could not turn sync on", e);
				notify.accept(SyncException.describe(e));
			}
		});
	}

	public Live live() {
		Session s = session;
		if (s == null) {
			return Live.OFF;
		}
		if (s.broken) {
			return Live.PAUSED;
		}
		return s.busy || Activity.current() != null ? Live.BUSY : Live.READY;
	}

	/** State of the world being played, null when it isn't synced. */
	public @Nullable WorldState liveState() {
		Session s = session;
		return s == null ? null : s.state;
	}

	/** The world was closed: its last version goes up. */
	public void end() {
		Session s = session;
		session = null;
		if (s != null) {
			LOG.info("Session end: {}, last upload queued", s.state.name);
			// Until the final upload has read the world, it must not be opened again.
			finishing = true;
			io.execute(() -> {
				try {
					if (!s.started && !s.broken) {
						// Offline since the world opened: one more try, so this game still goes up.
						s.start();
					}
					if (s.started && !s.broken) {
						boolean sent = uploadFolder(s);
						notify.accept(sent ? new Message("craftsync.toast.sent", s.state.name) : new Message("craftsync.toast.conflict_later"));
					}
					if (!closing) {
						git.maybeGc();
					}
				} catch (Exception e) {
					LOG.warn("Final upload failed", e);
					if (!warnIfUnreadable(e)) {
						notify.accept(SyncException.find(e) != null ? SyncException.describe(e) : new Message("craftsync.toast.upload_failed"));
					}
				} finally {
					finishing = false;
				}
			});
		}
		if (closing) {
			// The game is quitting: give the last upload a few seconds while vanilla shows "Saving world".
			awaitUploads();
		}
	}

	/** Called when the game closes: with a world open, the wait happens in {@link #end()} once the server has stopped. */
	public void onClientStopping(boolean worldOpen) {
		closing = true;
		if (!worldOpen) {
			awaitUploads();
		}
	}

	/** For tests: the game never closes its cache. */
	void close() throws Exception {
		io.shutdown();
		io.awaitTermination(10, TimeUnit.SECONDS);
		git.close();
	}

	/** Closing the game never hangs on the network: what doesn't make it in time goes up at the next start ({@link #resumeUploads}). */
	private void awaitUploads() {
		io.shutdown();
		try {
			LOG.info("Game closing: waiting up to 5 s for CraftSync");
			if (!io.awaitTermination(5, TimeUnit.SECONDS)) {
				LOG.info("Still busy, closing anyway: what wasn't sent goes up at the next start");
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	boolean prune(String branch) throws SyncException {
		try {
			return storage.pruneHistory(branch, KEEP, PRUNE_AT);
		} catch (SyncException e) {
			throw e;
		} catch (IOException e) {
			LOG.warn("History cleanup skipped", e);
			return false;
		}
	}

	/** A locked or forbidden file, or a link in the world, blocks every upload of the world, so the player has to know which one. */
	boolean warnIfUnreadable(Exception e) {
		if (e instanceof FileSystemException fs && !(e instanceof NoSuchFileException) && fs.getFile() != null) {
			notify.accept(new Message("craftsync.toast.unreadable", Path.of(fs.getFile()).getFileName().toString()));
			return true;
		}
		if (e instanceof SyncException known) {
			notify.accept(known.text);
			return true;
		}
		return false;
	}

	ObjectId insertInfo(ObjectInserter ins, String name, boolean open, @Nullable Game game) throws IOException {
		Here built = here.get();
		Set<String> mods = new TreeSet<>(built.mods());
		if (game != null) {
			mods.addAll(game.worldgenMods());
		}
		WorldInfo info = new WorldInfo(name, machine.host(), machine.id(), System.currentTimeMillis(), open, built.dataVersion(), List.copyOf(mods));
		return ins.insert(Constants.OBJ_BLOB, Json.GSON.toJson(info).getBytes(StandardCharsets.UTF_8));
	}

	/** A file of the world moved while it was read. */
	private static final class Torn extends IOException {
		Torn() {
			super("A file of the world changed while it was read");
		}
	}

	/** Uploads a closed world from its own folder, read again if something wrote to it meanwhile. */
	private boolean uploadFolder(Session s) throws Exception {
		for (int attempt = 1; ; attempt++) {
			Map<String, long[]> scan = WorldFolder.scan(s.world);
			try {
				return upload(s, scan, WorldFolder.changedSince(scan, s.manifest), s.world, false);
			} catch (Torn e) {
				if (attempt == 3) {
					throw e;
				}
				LOG.info("{} changed while it was read: reading it again", s.state.name);
			}
		}
	}

	/** Builds a commit of the world and pushes it; false when another computer pushed in between, so nothing was overwritten. */
	boolean upload(Session s, Map<String, long[]> scan, Set<String> changed, Path source, boolean open) throws Exception {
		for (Map.Entry<String, long[]> e : scan.entrySet()) {
			if (e.getValue()[0] > MAX_FILE) {
				throw new SyncException(new Message("craftsync.error.file_too_big", e.getKey()), SyncException.Next.BACK);
			}
		}
		if (s.state.pending != null) {
			// An earlier push may have landed with its reply lost: then the repository holds our own snapshot, to push over.
			// Checked before pending is replaced, so a push that then fails offline can't make us forget it.
			ObjectId head = git.remoteHead(s.state.branch);
			if (head != null && head.name().equals(s.state.pending)) {
				// Fetched in case the local cache dropped it since: the next push moved the local branch.
				s.last = git.fetch(s.state.branch, head);
			}
		}
		Activity.set(new Message("craftsync.activity.prepare", s.state.name));
		long start = System.currentTimeMillis();
		try {
			// What the push will send: every file the version it replaces doesn't already have.
			Set<String> online = s.last == null ? Set.of() : Set.copyOf(names(git.readTree(s.last)).values());
			Map<String, Long> fresh = new LinkedHashMap<>();
			List<ObjectId> parts;
			Map<String, FileMeta> manifest = new TreeMap<>();
			Map<String, ObjectId> tree = new TreeMap<>();
			ObjectId commit;
			try (ObjectInserter ins = git.inserter()) {
				int done = 0;
				for (Map.Entry<String, long[]> e : scan.entrySet()) {
					String path = e.getKey();
					FileMeta meta = s.manifest.get(path);
					if (changed.contains(path) || meta == null) {
						Activity.stopIfCancelled();
						Path file = source.resolve(path);
						try (InputStream in = Files.newInputStream(file)) {
							meta = FileMeta.of(e.getValue(), ins.insert(Constants.OBJ_BLOB, Files.size(file), in).name());
						}
						Activity.progress((float) ++done / changed.size());
					}
					if (!online.contains(meta.sha())) {
						fresh.putIfAbsent(meta.sha(), meta.size());
					}
					manifest.put(path, meta);
					tree.put(path, ObjectId.fromString(meta.sha()));
				}
				tree.put(WorldInfo.FILE, insertInfo(ins, s.state.name, open, s.game));
				commit = GitStore.insertCommit(ins, GitStore.writeTree(ins, tree), s.base, (open ? "💾 " : "✔ ") + machine.host());
				parts = parts(ins, fresh);
				ins.flush();
			}
			// Read from the world folder itself: something writing to it meanwhile (a tool, "Optimize world") may have torn a file.
			if (source.equals(s.world) && !WorldFolder.unchanged(source, scan, changed)) {
				throw new Torn();
			}
			Activity.set(new Message("craftsync.activity.upload", s.state.name));
			Activity.progress(-1);
			long bytes = changed.stream().mapToLong(path -> scan.containsKey(path) ? scan.get(path)[0] : 0).sum();
			LOG.info("Upload of {}: {} files ({}), prepared in {} ms", s.state.name, changed.size(), mb(bytes), System.currentTimeMillis() - start);
			String side = "upload/" + s.state.branch;
			if (!parts.isEmpty()) {
				LOG.info("Upload of {} in {} parts", s.state.name, parts.size() + 1);
				// Left over by an interrupted upload: its files are online already, only the branch is replaced.
				ObjectId at = git.remoteHead(side);
				for (ObjectId part : parts) {
					if (!git.push(side, part, at)) {
						throw new IOException("Branch " + side + " moved during the upload");
					}
					at = part;
				}
			}

			s.state.pending = commit.name();
			s.state.save(s.world);
			// Every save of a session replaces the previous one: one commit per session keeps the repository small.
			if (!git.push(s.state.branch, commit, s.last)) {
				LOG.info("Upload of {} refused: the repository has a version from another computer", s.state.name);
				if (!parts.isEmpty()) {
					deleteQuietly(side);
				}
				return false;
			}
			s.last = commit;
			s.manifest = manifest;
			s.state.commit = commit.name();
			s.state.pending = null;
			s.state.files = manifest;
			s.state.synced = System.currentTimeMillis();
			s.state.save(s.world);
			LOG.info("Uploaded {} in {} ms", s.state.name, System.currentTimeMillis() - start);
			if (!parts.isEmpty()) {
				deleteQuietly(side);
			}
			return true;
		} finally {
			Activity.clear();
		}
	}

	/**
	 * Commits on a side branch holding all but the last {@code maxPush} of the new files, each one at most that much more
	 * than the one before it: pushed in turn, each push only sends what the repository lacks, and the version itself
	 * comes last with the rest.
	 */
	private static List<ObjectId> parts(ObjectInserter ins, Map<String, Long> fresh) throws IOException {
		List<ObjectId> parts = new ArrayList<>();
		Map<String, ObjectId> part = new TreeMap<>();
		long size = 0;
		ObjectId parent = null;
		for (Map.Entry<String, Long> blob : fresh.entrySet()) {
			if (size + blob.getValue() > maxPush && !part.isEmpty()) {
				parent = GitStore.insertCommit(ins, GitStore.writeTree(ins, part), parent, "part " + (parts.size() + 1));
				parts.add(parent);
				part.clear();
				size = 0;
			}
			part.put(blob.getKey(), ObjectId.fromString(blob.getKey()));
			size += blob.getValue();
		}
		return parts;
	}

	private void deleteQuietly(String branch) {
		try {
			git.deleteBranch(branch);
		} catch (Exception e) {
			LOG.warn("Could not delete {}: the next big upload of the world replaces it", branch, e);
		}
	}

	private static String mb(long bytes) {
		return String.format(Locale.ROOT, "%.1f MB", bytes / 1e6);
	}
}
