package io.github.vassilidev.craftsync.sync;

import static io.github.vassilidev.craftsync.CraftSync.LOG;
import static io.github.vassilidev.craftsync.sync.WorldFolder.names;
import static io.github.vassilidev.craftsync.sync.WorldFolder.sameContent;
import static io.github.vassilidev.craftsync.sync.WorldFolder.shas;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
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
	private static final int KEEP = 10;
	private static final long OPEN_ELSEWHERE_MS = 15 * 60 * 1000;
	// GitHub refuses a file over 100 MiB and a push over 2 GB: a bigger upload goes in parts of at most maxPush.
	private static final long MAX_FILE = 100L << 20;
	static long maxPush = 1_000_000_000L;

	public enum Plan { PLAY, DOWNLOAD, CONFLICT }

	/** What opening a world needs first; {@code head} is the version online when there is one to download or choose. */
	public record Check(Plan plan, @Nullable RevCommit head, @Nullable WorldInfo info) {}

	public record RemoteWorld(String branch, WorldInfo info) {}

	/** What the pause menu shows for the world being played. */
	public enum Live { OFF, READY, BUSY, PAUSED }

	final Path home;
	final GitStore git;
	final Machine machine;
	final Consumer<Message> notify;
	private final Storage storage;
	final ExecutorService io = Executors.newSingleThreadExecutor(r -> {
		Thread thread = new Thread(r, "CraftSync");
		thread.setDaemon(true);
		return thread;
	});

	private volatile @Nullable Session session;
	private volatile boolean closing;
	private volatile boolean finishing;

	/** {@code home} holds the local cache; {@code notify} shows a message to the player from any thread. */
	public Sync(Path home, Storage storage, Consumer<Message> notify) {
		this.home = home;
		this.storage = storage;
		this.notify = notify;
		this.git = new GitStore(home, storage);
		this.machine = new Machine(home);
		WorldState.account = storage::accountId;
		WorldState.known = home.resolve("known-worlds");
	}

	/** Runs a task on the sync thread, after every task queued before it. */
	public void execute(Runnable task) {
		io.execute(task);
	}

	/** True until the last upload of a world that was just closed has read its files: it must not be opened meanwhile. */
	public boolean finishing() {
		return finishing;
	}

	public String host() {
		return machine.host();
	}

	/** The game is still open on another computer, according to the last version it uploaded. */
	public boolean openElsewhere(WorldInfo info) {
		return info.open() && !info.pc().equals(machine.id()) && System.currentTimeMillis() - info.time() < OPEN_ELSEWHERE_MS;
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
		if (!WorldState.ours(state) || !WorldState.claim(world, state, head)) {
			// Not PLAY: the world just stopped being synced here, and every caller expects a synced one. Opening it plays it anyway.
			throw new SyncException(new Message("craftsync.error.other_account"), SyncException.Next.BACK);
		}
		if (head == null || head.name().equals(state.commit)) {
			return new Check(Plan.PLAY, null, null);
		}

		LOG.info("Check {}: a newer version is online", state.name);
		RevCommit commit = git.fetch(state.branch, head);
		WorldInfo info = git.readInfo(commit);
		Map<String, FileMeta> local = WorldFolder.manifest(world, state.files);
		if (sameContent(local, shas(state.files))) {
			return new Check(Plan.DOWNLOAD, commit, info);
		}

		Map<String, String> remote = names(git.readTree(commit));
		if (sameContent(local, remote)) {
			state.commit = head.name();
			state.files = local;
			state.synced = System.currentTimeMillis();
			state.save(world);
			return new Check(Plan.PLAY, null, info);
		}
		if (!movedElsewhere(state, head, remote)) {
			// Only this computer's own progress is new: it goes up at the next save.
			return new Check(Plan.PLAY, null, info);
		}
		return new Check(Plan.CONFLICT, commit, info);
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
			Files.createDirectories(world);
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
				git.copyBlob(remote.get(todo.get(i)), tmp.resolve(todo.get(i)));
			}
			WorldFolder.swapIn(world, tmp, todo, gone);
			WorldFolder.deleteTree(tmp);

			Map<String, FileMeta> files = new TreeMap<>();
			for (Map.Entry<String, ObjectId> e : remote.entrySet()) {
				BasicFileAttributes attrs = Files.readAttributes(world.resolve(e.getKey()), BasicFileAttributes.class);
				files.put(e.getKey(), new FileMeta(attrs.size(), attrs.lastModifiedTime().toMillis(), e.getValue().name()));
			}
			state.files = files;
			state.commit = head.name();
			state.synced = System.currentTimeMillis();
			state.save(world);
		} finally {
			Activity.clear();
		}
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
		Map<String, long[]> scan = WorldFolder.scan(world);
		if (!upload(s, scan, scan.keySet(), world, false)) {
			throw new SyncException(new Message("craftsync.error.moved"), SyncException.Next.BACK);
		}
	}

	/** Writes a version's files into a new folder, without any sync state: used to keep the version not chosen in a conflict. */
	public void extract(RevCommit commit, Path target) throws Exception {
		for (Map.Entry<String, ObjectId> e : git.readTree(commit).entrySet()) {
			git.copyBlob(e.getValue(), target.resolve(e.getKey()));
		}
	}

	public void enable(Path world, String name) throws Exception {
		if (WorldState.resumable(world)) {
			// Synced before: pick up the same branch again, the next opening brings both sides together.
			WorldState.resume(world);
			return;
		}
		uploadClosedWorld(world, WorldState.create(name), null);
	}

	/** "Upload" for a closed world: puts this computer's version online; false when the repository already has it. */
	public boolean send(Path world) throws Exception {
		WorldState state = WorldState.of(world);
		ObjectId head = git.remoteHead(state.branch);
		if (!WorldState.ours(state) || !WorldState.claim(world, state, head)) {
			throw new SyncException(new Message("craftsync.error.other_account"), SyncException.Next.BACK);
		}
		if (head != null && head.name().equals(state.commit) && !hasLocalChanges(world)) {
			return false;
		}
		RevCommit base = head == null ? null : git.fetch(state.branch, head);
		if (base != null && movedElsewhere(state, head, names(git.readTree(base)))) {
			throw new SyncException(new Message("craftsync.error.moved"), SyncException.Next.BACK);
		}
		uploadClosedWorld(world, state, base);
		return true;
	}

	/** True when the world changed on this computer since it last matched the repository. */
	public boolean hasLocalChanges(Path world) throws IOException {
		WorldState state = WorldState.of(world);
		return !sameContent(WorldFolder.manifest(world, state.files), shas(state.files));
	}

	/** Every world online, most recently played first. */
	public List<RemoteWorld> remoteWorlds() throws Exception {
		List<RemoteWorld> worlds = new ArrayList<>();
		for (String branch : git.remoteBranches()) {
			byte[] json = storage.readFile(branch, WorldInfo.FILE);
			WorldInfo info = json == null ? null : WorldInfo.parse(json);
			if (info != null) {
				worlds.add(new RemoteWorld(branch, info));
			}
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
						WorldState.resume(world);
					} else {
						WorldState.create(name).save(world);
					}
				}
				begin(world, game);
				// Queued behind the session's own start, so it is ready when the save comes.
				io.execute(this::sendNow);
			} catch (IOException e) {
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
					if (!s.broken) {
						Map<String, long[]> scan = WorldFolder.scan(s.world);
						boolean sent = upload(s, scan, WorldFolder.changedSince(scan, s.manifest), s.world, false);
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

	/** Closing the game never hangs on the network: what doesn't make it in time goes up at the next save of that world. */
	private void awaitUploads() {
		io.shutdown();
		try {
			LOG.info("Game closing: waiting up to 5 s for CraftSync");
			if (!io.awaitTermination(5, TimeUnit.SECONDS)) {
				LOG.info("Still busy, closing anyway: what wasn't sent goes up at the next save of the world");
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	boolean prune(String branch) throws SyncException {
		try {
			return storage.pruneHistory(branch, KEEP);
		} catch (SyncException e) {
			throw e;
		} catch (IOException e) {
			LOG.warn("History cleanup skipped", e);
			return false;
		}
	}

	/** A locked or forbidden file blocks every upload of the world, so the player has to know which one. */
	boolean warnIfUnreadable(Exception e) {
		if (e instanceof FileSystemException fs && !(e instanceof NoSuchFileException) && fs.getFile() != null) {
			notify.accept(new Message("craftsync.toast.unreadable", Path.of(fs.getFile()).getFileName().toString()));
			return true;
		}
		return false;
	}

	ObjectId insertInfo(ObjectInserter ins, String name, boolean open) throws IOException {
		WorldInfo info = new WorldInfo(name, machine.host(), machine.id(), System.currentTimeMillis(), open);
		return ins.insert(Constants.OBJ_BLOB, Json.GSON.toJson(info).getBytes(StandardCharsets.UTF_8));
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
						Path file = source.resolve(path);
						try (InputStream in = Files.newInputStream(file)) {
							meta = new FileMeta(e.getValue()[0], e.getValue()[1], ins.insert(Constants.OBJ_BLOB, Files.size(file), in).name());
						}
						Activity.progress((float) ++done / changed.size());
					}
					if (!online.contains(meta.sha())) {
						fresh.putIfAbsent(meta.sha(), meta.size());
					}
					manifest.put(path, meta);
					tree.put(path, ObjectId.fromString(meta.sha()));
				}
				tree.put(WorldInfo.FILE, insertInfo(ins, s.state.name, open));
				commit = GitStore.insertCommit(ins, GitStore.writeTree(ins, tree), s.base, (open ? "💾 " : "✔ ") + machine.host());
				parts = parts(ins, fresh);
				ins.flush();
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
