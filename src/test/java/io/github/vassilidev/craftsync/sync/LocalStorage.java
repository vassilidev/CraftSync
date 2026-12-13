package io.github.vassilidev.craftsync.sync;

import java.io.IOException;
import java.nio.file.Path;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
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
	public boolean pruneHistory(String branch, int keep) {
		// The real one needs GitHub (GraphQL updateRefs with beforeOid). It was checked by hand on a live repository:
		// a stale beforeOid is refused and leaves the branch as it was, the right one moves it.
		return false;
	}

	@Override
	public byte @Nullable [] readFile(String branch, String path) throws IOException {
		try (Repository repo = open(); RevWalk walk = new RevWalk(repo)) {
			ObjectId head = repo.resolve(Constants.R_HEADS + branch);
			if (head == null) {
				return null;
			}
			try (TreeWalk tree = TreeWalk.forPath(repo, path, walk.parseCommit(head).getTree())) {
				return tree == null ? null : repo.open(tree.getObjectId(0)).getBytes();
			}
		}
	}

	@Override
	public SyncException refused(@Nullable CredentialsProvider used) {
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
