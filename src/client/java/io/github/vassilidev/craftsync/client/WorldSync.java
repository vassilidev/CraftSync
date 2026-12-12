package io.github.vassilidev.craftsync.client;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.text.Normalizer;
import java.util.Comparator;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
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
import org.eclipse.jgit.lib.PersonIdent;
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

final class WorldSync {
	static final String STATE = "craftsync.local.json";
	static final String INFO = "craftsync.json";
	static final String BRANCH_PREFIX = "worlds/";

	private static final int KEEP = 10;
	private static final long OPEN_ELSEWHERE_MS = 15 * 60 * 1000;
	private static final long MIN_SNAPSHOT_GAP_MS = 60 * 1000;
	private static final long GC_EVERY_MS = 24 * 60 * 60 * 1000;
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
	private static final Path HOME = FabricLoader.getInstance().getGameDir().resolve("craftsync");

	static final ExecutorService IO = Executors.newSingleThreadExecutor(r -> {
		Thread thread = new Thread(r, "CraftSync");
		thread.setDaemon(true);
		return thread;
	});

	static volatile @Nullable Component activity;
	static volatile float progress = -1;

	record FileMeta(long size, long mtime, String sha) {}

	static final class State {
		String branch;
		String name;
		@Nullable String commit;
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

	private static final class Session {
		final Path world;
		final State state;
		@Nullable RevCommit base;
		@Nullable ObjectId last;
		Map<String, FileMeta> manifest;
		volatile boolean busy = true;
		volatile boolean broken;
		long lastSnapshot;

		Session(Path world, State state) {
			this.world = world;
			this.state = state;
			this.manifest = state.files;
		}
	}

	private static volatile @Nullable Session session;
	private static @Nullable Repository repo;
	private static @Nullable String pcId;
	private static @Nullable String host;

	private WorldSync() {}

	static boolean isSynced(Path world) {
		return Files.exists(world.resolve(STATE));
	}

	static @Nullable State state(Path world) {
		try {
			return isSynced(world) ? GSON.fromJson(Files.readString(world.resolve(STATE)), State.class) : null;
		} catch (IOException | RuntimeException e) {
			CraftSyncClient.LOGGER.warn("Unreadable sync state in {}", world, e);
			return null;
		}
	}

	private static void save(Path world, State state) throws IOException {
		Files.writeString(world.resolve(STATE), GSON.toJson(state));
	}

	static void unlink(Path world) throws IOException {
		Files.deleteIfExists(world.resolve(STATE));
	}

	static boolean excluded(String path) {
		String name = path.substring(path.lastIndexOf('/') + 1);
		return path.equals("session.lock")
			|| path.equals(INFO)
			|| name.equals(STATE)
			|| name.startsWith("DistantHorizons")
			|| name.equals(".DS_Store");
	}

	static Map<String, long[]> scan(Path world) throws IOException {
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
			public FileVisitResult visitFileFailed(Path file, IOException e) {
				return FileVisitResult.CONTINUE;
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

	static Check check(Path world) throws Exception {
		State state = state(world);
		ObjectId head = remoteHead(state.branch);
		if (head == null || head.name().equals(state.commit)) {
			return new Check(Plan.PLAY, null, null);
		}

		RevCommit commit = fetch(state.branch, head);
		Info info = readInfo(commit);
		Map<String, FileMeta> local = manifest(world, state.files);
		if (sameContent(local, shas(state.files))) {
			return new Check(Plan.DOWNLOAD, commit, info);
		}

		Map<String, String> remote = new TreeMap<>();
		readTree(commit).forEach((path, id) -> remote.put(path, id.name()));
		if (sameContent(local, remote)) {
			state.commit = head.name();
			state.files = local;
			save(world, state);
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
		Files.createDirectories(world);
		Map<String, FileMeta> local = manifest(world, state.files);

		List<String> todo = remote.keySet().stream()
			.filter(path -> local.get(path) == null || !local.get(path).sha().equals(remote.get(path).name()))
			.toList();

		// Everything lands in a temp folder first so a failed download never leaves a half-written world.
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
		for (String path : todo) {
			Path target = world.resolve(path);
			Files.createDirectories(target.getParent());
			Files.move(tmp.resolve(path), target, StandardCopyOption.REPLACE_EXISTING);
		}
		for (String path : local.keySet()) {
			if (!remote.containsKey(path)) {
				Files.deleteIfExists(world.resolve(path));
			}
		}
		deleteTree(tmp);

		Map<String, FileMeta> files = new TreeMap<>();
		for (Map.Entry<String, ObjectId> e : remote.entrySet()) {
			BasicFileAttributes attrs = Files.readAttributes(world.resolve(e.getKey()), BasicFileAttributes.class);
			files.put(e.getKey(), new FileMeta(attrs.size(), attrs.lastModifiedTime().toMillis(), e.getValue().name()));
		}
		state.files = files;
		state.commit = head.name();
		save(world, state);
	}

	/** Uploads the closed world as a new commit on top of {@code head}: used to enable sync and to keep the local copy in a conflict. */
	static void uploadClosedWorld(Path world, State state, @Nullable RevCommit head) throws Exception {
		Session s = new Session(world, state);
		s.base = head;
		s.last = head;
		s.manifest = Map.of();
		Map<String, long[]> scan = scan(world);
		push(s, scan, scan.keySet(), world, false);
	}

	static void enable(Path world, String name) throws Exception {
		State state = new State();
		state.name = name;
		state.branch = BRANCH_PREFIX + slug(name) + "-" + UUID.randomUUID().toString().substring(0, 6);
		uploadClosedWorld(world, state, null);
	}

	static List<RemoteWorld> remoteWorlds(Set<String> knownBranches) throws Exception {
		Map<String, RemoteWorld> worlds = new LinkedHashMap<>();
		for (String branch : remoteBranches()) {
			if (!knownBranches.contains(branch)) {
				byte[] json = Account.readFile(branch, INFO);
				if (json != null) {
					worlds.put(branch, new RemoteWorld(branch, GSON.fromJson(new String(json, StandardCharsets.UTF_8), Info.class)));
				}
			}
		}
		return worlds.values().stream().sorted(Comparator.comparingLong((RemoteWorld w) -> w.info().time()).reversed()).toList();
	}

	static void clone(Path world, RemoteWorld remote) throws Exception {
		ObjectId head = remoteHead(remote.branch());
		if (head == null) {
			throw new SyncException(Component.translatable("craftsync.error.world_gone"), false);
		}
		State state = new State();
		state.branch = remote.branch();
		state.name = remote.info().name();
		download(world, state, fetch(remote.branch(), head));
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
				try {
					Account.pruneHistory(state.branch, KEEP);
				} catch (IOException e) {
					CraftSyncClient.LOGGER.warn("History cleanup skipped", e);
				}
				ObjectId head = remoteHead(state.branch);
				if (head == null) {
					// The branch is gone from GitHub: everything has to be sent again.
					s.manifest = Map.of();
				}
				s.base = head == null ? null : fetch(state.branch, head);
				Map<String, ObjectId> files = s.base == null ? new TreeMap<>() : readTree(s.base);
				ObjectId commit;
				try (ObjectInserter ins = repo().newObjectInserter()) {
					files.put(INFO, insertInfo(ins, state.name, true));
					commit = insertCommit(ins, writeTree(ins, files), s.base, "▶ " + host());
					ins.flush();
				}
				if (pushRef(state.branch, commit, head)) {
					s.last = commit;
				} else {
					s.broken = true;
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
			// Copy what changed while the server thread is blocked: nothing can write to the world during the copy.
			Map<String, long[]> scan = scan(s.world);
			Set<String> changed = changedSince(scan, s.manifest);
			Path stage = HOME.resolve("staging");
			deleteTree(stage);
			for (String path : changed) {
				Path target = stage.resolve(path);
				Files.createDirectories(target.getParent());
				Files.copy(s.world.resolve(path), target, StandardCopyOption.COPY_ATTRIBUTES);
			}
			IO.execute(() -> {
				try {
					push(s, scan, changed, stage, true);
				} catch (Exception e) {
					CraftSyncClient.LOGGER.warn("Autosave upload failed, will retry at next save", e);
				} finally {
					s.busy = false;
				}
			});
		} catch (IOException e) {
			s.busy = false;
			CraftSyncClient.LOGGER.warn("Could not snapshot world", e);
		}
	}

	static void end() {
		Session s = session;
		session = null;
		if (s == null) {
			return;
		}
		IO.execute(() -> {
			try {
				if (!s.broken && s.last != null) {
					Map<String, long[]> scan = scan(s.world);
					push(s, scan, changedSince(scan, s.manifest), s.world, false);
				}
				maybeGc();
			} catch (Exception e) {
				CraftSyncClient.LOGGER.warn("Final upload failed", e);
				CraftSyncClient.toast("craftsync.toast.upload_failed");
			}
		});
	}

	private static void push(Session s, Map<String, long[]> scan, Set<String> changed, Path source, boolean open) throws Exception {
		activity = Component.translatable("craftsync.activity.upload", s.state.name);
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

			// Every save of a session replaces the previous one: one commit per session keeps the repo small.
			if (!pushRef(s.state.branch, commit, s.last)) {
				s.broken = true;
				CraftSyncClient.toast("craftsync.toast.conflict_later");
				return;
			}
			s.last = commit;
			s.manifest = manifest;
			s.state.commit = commit.name();
			s.state.files = manifest;
			save(s.world, s.state);
		} finally {
			activity = null;
			progress = -1;
		}
	}

	static void awaitUploads() {
		IO.shutdown();
		try {
			IO.awaitTermination(5, TimeUnit.MINUTES);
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
			config.setBoolean("gc", null, "autodetach", false);
			config.save();
		}
		return repo;
	}

	private static @Nullable ObjectId remoteHead(String branch) throws Exception {
		Ref ref = remote(() -> Git.lsRemoteRepository()
			.setRemote(Account.remoteUrl())
			.setCredentialsProvider(Account.credentials())
			.setHeads(true)
			.callAsMap())
			.get(Constants.R_HEADS + branch);
		return ref == null ? null : ref.getObjectId();
	}

	private static List<String> remoteBranches() throws Exception {
		return remote(() -> Git.lsRemoteRepository()
			.setRemote(Account.remoteUrl())
			.setCredentialsProvider(Account.credentials())
			.setHeads(true)
			.callAsMap())
			.keySet()
			.stream()
			.map(ref -> ref.substring(Constants.R_HEADS.length()))
			.filter(branch -> branch.startsWith(BRANCH_PREFIX))
			.toList();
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
					.setRefSpecs(new RefSpec("+" + Constants.R_HEADS + branch + ":" + Constants.R_REMOTES + "origin/" + branch))
					.setDepth(1)
					.call());
			} finally {
				activity = previous;
			}
		}
		try (RevWalk walk = new RevWalk(repo)) {
			return walk.parseCommit(head);
		}
	}

	private static boolean pushRef(String branch, ObjectId commit, @Nullable ObjectId expected) throws Exception {
		Repository repo = repo();
		RefUpdate local = repo.updateRef(Constants.R_HEADS + branch);
		local.setNewObjectId(commit);
		local.forceUpdate();

		Iterable<PushResult> results;
		try (Git git = new Git(repo)) {
			// The lease makes the push atomic: GitHub refuses it if another PC pushed since we last looked.
			results = remote(() -> git.push()
				.setRemote(Account.remoteUrl())
				.setCredentialsProvider(Account.credentials())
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
			git.gc().setExpire(new Date()).call();
		}
		Files.writeString(stamp, "");
	}

	static synchronized String pcId() {
		if (pcId == null) {
			Path file = HOME.resolve("pc-id");
			try {
				if (!Files.exists(file)) {
					Files.createDirectories(HOME);
					Files.writeString(file, UUID.randomUUID().toString());
				}
				pcId = Files.readString(file).trim();
			} catch (IOException e) {
				pcId = "unknown";
			}
		}
		return pcId;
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
				if (path.equals("session.lock") || path.equals(STATE)) {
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
