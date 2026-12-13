package io.github.vassilidev.craftsync.sync;

/** Text for the player as a translation key and its arguments: the engine never builds game text itself. */
public record Message(String key, Object... args) {}
