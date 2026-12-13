package io.github.vassilidev.craftsync.sync;

import java.io.IOException;
import org.eclipse.jgit.transport.CredentialsProvider;
import org.jspecify.annotations.Nullable;

/** The git repository that holds the worlds online, one branch per world. */
public interface Storage {
	boolean connected();

	/** Id of the account the repository belongs to, which a rename doesn't change; null when unknown. */
	@Nullable String accountId();

	String url() throws IOException;

	@Nullable CredentialsProvider credentials() throws IOException;

	/** Keeps only the last {@code keep} commits of a branch; true when the branch was rewritten. */
	boolean pruneHistory(String branch, int keep) throws IOException;

	/** One file of a branch's latest version, without fetching the whole world; null when it isn't there. */
	byte @Nullable [] readFile(String branch, String path) throws IOException;

	/** The credentials {@code used} were refused: forgets them, unless a new login replaced them, and says how to log in again. */
	SyncException refused(@Nullable CredentialsProvider used);
}
