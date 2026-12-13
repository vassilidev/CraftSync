package io.github.vassilidev.craftsync.sync;

/** A world file as last uploaded or downloaded: size and date tell cheaply whether it changed, the git hash proves it. */
public record FileMeta(long size, long mtime, String sha) {
	/** {@code stat} as {@link WorldFolder#stat} gives it, read before the file was. */
	static FileMeta of(long[] stat, String sha) {
		return new FileMeta(stat[0], stat[2], sha);
	}
}
