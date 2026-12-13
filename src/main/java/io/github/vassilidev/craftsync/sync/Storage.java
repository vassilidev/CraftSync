package io.github.vassilidev.craftsync.sync;

import java.io.IOException;
import java.util.List;
import org.eclipse.jgit.transport.CredentialsProvider;
import org.jspecify.annotations.Nullable;

/** The git repository that holds the worlds online, one branch per world. */
public interface Storage {
	/** A commit of a world's branch: when it was made, and its message, which names the computer. */
	record Commit(String id, long time, String message) {}

	boolean connected();

	/** Id of the account the repository belongs to, which a rename doesn't change; null when unknown. */
	@Nullable String accountId();

	String url() throws IOException;

	@Nullable CredentialsProvider credentials() throws IOException;

	/** Once a branch has more than {@code max} commits, keeps only the last {@code keep}; true when the branch was rewritten. */
	boolean pruneHistory(String branch, int keep, int max) throws IOException;

	/** The last {@code max} commits of a branch, newest first. */
	List<Commit> history(String branch, int max) throws IOException;

	/**
	 * Puts a new commit on the branch with the files of {@code version} and {@code info} as the info file, only if the
	 * branch is still at {@code head}. Done by the repository itself: no file of an old version has to be downloaded.
	 * Returns the new commit, or null when another computer moved the branch meanwhile.
	 */
	@Nullable String restore(String branch, String version, String head, byte[] info, String message) throws IOException;

	/** One file of a branch's latest version, or of a commit, without fetching the whole world; null when it isn't there. */
	byte @Nullable [] readFile(String ref, String path) throws IOException;

	/** The credentials {@code used} were refused: forgets them, unless a new login replaced them, and says how to log in again. */
	IOException refused(@Nullable CredentialsProvider used);
}
