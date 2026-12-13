package io.github.vassilidev.craftsync.sync;

import static io.github.vassilidev.craftsync.CraftSync.LOG;

import java.io.IOException;
import java.io.OutputStream;
import java.net.SocketTimeoutException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.api.errors.TransportException;
import org.eclipse.jgit.dircache.DirCache;
import org.eclipse.jgit.dircache.DirCacheBuilder;
import org.eclipse.jgit.dircache.DirCacheEntry;
import org.eclipse.jgit.errors.CorruptObjectException;
import org.eclipse.jgit.errors.NoRemoteRepositoryException;
import org.eclipse.jgit.internal.JGitText;
import org.eclipse.jgit.lib.CommitBuilder;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.ObjectChecker;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectInserter;
import org.eclipse.jgit.lib.ObjectReader;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.ProgressMonitor;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.lib.StoredConfig;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.eclipse.jgit.transport.PushResult;
import org.eclipse.jgit.transport.CredentialsProvider;
import org.eclipse.jgit.transport.RefLeaseSpec;
import org.eclipse.jgit.transport.RefSpec;
import org.eclipse.jgit.transport.RemoteRefUpdate;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.eclipse.jgit.util.SystemReader;
import org.jspecify.annotations.Nullable;

/** The local git cache of the worlds, and every exchange with the repository online. */
final class GitStore {
	// Seconds without any network progress before giving up; without it a stalled connection hangs forever.
	private static final int TIMEOUT_S = 60;
	// While JGit sends, it checks for a cancel every 128 KiB: that long without one, the connection is gone.
	static long stalledMs = 30_000;
	private static final long GC_EVERY_MS = 24 * 60 * 60 * 1000;
	private static final Pattern ACCOUNT = Pattern.compile("github\\.com/[^/\\s]+/");

	private final Path home;
	final Progress progress = new Progress();
	private final Storage storage;
	private @Nullable Repository repo;
	private @Nullable FileLock owner;

	GitStore(Path home, Storage storage) {
		this.home = home;
		this.storage = storage;
	}

	synchronized Repository repo() throws Exception {
		if (repo == null) {
			Path dir = home.resolve("repo.git");
			if (!Files.exists(dir.resolve("HEAD"))) {
				Git.init().setBare(true).setDirectory(dir.toFile()).call().close();
			}
			// JGit never clears a lock left by a crash (or by the 5 s limit at exit); those of another game open on this folder are live.
			if (own(dir)) {
				try (Stream<Path> files = Files.walk(dir)) {
					for (Path lock : files.filter(f -> f.getFileName().toString().endsWith(".lock")).toList()) {
						LOG.info("Removing a lock left by an interrupted run: {}", dir.relativize(lock));
						Files.deleteIfExists(lock);
					}
				}
			} else {
				LOG.info("Another game uses {}: its git locks are kept", dir);
			}
			repo = new FileRepositoryBuilder().setGitDir(dir.toFile()).setMustExist(true).build();
			StoredConfig config = repo.getConfig();
			// The cache inherits the player's ~/.gitconfig: their hooks must not run at every save, nor TLS checks be turned off.
			config.setString("core", null, "hooksPath", dir.resolve("no-hooks").toString());
			config.setBoolean("http", null, "sslVerify", true);
			config.setBoolean("http", "https://github.com", "sslVerify", true);
			// Region files are already compressed: deflating them again or searching deltas between them only takes CPU from the game.
			config.setInt("core", null, "compression", 1);
			config.setBoolean("pack", null, "deltacompression", false);
			config.setInt("pack", null, "threads", 1);
			config.setBoolean("gc", null, "autodetach", false);
			config.save();
		}
		return repo;
	}

	/** False when another game holds the cache. The OS frees the lock when this game ends, even in a crash. */
	private boolean own(Path dir) throws IOException {
		FileChannel channel = FileChannel.open(dir.resolve("craftsync.owner"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
		try {
			owner = channel.tryLock();
		} catch (OverlappingFileLockException e) {
			// Held by this very process: only tests open one cache twice.
			channel.close();
			return true;
		}
		if (owner == null) {
			channel.close();
			return false;
		}
		return true;
	}

	/** Lets go of the cache files, which Windows can't delete while they are open. The game never needs it, the tests do. */
	synchronized void close() throws IOException {
		if (repo != null) {
			repo.close();
			repo = null;
		}
		if (owner != null) {
			owner.channel().close();
			owner = null;
		}
	}

	ObjectInserter inserter() throws Exception {
		return repo().newObjectInserter();
	}

	@Nullable ObjectId remoteHead(String branch) throws Exception {
		Ref ref = remoteRefs().get(Constants.R_HEADS + branch);
		return ref == null ? null : ref.getObjectId();
	}

	List<String> remoteBranches() throws Exception {
		return remoteRefs().keySet().stream()
			.map(ref -> ref.substring(Constants.R_HEADS.length()))
			.filter(WorldState::isBranch)
			.toList();
	}

	private Map<String, Ref> remoteRefs() throws Exception {
		return remote((url, credentials) -> Git.lsRemoteRepository()
			.setRemote(url)
			.setCredentialsProvider(credentials)
			.setTimeout(TIMEOUT_S)
			.setHeads(true)
			.callAsMap());
	}

	RevCommit fetch(String branch, ObjectId head) throws Exception {
		Repository repo = repo();
		if (!repo.getObjectDatabase().has(head)) {
			Message previous = Activity.current();
			Activity.set(new Message("craftsync.activity.fetch"));
			try (Git git = new Git(repo)) {
				remote((url, credentials) -> git.fetch()
					.setRemote(url)
					.setCredentialsProvider(credentials)
					.setTimeout(TIMEOUT_S)
					.setProgressMonitor(progress)
					.setRefSpecs(new RefSpec("+" + Constants.R_HEADS + branch + ":" + Constants.R_REMOTES + "origin/" + branch))
					.setDepth(1)
					.call());
			} finally {
				Activity.set(previous);
				Activity.progress(-1);
			}
		}
		try (RevWalk walk = new RevWalk(repo)) {
			return walk.parseCommit(head);
		}
	}

	/** Puts {@code commit} on the branch online only if the branch is still at {@code expected}; false when another computer moved it. */
	boolean push(String branch, ObjectId commit, @Nullable ObjectId expected) throws Exception {
		Repository repo = repo();
		RefUpdate local = repo.updateRef(Constants.R_HEADS + branch);
		local.setNewObjectId(commit);
		// If the local branch can't move (a lock, cleared at the next start), pushing would send the old commit and call it sent.
		RefUpdate.Result moved = local.forceUpdate();
		if (moved != RefUpdate.Result.NEW && moved != RefUpdate.Result.FORCED && moved != RefUpdate.Result.NO_CHANGE) {
			throw new IOException("Local branch " + branch + " not updated: " + moved);
		}
		ensureBitmaps(repo);

		Iterable<PushResult> results;
		try (Git git = new Git(repo)) {
			// The lease makes the push atomic: the repository refuses it if another computer pushed since we last looked.
			results = remote((url, credentials) -> git.push()
				.setRemote(url)
				.setCredentialsProvider(credentials)
				.setTimeout(TIMEOUT_S)
				.setProgressMonitor(progress)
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

	/** Removes a branch online and here. */
	void deleteBranch(String branch) throws Exception {
		Repository repo = repo();
		try (Git git = new Git(repo)) {
			remote((url, credentials) -> git.push()
				.setRemote(url)
				.setCredentialsProvider(credentials)
				.setTimeout(TIMEOUT_S)
				.setRefSpecs(new RefSpec(":" + Constants.R_HEADS + branch))
				.call());
		}
		RefUpdate local = repo.updateRef(Constants.R_HEADS + branch);
		local.setForceUpdate(true);
		local.delete();
	}

	/**
	 * Without a bitmap index JGit only subtracts what the repository has along the new commit's own history, so every save
	 * resent all files changed since the session began. One gc writes the index; later gcs keep it.
	 */
	private static void ensureBitmaps(Repository repo) throws Exception {
		try (ObjectReader reader = repo.newObjectReader()) {
			if (reader.getBitmapIndex() != null) {
				return;
			}
		}
		long start = System.currentTimeMillis();
		Message previous = Activity.current();
		Activity.set(new Message("craftsync.activity.gc"));
		try (Git git = new Git(repo)) {
			git.gc().call();
		} finally {
			Activity.set(previous);
		}
		LOG.info("Local cache indexed in {} ms", System.currentTimeMillis() - start);
	}

	/**
	 * The files of a version, without the info file the mod adds to it. Every path is checked here, the one place they
	 * come from: anyone who can push to the repository could otherwise name a file {@code ../../mods/x.jar}.
	 */
	Map<String, ObjectId> readTree(ObjectId commit) throws Exception {
		Map<String, ObjectId> files = new TreeMap<>();
		boolean windows = SystemReader.getInstance().isWindows();
		try (RevWalk revs = new RevWalk(repo()); TreeWalk walk = new TreeWalk(repo())) {
			walk.addTree(revs.parseCommit(commit).getTree());
			walk.setRecursive(true);
			while (walk.next()) {
				String path = walk.getPathString();
				try {
					checkPath(path, windows);
				} catch (SyncException e) {
					LOG.warn("Refusing version {}: path {}", commit.name(), path);
					throw e;
				}
				// Never the sync state, journal or info file: a repository must not be able to plant them in a world.
				if (!WorldFolder.excluded(path)) {
					files.put(path, walk.getObjectId(0));
				}
			}
		}
		return files;
	}

	/** Refuses a path that could leave the world folder, and one this system can't write. */
	static void checkPath(String path, boolean windows) throws SyncException {
		SyncException unsafe = new SyncException(new Message("craftsync.error.unsafe_path"), SyncException.Next.BACK);
		try {
			new ObjectChecker().checkPath(path);
		} catch (CorruptObjectException e) {
			throw unsafe;
		}
		if (!windows) {
			return;
		}
		// A folder separator on Windows: "..\..\mods\x.jar" leaves the world.
		if (path.contains("\\")) {
			throw unsafe;
		}
		try {
			new ObjectChecker().setSafeForWindows(true).checkPath(path);
		} catch (CorruptObjectException e) {
			// ":", "aux" or a final dot are fine on Mac and Linux: a file from there, not an attack.
			throw new SyncException(new Message("craftsync.error.windows_name", path), SyncException.Next.BACK);
		}
	}

	@Nullable WorldInfo readInfo(RevCommit commit) throws Exception {
		try (TreeWalk walk = TreeWalk.forPath(repo(), WorldInfo.FILE, commit.getTree())) {
			if (walk == null) {
				return null;
			}
			return WorldInfo.parse(repo().open(walk.getObjectId(0), Constants.OBJ_BLOB).getBytes());
		}
	}

	/** The info of a version already in the local cache, without the network; null when it isn't there. */
	@Nullable WorldInfo localInfo(ObjectId id) {
		try {
			if (!repo().getObjectDatabase().has(id)) {
				return null;
			}
			try (RevWalk walk = new RevWalk(repo())) {
				return readInfo(walk.parseCommit(id));
			}
		} catch (Exception e) {
			LOG.debug("No local info for {}", id.name(), e);
			return null;
		}
	}

	void copyBlob(ObjectId id, Path out) throws Exception {
		Files.createDirectories(out.getParent());
		try (OutputStream os = Files.newOutputStream(out)) {
			repo().open(id, Constants.OBJ_BLOB).copyTo(os);
		}
	}

	static ObjectId writeTree(ObjectInserter ins, Map<String, ObjectId> files) throws IOException {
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

	static ObjectId insertCommit(ObjectInserter ins, ObjectId tree, @Nullable ObjectId parent, String message) throws IOException {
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

	/** The local cache keeps old versions of changed files; a daily gc keeps it small enough. */
	void maybeGc() throws Exception {
		Path stamp = home.resolve("last-gc");
		if (Files.exists(stamp) && System.currentTimeMillis() - Files.getLastModifiedTime(stamp).toMillis() < GC_EVERY_MS) {
			return;
		}
		// Shown like any other task: on a big cache it takes a while, and the next check waits for it.
		Activity.set(new Message("craftsync.activity.gc"));
		try (Git git = new Git(repo())) {
			// Not now: another game open on this folder may have just written objects no branch points to yet.
			git.gc().setExpire(Instant.now().minus(1, ChronoUnit.HOURS)).call();
		} finally {
			Activity.clear();
		}
		Files.writeString(stamp, "");
	}

	private interface GitCall<T> {
		T call(String url, @Nullable CredentialsProvider credentials) throws Exception;
	}

	/** Runs a call against the repository online; a rejected token becomes an expired session instead of a cryptic transport error. */
	private <T> T remote(GitCall<T> call) throws Exception {
		CredentialsProvider credentials = storage.credentials();
		String url = storage.url();
		try {
			return watched(() -> call.call(url, credentials));
		} catch (TransportException e) {
			for (Throwable t = e; t != null; t = t.getCause()) {
				if (t instanceof NoRemoteRepositoryException) {
					// Deleted, renamed, or closed to the GitHub app: logging in again checks the repository and says what to do.
					throw new SyncException(new Message("craftsync.error.repo_gone"), SyncException.Next.FIX_IN_MENU);
				}
			}
			String message = String.valueOf(e.getMessage()).toLowerCase(Locale.ROOT);
			// Only GitHub's own 401 ("not authorized") means the token is gone: other failures must not log the player out.
			if (message.contains("not authorized") && !message.contains("proxy")) {
				throw storage.refused(credentials);
			}
			throw hideAccount(e);
		} catch (GitAPIException e) {
			throw hideAccount(e);
		}
	}

	/**
	 * JGit has no timeout while it sends over HTTP: a connection lost in the middle of a push blocked the sync thread for
	 * good, and every task behind it. On a virtual thread an interrupt closes the socket, so a transfer that stalls or that
	 * the player cancels ends at once.
	 */
	<T> T watched(Callable<T> call) throws Exception {
		progress.sending = false;
		FutureTask<T> task = new FutureTask<>(call);
		Thread transfer = Thread.ofVirtual().name("CraftSync transfer").start(task);
		Exception stopped = null;
		try {
			while (stopped == null) {
				try {
					return task.get(1, TimeUnit.SECONDS);
				} catch (TimeoutException e) {
					if (Activity.cancelled()) {
						stopped = new SyncException(new Message("craftsync.cancelled"), SyncException.Next.BACK);
					} else if (progress.stalled()) {
						stopped = new SocketTimeoutException("Nothing went through for " + stalledMs / 1000 + " s: connection lost");
					}
				}
			}
			LOG.warn("Stopping a transfer: {}", stopped.getMessage());
			transfer.interrupt();
			try {
				// Closing the socket ends it right away; one stuck elsewhere is left behind rather than blocking the sync thread.
				task.get(10, TimeUnit.SECONDS);
			} catch (ExecutionException | TimeoutException e) {
				stopped.addSuppressed(e);
			}
			throw stopped;
		} catch (ExecutionException e) {
			throw e.getCause() instanceof Exception cause ? cause : e;
		} catch (InterruptedException e) {
			transfer.interrupt();
			throw e;
		}
	}

	/**
	 * Git errors name the repository's address, so the GitHub account, and end up in the game log that players post when
	 * asking for help. The error keeps its cause from the first one that doesn't name it: whether it was the network.
	 */
	static IOException hideAccount(Exception e) {
		Throwable cause = e;
		while (cause != null && ACCOUNT.matcher(String.valueOf(cause.getMessage())).find()) {
			cause = cause.getCause();
		}
		IOException hidden = new IOException(ACCOUNT.matcher(String.valueOf(e.getMessage())).replaceAll("github.com/<account>/"), cause);
		hidden.setStackTrace(e.getStackTrace());
		return hidden;
	}

	/** Feeds JGit's transfer progress into the progress bar of the CraftSync screens, and tells when sending stalls. */
	static final class Progress implements ProgressMonitor {
		private int total;
		private int done;
		private boolean tracked;
		private @Nullable String task;
		private long started;
		volatile boolean sending;
		private volatile long beat;

		@Override
		public void start(int totalTasks) {}

		@Override
		public void beginTask(String title, int totalWork) {
			// Only the transfer itself gets a percentage: the quick steps around it would make it jump back to 0.
			tracked = totalWork > 0 && (title.equals(JGitText.get().writingObjects) || title.equals(JGitText.get().receivingObjects));
			task = title;
			started = System.currentTimeMillis();
			beat = started;
			sending = title.equals(JGitText.get().writingObjects);
			LOG.info("Git: {} ({})", title, totalWork);
			total = totalWork;
			done = 0;
			Activity.progress(tracked ? 0 : -1);
		}

		@Override
		public void update(int completed) {
			beat = System.currentTimeMillis();
			done += completed;
			if (tracked) {
				Activity.progress(Math.min(1f, (float) done / total));
			}
		}

		@Override
		public void endTask() {
			sending = false;
			LOG.info("Git: {} done in {} ms", task, System.currentTimeMillis() - started);
		}

		@Override
		public boolean isCancelled() {
			beat = System.currentTimeMillis();
			return Activity.cancelled();
		}

		boolean stalled() {
			return sending && System.currentTimeMillis() - beat > stalledMs;
		}

		@Override
		public void showDuration(boolean enabled) {}
	}
}
