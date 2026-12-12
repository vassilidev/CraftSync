package io.github.vassilidev.craftsync.client;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystemException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.text.Normalizer;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.errors.TransportException;
import org.eclipse.jgit.dircache.DirCache;
import org.eclipse.jgit.dircache.DirCacheBuilder;
import org.eclipse.jgit.dircache.DirCacheEntry;
import org.eclipse.jgit.lib.CommitBuilder;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectInserter;
import org.eclipse.jgit.lib.ObjectReader;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.internal.JGitText;
import org.eclipse.jgit.lib.ProgressMonitor;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.lib.StoredConfig;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.eclipse.jgit.transport.PushResult;
import org.eclipse.jgit.transport.RefLeaseSpec;
import org.eclipse.jgit.transport.RefSpec;
import org.eclipse.jgit.transport.RemoteRefUpdate;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

final class WorldSync {
	static final String STATE = "craftsync.local.json";
	private static final String PAUSED = STATE + ".off";
	private static final String ASIDE = STATE + ".aside";
	private static final String JOURNAL = STATE + ".journal";
	static final String INFO = "craftsync.json";
	static final String BRANCH_PREFIX = "worlds/";

	private static final int KEEP = 10;
	private static final long OPEN_ELSEWHERE_MS = 15 * 60 * 1000;
	private static final long MIN_SNAPSHOT_GAP_MS = 60 * 1000;
	private static final long GC_EVERY_MS = 24 * 60 * 60 * 1000;
	// Seconds without any network progress before giving up; without it a stalled connection hangs forever.
	private static final int TIMEOUT_S = 60;
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
	private static final Path HOME = FabricLoader.getInstance().getGameDir().resolve("craftsync");

	static final ExecutorService IO = Executors.newSingleThreadExecutor(r -> {
		Thread thread = new Thread(r, "CraftSync");
		thread.setDaemon(true);
		return thread;
	});

	static volatile @Nullable Component activity;
	static volatile float progress = -1;
	private static final Logger LOG = CraftSyncClient.LOGGER;

	record FileMeta(long size, long mtime, String sha) {}

	static final class State {
		String branch;
		String name;
		@Nullable String commit;
		// Commit being pushed: if GitHub took it but the reply got lost, this still proves it came from here.
		@Nullable String pending;
		// Last time this computer and GitHub had the same version, shown as "synced 5 min ago".
		long synced;
		// Folder the state was written in: a copy of the folder made outside the game must not push to the same branch.
		@Nullable String folder;
		Map<String, FileMeta> files = new TreeMap<>();
	}

	record Info(String name, String host, String pc, long time, boolean open) {
		boolean openElsewhere() {
			return open && !pc.equals(pcId()) && System.currentTimeMillis() - time < OPEN_ELSEWHERE_MS;
		}
	}

	enum Plan { PLAY, DOWNLOAD, CONFLICT }

	record Check(Plan plan, @Nullable RevCommit head, @Nullable Info info) {}

	record RemoteWorld(String branch, Info info) {}

	/** What the pause menu shows for the world being played. */
	enum Live { OFF, READY, BUSY, PAUSED }

	private static final class Session {
		final Path world;
		final State state;
		@Nullable RevCommit base;
		@Nullable ObjectId last;
		Map<String, FileMeta> manifest;
		volatile boolean busy = true;
		volatile boolean broken;
		// Set by "Upload now": the result of the next upload is shown to the player.
		volatile boolean announce;
		boolean warnedUnreadable;
		long lastSnapshot;

		Session(Path world, State state) {
			this.world = world;
			this.state = state;
			this.manifest = state.files;
		}
	}

	private static volatile @Nullable Session session;
	private static volatile boolean closing;
	static volatile boolean finishing;
	private static @Nullable Repository repo;
	private static @Nullable String pcId;
	private static @Nullable String host;

	private WorldSync() {}

	static boolean isSynced(Path world) {
		return state(world) != null;
	}

	/** Null when the world isn't synced, including a folder copied by hand: its state still names the original folder. */
	static @Nullable State state(Path world) {
		State state = read(world.resolve(STATE));
		boolean copied = state != null && state.folder != null && !state.folder.equals(world.getFileName().toString());
		return copied ? null : state;
	}

	/** Branch of a world that is synced or was synced before, so it never shows up as a world to download. */
	static @Nullable String knownBranch(Path world) {
		State state = isSynced(world) ? state(world) : read(world.resolve(PAUSED));
		return state == null ? null : state.branch;
	}

	private static @Nullable State read(Path file) {
		try {
			return Files.exists(file) ? GSON.fromJson(Files.readString(file), State.class) : null;
		} catch (IOException | RuntimeException e) {
			CraftSyncClient.LOGGER.warn("Unreadable sync state {}", file, e);
			return null;
		}
	}

	private static void save(Path world, State state) throws IOException {
		state.folder = world.getFileName().toString();
		Path tmp = world.resolve(STATE + ".tmp");
		Files.writeString(tmp, GSON.toJson(state));
		Files.move(tmp, world.resolve(STATE), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
	}

	/** Stops syncing but keeps the state aside, so turning sync back on continues the same branch. */
	static void unlink(Path world) throws IOException {
		Files.move(world.resolve(STATE), world.resolve(PAUSED), StandardCopyOption.REPLACE_EXISTING);
	}

	static boolean excluded(String path) {
		String name = path.substring(path.lastIndexOf('/') + 1);
		return path.equals("session.lock")
			|| path.equals(INFO)
			|| path.startsWith(STATE)
			|| name.startsWith("DistantHorizons")
			|| name.equals(".DS_Store");
	}

	static Map<String, long[]> scan(Path world) throws IOException {
		recover(world);
		Map<String, long[]> files = new TreeMap<>();
		Files.walkFileTree(world, new SimpleFileVisitor<>() {
			@Override
			public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
				String path = world.relativize(file).toString().replace('\\', '/');
				if (attrs.isRegularFile() && !excluded(path)) {
					files.put(path, new long[]{attrs.size(), attrs.lastModifiedTime().toMillis()});
				}
				return FileVisitResult.CONTINUE;
			}

			@Override
			public FileVisitResult visitFileFailed(Path file, IOException e) throws IOException {
				// A file that vanished mid-scan is fine; one we can't read must not be mistaken for a deletion.
				if (e instanceof NoSuchFileException) {
					return FileVisitResult.CONTINUE;
				}
				throw e;
			}
		});
		return files;
	}

	private static Set<String> changedSince(Map<String, long[]> scan, Map<String, FileMeta> previous) {
		Set<String> changed = new HashSet<>();
		scan.forEach((path, stat) -> {
			FileMeta old = previous.get(path);
			if (old == null || old.size() != stat[0] || old.mtime() != stat[1]) {
				changed.add(path);
			}
		});
		return changed;
	}

	static Map<String, FileMeta> manifest(Path world, Map<String, FileMeta> previous) throws IOException {
		Map<String, long[]> scan = scan(world);
		Set<String> changed = changedSince(scan, previous);
		Map<String, FileMeta> manifest = new TreeMap<>();
		ObjectInserter.Formatter formatter = new ObjectInserter.Formatter();
		for (Map.Entry<String, long[]> e : scan.entrySet()) {
			String path = e.getKey();
			if (changed.contains(path)) {
				try (InputStream in = Files.newInputStream(world.resolve(path))) {
					String sha = formatter.idFor(Constants.OBJ_BLOB, e.getValue()[0], in).name();
					manifest.put(path, new FileMeta(e.getValue()[0], e.getValue()[1], sha));
				}
			} else {
				manifest.put(path, previous.get(path));
			}
		}
		return manifest;
	}

	private static boolean sameContent(Map<String, FileMeta> local, Map<String, String> other) {
		if (local.size() != other.size()) {
			return false;
		}
		for (Map.Entry<String, FileMeta> e : local.entrySet()) {
			if (!e.getValue().sha().equals(other.get(e.getKey()))) {
				return false;
			}
		}
		return true;
	}

	private static Map<String, String> shas(Map<String, FileMeta> files) {
		Map<String, String> out = new TreeMap<>();
		files.forEach((path, meta) -> out.put(path, meta.sha()));
		return out;
	}

	private static Map<String, String> names(Map<String, ObjectId> files) {
		Map<String, String> out = new TreeMap<>();
		files.forEach((path, id) -> out.put(path, id.name()));
		return out;
	}

	/** True when the remote holds something this computer never had: uploading over it would erase another computer's game. */
	private static boolean movedElsewhere(State state, ObjectId head, Map<String, String> remote) {
		// Contents are compared too: pruning the history rewrites commit ids without changing any file.
		return !head.name().equals(state.commit)
			&& !head.name().equals(state.pending)
			&& !sameContent(state.files, remote);
	}

	static Check check(Path world) throws Exception {
		State state = state(world);
		ObjectId head = remoteHead(state.branch);
		if (head == null || head.name().equals(state.commit)) {
			return new Check(Plan.PLAY, null, null);
		}

		LOG.info("Check {}: GitHub has a newer version", state.name);
		RevCommit commit = fetch(state.branch, head);
		Info info = readInfo(commit);
		Map<String, FileMeta> local = manifest(world, state.files);
		if (sameContent(local, shas(state.files))) {
			return new Check(Plan.DOWNLOAD, commit, info);
		}

		Map<String, String> remote = names(readTree(commit));
		if (sameContent(local, remote)) {
			state.commit = head.name();
			state.files = local;
			state.synced = System.currentTimeMillis();
			save(world, state);
			return new Check(Plan.PLAY, null, info);
		}
		if (!movedElsewhere(state, head, remote)) {
			// Only this computer's own progress is new: it goes up at the next save.
			return new Check(Plan.PLAY, null, info);
		}
		return new Check(Plan.CONFLICT, commit, info);
	}

	static void download(Path world, State state, RevCommit head) throws Exception {
		activity = Component.translatable("craftsync.activity.download", state.name);
		try {
			downloadFiles(world, state, head);
		} finally {
			activity = null;
			progress = -1;
		}
	}

	private static void downloadFiles(Path world, State state, RevCommit head) throws Exception {
		Map<String, ObjectId> remote = readTree(head);
		if (!remote.containsKey("level.dat")) {
			throw new SyncException(Component.translatable("craftsync.error.incomplete"), SyncException.Next.BACK);
		}
		Files.createDirectories(world);
		Map<String, FileMeta> local = manifest(world, state.files);

		List<String> todo = remote.keySet().stream()
			.filter(path -> local.get(path) == null || !local.get(path).sha().equals(remote.get(path).name()))
			.toList();
		List<String> gone = local.keySet().stream().filter(path -> !remote.containsKey(path)).toList();

		// Everything lands in a temp folder first so a failed download never touches the world.
		LOG.info("Download of {}: {} files to write, {} to delete", state.name, todo.size(), gone.size());
		Path tmp = HOME.resolve("download");
		deleteTree(tmp);
		Repository repo = repo();
		for (int i = 0; i < todo.size(); i++) {
			progress = (float) i / todo.size();
			Path out = tmp.resolve(todo.get(i));
			Files.createDirectories(out.getParent());
			try (OutputStream os = Files.newOutputStream(out)) {
				repo.open(remote.get(todo.get(i)), Constants.OBJ_BLOB).copyTo(os);
			}
		}
		swapIn(world, tmp, todo, gone);
		deleteTree(tmp);

		Map<String, FileMeta> files = new TreeMap<>();
		for (Map.Entry<String, ObjectId> e : remote.entrySet()) {
			BasicFileAttributes attrs = Files.readAttributes(world.resolve(e.getKey()), BasicFileAttributes.class);
			files.put(e.getKey(), new FileMeta(attrs.size(), attrs.lastModifiedTime().toMillis(), e.getValue().name()));
		}
		state.files = files;
		state.commit = head.name();
		state.synced = System.currentTimeMillis();
		save(world, state);
	}

	/**
	 * Moves downloaded files into the world. Replaced files wait in a folder inside the world and a journal lists the files
	 * that didn't exist before, so a failure, or even a crash, can always put the world back exactly as it was.
	 */
	private static void swapIn(Path world, Path downloaded, List<String> todo, List<String> gone) throws IOException {
		recover(world);
		Path aside = world.resolve(ASIDE);
		Files.write(world.resolve(JOURNAL), todo.stream().filter(path -> !Files.exists(world.resolve(path))).toList());
		try {
			for (String path : Stream.concat(todo.stream(), gone.stream()).toList()) {
				Path current = world.resolve(path);
				if (Files.exists(current)) {
					Path keep = aside.resolve(path);
					Files.createDirectories(keep.getParent());
					Files.move(current, keep);
				}
			}
			for (String path : todo) {
				Path target = world.resolve(path);
				Files.createDirectories(target.getParent());
				Files.move(downloaded.resolve(path), target);
			}
		} catch (IOException e) {
			recover(world);
			throw e;
		}
		// Deleting the journal is the commit point: from here on the new version is the world.
		Files.delete(world.resolve(JOURNAL));
		deleteTree(aside);
	}

	/** Undoes an interrupted {@link #swapIn}: new files go away, the files set aside come back. */
	static void recover(Path world) throws IOException {
		Path journal = world.resolve(JOURNAL);
		Path aside = world.resolve(ASIDE);
		if (!Files.exists(journal)) {
			deleteTree(aside);
			return;
		}
		CraftSyncClient.LOGGER.warn("Restoring {} after an interrupted download", world);
		for (String created : Files.readAllLines(journal)) {
			Files.deleteIfExists(world.resolve(created));
		}
		if (Files.exists(aside)) {
			try (Stream<Path> files = Files.walk(aside)) {
				for (Path file : files.filter(Files::isRegularFile).toList()) {
					Path target = world.resolve(aside.relativize(file).toString());
					Files.createDirectories(target.getParent());
					Files.move(file, target, StandardCopyOption.REPLACE_EXISTING);
				}
			}
		}
		Files.delete(journal);
		deleteTree(aside);
	}

	/** Uploads the closed world as a new commit on top of {@code head}: used to enable sync and to keep the local copy in a conflict. */
	static void uploadClosedWorld(Path world, State state, @Nullable RevCommit head) throws Exception {
		Session s = new Session(world, state);
		s.base = head;
		s.last = head;
		s.manifest = Map.of();
		Map<String, long[]> scan = scan(world);
		if (!push(s, scan, scan.keySet(), world, false)) {
			throw new SyncException(Component.translatable("craftsync.error.moved"), SyncException.Next.BACK);
		}
	}

	/** Writes a commit's files into a new folder, without any sync state: used to keep the version not chosen in a conflict. */
	static void extract(RevCommit commit, Path target) throws Exception {
		Repository repo = repo();
		for (Map.Entry<String, ObjectId> e : readTree(commit).entrySet()) {
			Path out = target.resolve(e.getKey());
			Files.createDirectories(out.getParent());
			try (OutputStream os = Files.newOutputStream(out)) {
				repo.open(e.getValue(), Constants.OBJ_BLOB).copyTo(os);
			}
		}
	}

	static void enable(Path world, String name) throws Exception {
		if (resumable(world)) {
			// Synced before: pick up the same branch again, the next opening brings both sides together.
			Files.move(world.resolve(PAUSED), world.resolve(STATE));
			return;
		}
		uploadClosedWorld(world, newState(name), null);
	}

	/** Sync was stopped on this very folder, not on the original of a folder copied by hand. */
	private static boolean resumable(Path world) {
		State paused = read(world.resolve(PAUSED));
		return paused != null && (paused.folder == null || paused.folder.equals(world.getFileName().toString()));
	}

	private static State newState(String name) {
		State state = new State();
		state.name = name;
		state.branch = BRANCH_PREFIX + slug(name) + "-" + UUID.randomUUID().toString().substring(0, 6);
		return state;
	}

	/** "Upload" for a closed world: puts this computer's version on GitHub; false when GitHub already has it. */
	static boolean send(Path world) throws Exception {
		State state = state(world);
		ObjectId head = remoteHead(state.branch);
		if (head != null && head.name().equals(state.commit) && !hasLocalChanges(world)) {
			return false;
		}
		RevCommit base = head == null ? null : fetch(state.branch, head);
		if (base != null && movedElsewhere(state, head, names(readTree(base)))) {
			throw new SyncException(Component.translatable("craftsync.error.moved"), SyncException.Next.BACK);
		}
		uploadClosedWorld(world, state, base);
		return true;
	}

	/** True when the world changed on this computer since it last matched GitHub. */
	static boolean hasLocalChanges(Path world) throws IOException {
		State state = state(world);
		return !sameContent(manifest(world, state.files), shas(state.files));
	}

	/** Every world on GitHub, most recently played first. */
	static List<RemoteWorld> remoteWorlds() throws Exception {
		List<RemoteWorld> worlds = new ArrayList<>();
		for (String branch : remoteBranches()) {
			byte[] json = Account.readFile(branch, INFO);
			if (json != null) {
				worlds.add(new RemoteWorld(branch, GSON.fromJson(new String(json, StandardCharsets.UTF_8), Info.class)));
			}
		}
		worlds.sort(Comparator.comparingLong((RemoteWorld w) -> w.info().time()).reversed());
		return worlds;
	}

	/** The latest version of a world on GitHub, fetched into the local cache. */
	static RevCommit latest(String branch) throws Exception {
		ObjectId head = remoteHead(branch);
		if (head == null) {
			throw new SyncException(Component.translatable("craftsync.error.world_gone"), SyncException.Next.BACK);
		}
		return fetch(branch, head);
	}

	static void clone(Path world, RemoteWorld remote) throws Exception {
		RevCommit head = latest(remote.branch());
		State state = new State();
		state.branch = remote.branch();
		state.name = remote.info().name();
		download(world, state, head);
	}

	/** Turns sync on for the world being played: the save forced right after uploads all of it. */
	static void enableOpenWorld(MinecraftServer server, Path world, String name) {
		LOG.info("Sync turned on for {} from the pause menu", name);
		IO.execute(() -> {
			try {
				if (isSynced(world)) {
					// Already synced, the session just never started (logged in mid-game): nothing to set up.
				} else if (resumable(world)) {
					Files.move(world.resolve(PAUSED), world.resolve(STATE));
				} else {
					save(world, newState(name));
				}
				begin(world);
				// Queued behind begin's own work, so the session is ready when the save comes.
				IO.execute(() -> sendNow(server));
			} catch (IOException e) {
				CraftSyncClient.LOGGER.warn("Could not turn sync on", e);
				CraftSyncClient.toast(SyncFlows.describe(e));
			}
		});
	}

	/** "Upload now" in the pause menu: forces a full save, whose snapshot goes up right away. */
	static void sendNow(MinecraftServer server) {
		Session s = session;
		if (s == null || s.busy || s.broken) {
			return;
		}
		LOG.info("Upload of {} requested from the pause menu", s.state.name);
		s.lastSnapshot = 0;
		s.announce = true;
		server.execute(() -> server.saveEverything(false, true, true));
	}

	static Live live() {
		Session s = session;
		if (s == null) {
			return Live.OFF;
		}
		if (s.broken) {
			return Live.PAUSED;
		}
		return s.busy || activity != null ? Live.BUSY : Live.READY;
	}

	static @Nullable State liveState() {
		Session s = session;
		return s == null ? null : s.state;
	}

	static void begin(Path world) {
		State state = state(world);
		if (state == null || !Account.connected()) {
			return;
		}
		Session s = new Session(world, state);
		session = s;
		IO.execute(() -> {
			try {
				LOG.info("Session start: {} ({})", state.name, state.branch);
				ObjectId head = remoteHead(state.branch);
				if (head == null) {
					// The branch is gone from GitHub (deleted, or another account): the first save sends the whole world.
					s.manifest = Map.of();
					LOG.info("{} is not on GitHub yet: the first save uploads all of it", state.name);
					return;
				}
				s.base = fetch(state.branch, head);
				Info info = readInfo(s.base);
				// Pruning rewrites the branch, so only do it while no other computer is in this world and could push.
				if ((info == null || !info.openElsewhere()) && prune(state.branch)) {
					head = remoteHead(state.branch);
					s.base = fetch(state.branch, head);
				}
				Map<String, ObjectId> files = readTree(s.base);
				if (movedElsewhere(state, head, names(files))) {
					// The world was opened without the latest version (offline, or "play anyway"): never upload over it.
					LOG.info("{} changed on another computer since this one last saw it: uploads paused", state.name);
					s.broken = true;
					CraftSyncClient.toast("craftsync.toast.conflict_later");
					return;
				}
				boolean recorded = sameContent(state.files, names(files));
				ObjectId commit;
				try (ObjectInserter ins = repo().newObjectInserter()) {
					files.put(INFO, insertInfo(ins, state.name, true));
					commit = insertCommit(ins, writeTree(ins, files), s.base, "▶ " + host());
					ins.flush();
				}
				state.pending = commit.name();
				save(world, state);
				if (pushRef(state.branch, commit, head)) {
					s.last = commit;
					// The head was our own unconfirmed push: keep it marked as ours until a real snapshot is recorded.
					if (recorded) {
						state.commit = commit.name();
						state.pending = null;
					}
					save(world, state);
					LOG.info("Session ready: {}", state.name);
				} else {
					LOG.info("{} was pushed from another computer meanwhile: uploads paused", state.name);
					s.broken = true;
					CraftSyncClient.toast("craftsync.toast.conflict_later");
				}
			} catch (Exception e) {
				s.broken = true;
				CraftSyncClient.LOGGER.warn("Could not start sync session, playing offline", e);
				CraftSyncClient.toast(SyncFlows.isOffline(e) ? Component.translatable("craftsync.toast.offline") : SyncFlows.describe(e));
			} finally {
				s.busy = false;
			}
		});
	}

	private static boolean prune(String branch) throws SyncException {
		try {
			return Account.pruneHistory(branch, KEEP);
		} catch (SyncException e) {
			throw e;
		} catch (IOException e) {
			CraftSyncClient.LOGGER.warn("History cleanup skipped", e);
			return false;
		}
	}

	/** Called on the server thread after every save; vanilla autosaves don't flush chunk IO, so we force one. */
	static void onSave(MinecraftServer server, boolean flush) {
		Session s = session;
		if (s == null || s.busy || s.broken || !server.isRunning() || System.currentTimeMillis() - s.lastSnapshot < MIN_SNAPSHOT_GAP_MS) {
			return;
		}
		if (!flush) {
			// Costs a short hitch every autosave, which is acceptable in singleplayer.
			server.saveEverything(true, true, false);
			return;
		}

		s.busy = true;
		s.lastSnapshot = System.currentTimeMillis();
		try {
			// Copy what changed while the server thread is blocked: the game itself can't write to the world during the copy.
			Map<String, long[]> scan = scan(s.world);
			Set<String> changed = changedSince(scan, s.manifest);
			LOG.info("Save of {}: {} files changed since the session began", s.state.name, changed.size());
			if (changed.isEmpty() && s.last != null) {
				s.busy = false;
				if (s.announce) {
					s.announce = false;
					CraftSyncClient.toast("craftsync.toast.up_to_date", s.state.name);
				}
				return;
			}
			Path stage = HOME.resolve("staging");
			deleteTree(stage);
			for (String path : changed) {
				Path target = stage.resolve(path);
				Files.createDirectories(target.getParent());
				Files.copy(s.world.resolve(path), target, StandardCopyOption.COPY_ATTRIBUTES);
			}
			// Some region files (points of interest) are still written by a background worker after the save returns.
			// If one moved while we copied, the copy may be torn: skip this snapshot and take the next one.
			if (!unchanged(s.world, scan, changed)) {
				LOG.info("A file of {} was still being written: snapshot skipped", s.state.name);
				s.busy = false;
				s.lastSnapshot = 0;
				if (s.announce) {
					// A region file was still being written: try again in a moment instead of dropping the request.
					server.execute(() -> server.saveEverything(false, true, true));
				}
				return;
			}
			IO.execute(() -> {
				boolean announce = s.announce;
				s.announce = false;
				try {
					if (!push(s, scan, changed, stage, true)) {
						s.broken = true;
						CraftSyncClient.toast("craftsync.toast.conflict_later");
					} else if (announce) {
						CraftSyncClient.toast("craftsync.toast.sent", s.state.name);
					}
				} catch (Exception e) {
					CraftSyncClient.LOGGER.warn("Autosave upload failed, will retry at next save", e);
					if (announce) {
						CraftSyncClient.toast(SyncFlows.describe(e));
					}
				} finally {
					s.busy = false;
				}
			});
		} catch (IOException e) {
			s.busy = false;
			s.announce = false;
			CraftSyncClient.LOGGER.warn("Could not snapshot world", e);
			if (!s.warnedUnreadable && warnIfUnreadable(e)) {
				s.warnedUnreadable = true;
			}
		}
	}

	/** A locked or forbidden file blocks every upload of the world, so the player has to know which one. */
	private static boolean warnIfUnreadable(Exception e) {
		if (e instanceof FileSystemException fs && !(e instanceof NoSuchFileException) && fs.getFile() != null) {
			CraftSyncClient.toast("craftsync.toast.unreadable", Path.of(fs.getFile()).getFileName().toString());
			return true;
		}
		return false;
	}

	private static boolean unchanged(Path world, Map<String, long[]> scan, Set<String> paths) throws IOException {
		for (String path : paths) {
			BasicFileAttributes attrs = Files.readAttributes(world.resolve(path), BasicFileAttributes.class);
			long[] before = scan.get(path);
			if (attrs.size() != before[0] || attrs.lastModifiedTime().toMillis() != before[1]) {
				return false;
			}
		}
		return true;
	}

	static void end() {
		Session s = session;
		session = null;
		if (s != null) {
			LOG.info("Session end: {}, last upload queued", s.state.name);
			// Until the final upload has read the world, it must not be opened again.
			finishing = true;
			IO.execute(() -> {
				try {
					if (!s.broken) {
						Map<String, long[]> scan = scan(s.world);
						if (push(s, scan, changedSince(scan, s.manifest), s.world, false)) {
							CraftSyncClient.toast("craftsync.toast.sent", s.state.name);
						} else {
							CraftSyncClient.toast("craftsync.toast.conflict_later");
						}
					}
					if (!closing) {
						maybeGc();
					}
				} catch (Exception e) {
					CraftSyncClient.LOGGER.warn("Final upload failed", e);
					if (!warnIfUnreadable(e)) {
						CraftSyncClient.toast("craftsync.toast.upload_failed");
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

	/** Builds a commit of the world and pushes it; false when another computer pushed in between, so nothing was overwritten. */
	private static boolean push(Session s, Map<String, long[]> scan, Set<String> changed, Path source, boolean open) throws Exception {
		activity = Component.translatable("craftsync.activity.prepare", s.state.name);
		long start = System.currentTimeMillis();
		try {
			Map<String, FileMeta> manifest = new TreeMap<>();
			Map<String, ObjectId> tree = new TreeMap<>();
			ObjectId commit;
			try (ObjectInserter ins = repo().newObjectInserter()) {
				int done = 0;
				for (Map.Entry<String, long[]> e : scan.entrySet()) {
					String path = e.getKey();
					FileMeta meta = s.manifest.get(path);
					if (changed.contains(path) || meta == null) {
						Path file = source.resolve(path);
						try (InputStream in = Files.newInputStream(file)) {
							meta = new FileMeta(e.getValue()[0], e.getValue()[1], ins.insert(Constants.OBJ_BLOB, Files.size(file), in).name());
						}
						progress = (float) ++done / changed.size();
					}
					manifest.put(path, meta);
					tree.put(path, ObjectId.fromString(meta.sha()));
				}
				tree.put(INFO, insertInfo(ins, s.state.name, open));
				String message = (open ? "💾 " : "✔ ") + host();
				commit = insertCommit(ins, writeTree(ins, tree), s.base, message);
				ins.flush();
			}
			activity = Component.translatable("craftsync.activity.upload", s.state.name);
			progress = -1;
			long bytes = changed.stream().mapToLong(path -> scan.containsKey(path) ? scan.get(path)[0] : 0).sum();
			LOG.info("Upload of {}: {} files ({}), prepared in {} ms", s.state.name, changed.size(), mb(bytes), System.currentTimeMillis() - start);

			String unconfirmed = s.state.pending;
			s.state.pending = commit.name();
			save(s.world, s.state);
			// Every save of a session replaces the previous one: one commit per session keeps the repo small.
			if (!pushRef(s.state.branch, commit, s.last)) {
				// GitHub may have taken our previous push even though its reply got lost. Then the remote is our own
				// snapshot, and this newer full snapshot can safely go on top of it.
				ObjectId head = unconfirmed == null ? null : remoteHead(s.state.branch);
				if (head == null || !head.name().equals(unconfirmed) || !pushRef(s.state.branch, commit, head)) {
					LOG.info("Upload of {} refused: GitHub has a version from another computer", s.state.name);
					return false;
				}
			}
			s.last = commit;
			s.manifest = manifest;
			s.state.commit = commit.name();
			s.state.pending = null;
			s.state.files = manifest;
			s.state.synced = System.currentTimeMillis();
			save(s.world, s.state);
			LOG.info("Uploaded {} in {} ms", s.state.name, System.currentTimeMillis() - start);
			return true;
		} finally {
			activity = null;
			progress = -1;
		}
	}

	/** Called when the game closes: with a world open, the wait happens in {@link #end()} once the server has stopped. */
	private static String mb(long bytes) {
		return String.format(Locale.ROOT, "%.1f MB", bytes / 1e6);
	}

	static void onClientStopping(boolean worldOpen) {
		closing = true;
		if (!worldOpen) {
			awaitUploads();
		}
	}

	/** Closing the game never hangs on the network: what doesn't make it in time goes up at the next save of that world. */
	private static void awaitUploads() {
		IO.shutdown();
		try {
			LOG.info("Game closing: waiting up to 5 s for CraftSync");
			if (!IO.awaitTermination(5, TimeUnit.SECONDS)) {
				LOG.info("Still busy, closing anyway: what wasn't sent goes up at the next save of the world");
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	private static synchronized Repository repo() throws Exception {
		if (repo == null) {
			Path dir = HOME.resolve("repo.git");
			if (!Files.exists(dir.resolve("HEAD"))) {
				Git.init().setBare(true).setDirectory(dir.toFile()).call().close();
			}
			repo = new FileRepositoryBuilder().setGitDir(dir.toFile()).setMustExist(true).build();
			StoredConfig config = repo.getConfig();
			// Region files are already compressed: deflating them again only burns CPU.
			config.setInt("core", null, "compression", 1);
			// Region files are compressed: searching deltas between them saves nothing and takes CPU from the game.
			config.setBoolean("pack", null, "deltacompression", false);
			config.setInt("pack", null, "threads", 1);
			config.setBoolean("gc", null, "autodetach", false);
			config.save();
		}
		return repo;
	}

	private static @Nullable ObjectId remoteHead(String branch) throws Exception {
		Ref ref = remote(() -> Git.lsRemoteRepository()
			.setRemote(Account.remoteUrl())
			.setCredentialsProvider(Account.credentials())
			.setTimeout(TIMEOUT_S)
			.setHeads(true)
			.callAsMap())
			.get(Constants.R_HEADS + branch);
		return ref == null ? null : ref.getObjectId();
	}

	private static List<String> remoteBranches() throws Exception {
		return remote(() -> Git.lsRemoteRepository()
			.setRemote(Account.remoteUrl())
			.setCredentialsProvider(Account.credentials())
			.setTimeout(TIMEOUT_S)
			.setHeads(true)
			.callAsMap())
			.keySet()
			.stream()
			.map(ref -> ref.substring(Constants.R_HEADS.length()))
			.filter(branch -> branch.startsWith(BRANCH_PREFIX))
			.toList();
	}

	/** Feeds JGit's transfer progress into the progress bar of the CraftSync screens. */
	private static final class Progress implements ProgressMonitor {
		private int total;
		private int done;
		private boolean tracked;
		private @Nullable String task;
		private long started;

		@Override
		public void start(int totalTasks) {}

		@Override
		public void beginTask(String title, int totalWork) {
			// Only the transfer itself gets a percentage: the quick steps around it would make it jump back to 0.
			tracked = totalWork > 0 && (title.equals(JGitText.get().writingObjects) || title.equals(JGitText.get().receivingObjects));
			task = title;
			started = System.currentTimeMillis();
			LOG.info("Git: {} ({})", title, totalWork);
			total = totalWork;
			done = 0;
			progress = tracked ? 0 : -1;
		}

		@Override
		public void update(int completed) {
			done += completed;
			if (tracked) {
				progress = Math.min(1f, (float) done / total);
			}
		}

		@Override
		public void endTask() {
			LOG.info("Git: {} done in {} ms", task, System.currentTimeMillis() - started);
		}

		@Override
		public boolean isCancelled() {
			return false;
		}

		@Override
		public void showDuration(boolean enabled) {}
	}

	private interface GitCall<T> {
		T call() throws Exception;
	}

	/** Runs a call against GitHub; a rejected token becomes an expired session instead of a cryptic transport error. */
	private static <T> T remote(GitCall<T> call) throws Exception {
		try {
			return call.call();
		} catch (TransportException e) {
			String message = String.valueOf(e.getMessage()).toLowerCase(Locale.ROOT);
			if (message.contains("not authorized") || message.contains("authentication")) {
				throw Account.expired();
			}
			throw e;
		}
	}

	private static RevCommit fetch(String branch, ObjectId head) throws Exception {
		Repository repo = repo();
		if (!repo.getObjectDatabase().has(head)) {
			Component previous = activity;
			activity = Component.translatable("craftsync.activity.fetch");
			try (Git git = new Git(repo)) {
				remote(() -> git.fetch()
					.setRemote(Account.remoteUrl())
					.setCredentialsProvider(Account.credentials())
					.setTimeout(TIMEOUT_S)
					.setProgressMonitor(new Progress())
					.setRefSpecs(new RefSpec("+" + Constants.R_HEADS + branch + ":" + Constants.R_REMOTES + "origin/" + branch))
					.setDepth(1)
					.call());
			} finally {
				activity = previous;
				progress = -1;
			}
		}
		try (RevWalk walk = new RevWalk(repo)) {
			return walk.parseCommit(head);
		}
	}

	/**
	 * Without a bitmap index JGit only subtracts what GitHub has along the new commit's own history, so every save resent
	 * all files changed since the session began. One gc writes the index; later gcs keep it.
	 */
	private static void ensureBitmaps(Repository repo) throws Exception {
		try (ObjectReader reader = repo.newObjectReader()) {
			if (reader.getBitmapIndex() != null) {
				return;
			}
		}
		long start = System.currentTimeMillis();
		try (Git git = new Git(repo)) {
			git.gc().call();
		}
		LOG.info("Local cache indexed in {} ms", System.currentTimeMillis() - start);
	}

	private static boolean pushRef(String branch, ObjectId commit, @Nullable ObjectId expected) throws Exception {
		Repository repo = repo();
		RefUpdate local = repo.updateRef(Constants.R_HEADS + branch);
		local.setNewObjectId(commit);
		local.forceUpdate();
		ensureBitmaps(repo);

		Iterable<PushResult> results;
		try (Git git = new Git(repo)) {
			// The lease makes the push atomic: GitHub refuses it if another PC pushed since we last looked.
			results = remote(() -> git.push()
				.setRemote(Account.remoteUrl())
				.setCredentialsProvider(Account.credentials())
				.setTimeout(TIMEOUT_S)
				.setProgressMonitor(new Progress())
				.setRefSpecs(new RefSpec("+" + Constants.R_HEADS + branch + ":" + Constants.R_HEADS + branch))
				.setRefLeaseSpecs(new RefLeaseSpec(Constants.R_HEADS + branch, (expected == null ? ObjectId.zeroId() : expected).name()))
				.call());
		}
		for (PushResult result : results) {
			for (RemoteRefUpdate update : result.getRemoteUpdates()) {
				switch (update.getStatus()) {
					case OK, UP_TO_DATE -> {}
					case REJECTED_REMOTE_CHANGED, REJECTED_NONFASTFORWARD -> {
						return false;
					}
					default -> throw new IOException("Push " + update.getStatus() + ": " + update.getMessage());
				}
			}
		}
		return true;
	}

	private static Map<String, ObjectId> readTree(RevCommit commit) throws Exception {
		Map<String, ObjectId> files = new TreeMap<>();
		try (TreeWalk walk = new TreeWalk(repo())) {
			walk.addTree(commit.getTree());
			walk.setRecursive(true);
			while (walk.next()) {
				if (!walk.getPathString().equals(INFO)) {
					files.put(walk.getPathString(), walk.getObjectId(0));
				}
			}
		}
		return files;
	}

	private static @Nullable Info readInfo(RevCommit commit) throws Exception {
		try (TreeWalk walk = TreeWalk.forPath(repo(), INFO, commit.getTree())) {
			if (walk == null) {
				return null;
			}
			byte[] json = repo().open(walk.getObjectId(0), Constants.OBJ_BLOB).getBytes();
			return GSON.fromJson(new String(json, StandardCharsets.UTF_8), Info.class);
		}
	}

	private static ObjectId insertInfo(ObjectInserter ins, String name, boolean open) throws IOException {
		Info info = new Info(name, host(), pcId(), System.currentTimeMillis(), open);
		return ins.insert(Constants.OBJ_BLOB, GSON.toJson(info).getBytes(StandardCharsets.UTF_8));
	}

	private static ObjectId writeTree(ObjectInserter ins, Map<String, ObjectId> files) throws IOException {
		DirCache cache = DirCache.newInCore();
		DirCacheBuilder builder = cache.builder();
		files.forEach((path, id) -> {
			DirCacheEntry entry = new DirCacheEntry(path);
			entry.setFileMode(FileMode.REGULAR_FILE);
			entry.setObjectId(id);
			builder.add(entry);
		});
		builder.finish();
		return cache.writeTree(ins);
	}

	private static ObjectId insertCommit(ObjectInserter ins, ObjectId tree, @Nullable ObjectId parent, String message) throws IOException {
		PersonIdent who = new PersonIdent("CraftSync", "craftsync@users.noreply.github.com");
		CommitBuilder commit = new CommitBuilder();
		commit.setTreeId(tree);
		if (parent != null) {
			commit.setParentId(parent);
		}
		commit.setAuthor(who);
		commit.setCommitter(who);
		commit.setMessage(message);
		return ins.insert(commit);
	}

	private static void maybeGc() throws Exception {
		Path stamp = HOME.resolve("last-gc");
		if (Files.exists(stamp) && System.currentTimeMillis() - Files.getLastModifiedTime(stamp).toMillis() < GC_EVERY_MS) {
			return;
		}
		// The local cache keeps old versions of changed files; a daily gc keeps it small enough.
		try (Git git = new Git(repo())) {
			git.gc().setExpire(Instant.now()).call();
		}
		Files.writeString(stamp, "");
	}

	/** Random id of this computer, only used to tell "open elsewhere"; renewed when the game folder was copied from another machine. */
	static synchronized String pcId() {
		if (pcId == null) {
			Path file = HOME.resolve("pc-id");
			Set<String> macs = macAddresses();
			try {
				List<String> lines = Files.exists(file) ? Files.readAllLines(file) : List.of();
				Set<String> known = lines.size() > 1 ? Set.of(lines.get(1).split(",")) : Set.of();
				boolean sameMachine = lines.size() > 1 && (macs.isEmpty() ? lines.get(1).isEmpty() : macs.stream().anyMatch(known::contains));
				if (!sameMachine) {
					Files.createDirectories(HOME);
					lines = List.of(UUID.randomUUID().toString(), String.join(",", macs));
					Files.write(file, lines);
				}
				pcId = lines.get(0).trim();
			} catch (IOException e) {
				pcId = UUID.randomUUID().toString();
			}
		}
		return pcId;
	}

	private static Set<String> macAddresses() {
		Set<String> macs = new TreeSet<>();
		try {
			for (NetworkInterface nic : Collections.list(NetworkInterface.getNetworkInterfaces())) {
				byte[] mac = nic.getHardwareAddress();
				// Locally administered addresses are random (privacy, VMs): only factory ones identify the machine.
				if (mac != null && mac.length == 6 && (mac[0] & 0x02) == 0) {
					macs.add(HexFormat.of().formatHex(mac));
				}
			}
		} catch (IOException e) {
			CraftSyncClient.LOGGER.warn("Could not list network interfaces", e);
		}
		return macs;
	}

	static synchronized String host() {
		if (host == null) {
			String env = System.getenv("COMPUTERNAME");
			try {
				host = env != null ? env : InetAddress.getLocalHost().getHostName().replaceFirst("\\.local$", "");
			} catch (IOException e) {
				host = "PC";
			}
		}
		return host;
	}

	private static String slug(String name) {
		String slug = Normalizer.normalize(name, Normalizer.Form.NFD)
			.replaceAll("[^\\p{ASCII}]", "")
			.toLowerCase(Locale.ROOT)
			.replaceAll("[^a-z0-9]+", "-")
			.replaceAll("(^-|-$)", "");
		return slug.isEmpty() ? "world" : slug;
	}

	static void deleteTree(Path dir) throws IOException {
		if (Files.exists(dir)) {
			try (Stream<Path> files = Files.walk(dir)) {
				for (Path p : files.sorted(Comparator.reverseOrder()).toList()) {
					Files.delete(p);
				}
			}
		}
	}

	static void copyTree(Path from, Path to) throws IOException {
		try (Stream<Path> files = Files.walk(from)) {
			for (Path p : files.toList()) {
				String path = from.relativize(p).toString().replace('\\', '/');
				if (path.equals("session.lock") || path.startsWith(STATE)) {
					continue;
				}
				Path target = to.resolve(from.relativize(p).toString());
				if (Files.isDirectory(p)) {
					Files.createDirectories(target);
				} else {
					Files.copy(p, target, StandardCopyOption.COPY_ATTRIBUTES);
				}
			}
		}
	}
}
