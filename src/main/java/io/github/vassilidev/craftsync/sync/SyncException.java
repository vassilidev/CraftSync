package io.github.vassilidev.craftsync.sync;

import java.io.IOException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.net.http.HttpTimeoutException;
import java.nio.channels.UnresolvedAddressException;
import org.jspecify.annotations.Nullable;

/** A failure explained in words a player understands, with the next step that can actually help. */
public final class SyncException extends IOException {
	public enum Next {
		/** Trying again can work (network hiccup, expired login code). */
		RETRY,
		/** The CraftSync menu solves it (setup, login). */
		FIX_IN_MENU,
		/** Retrying the same thing can't help: go back and start over. */
		BACK
	}

	public final Message text;
	public final Next next;

	public SyncException(Message text, Next next) {
		super(text.key());
		this.text = text;
		this.next = next;
	}

	/** What to tell the player about any failure, known or not. */
	public static Message describe(Throwable error) {
		SyncException known = find(error);
		if (known != null) {
			return known.text;
		}
		return new Message(isOffline(error) ? "craftsync.error.network" : "craftsync.error.generic");
	}

	public static @Nullable SyncException find(Throwable error) {
		for (Throwable t = error; t != null; t = t.getCause()) {
			if (t instanceof SyncException e) {
				return e;
			}
		}
		return null;
	}

	public static boolean isOffline(Throwable error) {
		for (Throwable t = error; t != null; t = t.getCause()) {
			if (t instanceof SocketException || t instanceof UnknownHostException || t instanceof SocketTimeoutException
				|| t instanceof HttpTimeoutException || t instanceof UnresolvedAddressException) {
				return true;
			}
		}
		return false;
	}
}
