package io.github.vassilidev.craftsync.sync;

/** A world file as last uploaded or downloaded: size and date tell cheaply whether it changed, the git hash proves it. */
public record FileMeta(long size, long mtime, String sha) {}
