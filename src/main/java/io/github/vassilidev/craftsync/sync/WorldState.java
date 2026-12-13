package io.github.vassilidev.craftsync.sync;

import static io.github.vassilidev.craftsync.CraftSync.LOG;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.text.Normalizer;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/** Saved inside a synced world folder: its branch online and the version this computer last had in common with it. */
public final class WorldState {
	static final String FILE = "craftsync.local.json";
	private static final String PAUSED = FILE + ".off";
	private static final String BRANCH_PREFIX = "worlds/";

	String branch;
	String name;
	@Nullable String commit;
	// Commit being pushed: if the repository took it but the reply got lost, this still proves it came from here.
	@Nullable String pending;
	// Last time this computer and the repository had the same version, shown as "synced 5 min ago".
	long synced;
	// Folder the state was written in: a copy of the folder made outside the game must not push to the same branch.
	@Nullable String folder;
	Map<String, FileMeta> files = new TreeMap<>();

	WorldState(String branch, String name) {
		this.branch = branch;
		this.name = name;
	}

	// Used by Gson, so that the field defaults above still apply to an older file.
	private WorldState() {}

	public String name() {
		return name;
	}

	/** False until the world has been uploaded once. */
	public boolean uploaded() {
		return commit != null;
	}

	/** When this computer last matched the repository, 0 if never recorded. */
	public long synced() {
		return synced;
	}

	static WorldState create(String name) {
		return new WorldState(BRANCH_PREFIX + slug(name) + "-" + UUID.randomUUID().toString().substring(0, 6), name);
	}

	static boolean isBranch(String branch) {
		return branch.startsWith(BRANCH_PREFIX);
	}

	/** Null when the world isn't synced, including a folder copied by hand: its state still names the original folder. */
	public static @Nullable WorldState of(Path world) {
		WorldState state = read(world.resolve(FILE));
		boolean copied = state != null && state.folder != null && !state.folder.equals(world.getFileName().toString());
		return copied ? null : state;
	}

	public static boolean isSynced(Path world) {
		return of(world) != null;
	}

	/** Branch of a world that is synced or was synced before, so it never shows up as a world to download. */
	public static @Nullable String knownBranch(Path world) {
		WorldState state = isSynced(world) ? of(world) : read(world.resolve(PAUSED));
		return state == null ? null : state.branch;
	}

	/** Stops syncing but keeps the state aside, so turning sync back on continues the same branch. */
	public static void unlink(Path world) throws IOException {
		Files.move(world.resolve(FILE), world.resolve(PAUSED), StandardCopyOption.REPLACE_EXISTING);
	}

	/** Sync was stopped on this very folder, not on the original of a folder copied by hand. */
	static boolean resumable(Path world) {
		WorldState paused = read(world.resolve(PAUSED));
		return paused != null && (paused.folder == null || paused.folder.equals(world.getFileName().toString()));
	}

	static void resume(Path world) throws IOException {
		Files.move(world.resolve(PAUSED), world.resolve(FILE));
	}

	void save(Path world) throws IOException {
		folder = world.getFileName().toString();
		Path tmp = world.resolve(FILE + ".tmp");
		Files.writeString(tmp, Json.GSON.toJson(this));
		Files.move(tmp, world.resolve(FILE), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
	}

	private static @Nullable WorldState read(Path file) {
		try {
			return Files.exists(file) ? Json.GSON.fromJson(Files.readString(file), WorldState.class) : null;
		} catch (IOException | RuntimeException e) {
			LOG.warn("Unreadable sync state {}", file, e);
			return null;
		}
	}

	private static String slug(String name) {
		String slug = Normalizer.normalize(name, Normalizer.Form.NFD)
			.replaceAll("[^\\p{ASCII}]", "")
			.toLowerCase(Locale.ROOT)
			.replaceAll("[^a-z0-9]+", "-")
			.replaceAll("(^-|-$)", "");
		return slug.isEmpty() ? "world" : slug;
	}
}
