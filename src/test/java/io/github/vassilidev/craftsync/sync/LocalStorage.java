package io.github.vassilidev.craftsync.sync;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.dircache.DirCache;
import org.eclipse.jgit.dircache.DirCacheBuilder;
import org.eclipse.jgit.dircache.DirCacheEditor;
import org.eclipse.jgit.dircache.DirCacheEntry;
import org.eclipse.jgit.lib.CommitBuilder;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectInserter;
import org.eclipse.jgit.lib.ObjectReader;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.eclipse.jgit.transport.CredentialsProvider;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.jspecify.annotations.Nullable;

/** A bare repository on disk standing in for GitHub. */
final class LocalStorage implements Storage {
	private final Path dir;
	volatile boolean offline;
	volatile String accountId = "1";

	LocalStorage(Path dir) throws Exception {
		this.dir = dir;
		Git.init().setBare(true).setDirectory(dir.toFile()).call().close();
	}

	@Override
	public boolean connected() {
		return true;
	}

	@Override
	public String accountId() {
		return accountId;
	}

	@Override
	public String url() {
		// Nothing listens on port 1: the connection is refused, as with no network.
		return offline ? "http://127.0.0.1:1/remote.git" : dir.toUri().toString();
	}

	@Override
	public @Nullable CredentialsProvider credentials() {
		return null;
	}

	@Override
	public boolean pruneHistory(String branch, int keep, int max) {
		// The real one needs GitHub (GraphQL updateRefs with beforeOid). It was checked by hand on a live repository:
		// a stale beforeOid is refused and leaves the branch as it was, the right one moves it.
		return false;
	}

	@Override
	public List<Commit> history(String branch, int max) throws IOException {
		List<Commit> history = new ArrayList<>();
		try (Repository repo = open(); RevWalk walk = new RevWalk(repo)) {
			ObjectId head = repo.resolve(Constants.R_HEADS + branch);
			RevCommit commit = head == null ? null : walk.parseCommit(head);
			while (commit != null && history.size() < max) {
				history.add(new Commit(commit.name(), commit.getCommitTime() * 1000L, commit.getFullMessage()));
				commit = commit.getParentCount() == 0 ? null : walk.parseCommit(commit.getParent(0));
			}
		}
		return history;
	}

	@Override
	public @Nullable String restore(String branch, String version, String head, byte[] info, String message) throws IOException {
		try (Repository repo = open(); RevWalk walk = new RevWalk(repo); ObjectInserter ins = repo.newObjectInserter(); ObjectReader reader = ins.newReader()) {
			DirCache files = DirCache.newInCore();
			DirCacheBuilder builder = files.builder();
			builder.addTree(new byte[0], 0, reader, walk.parseCommit(ObjectId.fromString(version)).getTree());
			builder.finish();
			ObjectId blob = ins.insert(Constants.OBJ_BLOB, info);
			DirCacheEditor editor = files.editor();
			editor.add(new DirCacheEditor.PathEdit(WorldInfo.FILE) {
				@Override
				public void apply(DirCacheEntry entry) {
					entry.setFileMode(FileMode.REGULAR_FILE);
					entry.setObjectId(blob);
				}
			});
			editor.finish();
			CommitBuilder commit = new CommitBuilder();
			commit.setTreeId(files.writeTree(ins));
			commit.setParentId(ObjectId.fromString(head));
			commit.setAuthor(new PersonIdent("CraftSync", "craftsync@localhost"));
			commit.setCommitter(commit.getAuthor());
			commit.setMessage(message);
			ObjectId restored = ins.insert(commit);
			ins.flush();
			RefUpdate update = repo.updateRef(Constants.R_HEADS + branch);
			update.setExpectedOldObjectId(ObjectId.fromString(head));
			update.setNewObjectId(restored);
			return update.update() == RefUpdate.Result.FAST_FORWARD ? restored.name() : null;
		}
	}

	@Override
	public byte @Nullable [] readFile(String ref, String path) throws IOException {
		try (Repository repo = open(); RevWalk walk = new RevWalk(repo)) {
			ObjectId commit = ObjectId.isId(ref) ? ObjectId.fromString(ref) : repo.resolve(Constants.R_HEADS + ref);
			if (commit == null) {
				return null;
			}
			try (TreeWalk tree = TreeWalk.forPath(repo, path, walk.parseCommit(commit).getTree())) {
				return tree == null ? null : repo.open(tree.getObjectId(0)).getBytes();
			}
		}
	}

	@Override
	public IOException refused(@Nullable CredentialsProvider used) {
		return new SyncException(new Message("craftsync.error.session"), SyncException.Next.FIX_IN_MENU);
	}

	@Nullable RevCommit head(String branch) throws IOException {
		try (Repository repo = open(); RevWalk walk = new RevWalk(repo)) {
			ObjectId head = repo.resolve(Constants.R_HEADS + branch);
			if (head == null) {
				return null;
			}
			RevCommit commit = walk.parseCommit(head);
			for (RevCommit parent : commit.getParents()) {
				walk.parseHeaders(parent);
			}
			return commit;
		}
	}

	private Repository open() throws IOException {
		return new FileRepositoryBuilder().setGitDir(dir.toFile()).setMustExist(true).build();
	}
}
