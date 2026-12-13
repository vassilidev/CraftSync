package io.github.vassilidev.craftsync.sync;

import static io.github.vassilidev.craftsync.CraftSync.LOG;

import com.google.gson.reflect.TypeToken;
import java.io.IOException;
import java.lang.reflect.Type;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.text.Normalizer;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.eclipse.jgit.lib.ObjectId;
import org.jspecify.annotations.Nullable;

/** Saved inside a synced world folder: its branch online and the version this computer last had in common with it. */
public final class WorldState {
	static final String FILE = "craftsync.local.json";
	private static final String PAUSED = FILE + ".off";
	private static final String BRANCH_PREFIX = "worlds/";
	// The only names create() has ever made: a state can come with a downloaded map, and a branch name is a path in the cache.
	private static final Pattern BRANCH = Pattern.compile("worlds/[a-z0-9-]+-[0-9a-f]{6}");
	// Marks a world synced before 0.2.5 by an account whose id is unknown, but not this one.
	private static final String OTHER = "other";
	// Who is logged in, set by Sync: there is one account per game.
	static volatile Supplier<@Nullable String> account = () -> null;
	// Branches a game on this computer wrote a state for: a map can't write there, so a state it ships can't pass for one.
	static volatile @Nullable Path known;
	private static final Type VERSIONS = new TypeToken<Map<String, String>>() {}.getType();

	String branch;
	String name;
	@Nullable String commit;
	// Commit being pushed: if the repository took it but the reply got lost, this still proves it came from here.
	@Nullable String pending;
	// Last time this computer and the repository had the same version, shown as "synced 5 min ago".
	long synced;
	// Folder the state was written in: a copy of the folder made outside the game must not push to the same branch.
	@Nullable String folder;
	// Account whose repository holds the world: a world folder shared with a friend must not sync to the friend's account.
	@Nullable String accountId;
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
		return BRANCH.matcher(branch).matches();
	}

	/**
	 * Null when the world isn't synced, including a folder copied by hand, whose state still names the original folder,
	 * and a world synced by another account.
	 */
	public static @Nullable WorldState of(Path world) {
		WorldState state = read(world.resolve(FILE));
		boolean copied = state != null && state.folder != null && !state.folder.equals(world.getFileName().toString());
		return copied || !ours(state) ? null : state;
	}

	/** False for a world synced by another account. A state written before 0.2.5 names none: see {@link #claim}. */
	static boolean ours(@Nullable WorldState state) {
		if (state == null || state.accountId == null) {
			return true;
		}
		String me = account.get();
		// Until this login's id is known, only a world already marked as someone else's is left out.
		return me == null ? !state.accountId.equals(OTHER) : state.accountId.equals(me);
	}

	/**
	 * Called once the repository's {@code head} for the world is known. A state this game folder didn't write (shipped with a
	 * downloaded map, whatever account it names, or written before 0.2.8) is only trusted if this repository has its
	 * branch. Otherwise it came from someone else's, and is marked so that it reads as not synced. Returns false then.
	 * A trusted one stays foreign (see {@link #foreign}) until the game writes it.
	 */
	static boolean claim(Path world, WorldState state, @Nullable ObjectId head) throws IOException {
		if (head != null || isKnown(state.branch)) {
			return true;
		}
		state.accountId = OTHER;
		state.save(world);
		return false;
	}

	/**
	 * Not written by this game folder: a world copied from another one, or a map made from a zip of the player's world. Its
	 * changes are never taken as this computer's own progress: the player chooses, as when both sides changed.
	 */
	static boolean foreign(WorldState state) throws IOException {
		return !isKnown(state.branch);
	}

	/** The folder holds an older state than the one the game last wrote in it: a backup put back. */
	static boolean putBack(Path world, WorldState state) throws IOException {
		String last = versions().get(key(world));
		return last != null && !last.equals(state.commit);
	}

	private static String key(Path world) {
		return world.toAbsolutePath().normalize().toString();
	}

	public static boolean isSynced(Path world) {
		return of(world) != null;
	}

	/** Branch of a world that is synced or was synced before, so it never shows up as a world to download. */
	public static @Nullable String knownBranch(Path world) {
		WorldState state = of(world);
		if (state == null) {
			state = read(world.resolve(PAUSED));
		}
		return state == null ? null : state.branch;
	}

	/** Stops syncing but keeps the state aside, so turning sync back on continues the same branch. */
	public static void unlink(Path world) throws IOException {
		Files.move(world.resolve(FILE), world.resolve(PAUSED), StandardCopyOption.REPLACE_EXISTING);
	}

	/** Sync was stopped on this very folder by this game: not on the original of a folder copied by hand, nor in a downloaded map. */
	static boolean resumable(Path world) throws IOException {
		WorldState paused = read(world.resolve(PAUSED));
		return paused != null && ours(paused) && isKnown(paused.branch)
			&& (paused.folder == null || paused.folder.equals(world.getFileName().toString()));
	}

	static void resume(Path world) throws IOException {
		Files.move(world.resolve(PAUSED), world.resolve(FILE));
	}

	void save(Path world) throws IOException {
		folder = world.getFileName().toString();
		if (accountId == null) {
			accountId = account.get();
		}
		Path tmp = world.resolve(FILE + ".tmp");
		// Deletes a link a map could ship there, which the write would follow.
		Files.deleteIfExists(tmp);
		Files.writeString(tmp, Json.GSON.toJson(this));
		Files.move(tmp, world.resolve(FILE), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
		if (!OTHER.equals(accountId)) {
			remember(branch);
			if (commit != null) {
				recordVersion(world, commit);
			}
		}
	}

	/**
	 * Keeps what the computer knows of its worlds in {@code dir}, beside the login and outside every game folder: clearing a
	 * game's cache to free space must not make its worlds look foreign, nor forget the version each folder held. Moves there
	 * what versions before 0.3.6 kept in {@code old}, the cache folder.
	 */
	static void keepIn(Path dir, Path old) {
		known = dir.resolve("known-worlds");
		try {
			Path oldKnown = old.resolve("known-worlds");
			if (Files.exists(oldKnown)) {
				for (String branch : Files.readAllLines(oldKnown)) {
					if (isBranch(branch)) {
						remember(branch);
					}
				}
				Files.delete(oldKnown);
			}
			Path oldVersions = old.resolve("versions.json");
			if (Files.exists(oldVersions)) {
				Map<String, String> versions = versions();
				readVersions(oldVersions).forEach(versions::putIfAbsent);
				writeVersions(versions);
				Files.delete(oldVersions);
			}
		} catch (IOException e) {
			LOG.warn("Could not move the list of synced worlds out of {}", old, e);
		}
	}

	/** The version each world folder last held: a folder whose state names an older one was put back from outside the game. */
	private static Map<String, String> versions() {
		Path file = versionsFile();
		return file == null ? new TreeMap<>() : readVersions(file);
	}

	private static Map<String, String> readVersions(Path file) {
		try {
			Map<String, String> read = Files.exists(file) ? Json.GSON.fromJson(Files.readString(file), VERSIONS) : null;
			return read == null ? new TreeMap<>() : new TreeMap<>(read);
		} catch (IOException | RuntimeException e) {
			LOG.warn("Ignoring unreadable {}", file, e);
			return new TreeMap<>();
		}
	}

	private static void recordVersion(Path world, String commit) throws IOException {
		Map<String, String> versions = versions();
		if (commit.equals(versions.get(key(world)))) {
			return;
		}
		versions.keySet().removeIf(folder -> !Files.isDirectory(Path.of(folder)));
		versions.put(key(world), commit);
		writeVersions(versions);
	}

	private static void writeVersions(Map<String, String> versions) throws IOException {
		Path file = versionsFile();
		if (file == null) {
			return;
		}
		Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
		Files.createDirectories(file.getParent());
		Files.writeString(tmp, Json.GSON.toJson(versions));
		Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
	}

	private static @Nullable Path versionsFile() {
		Path file = known;
		return file == null ? null : file.resolveSibling("versions.json");
	}

	private static boolean isKnown(String branch) throws IOException {
		Path file = known;
		return file != null && Files.exists(file) && Files.readAllLines(file).contains(branch);
	}

	private static void remember(String branch) throws IOException {
		Path file = known;
		if (file != null && !isKnown(branch)) {
			Files.createDirectories(file.getParent());
			Files.writeString(file, branch + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
		}
	}

	private static @Nullable WorldState read(Path file) {
		try {
			WorldState state = Files.exists(file) ? Json.GSON.fromJson(Files.readString(file), WorldState.class) : null;
			return state != null && state.branch != null && isBranch(state.branch) ? state : null;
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
		// The branch name is a file name in the cache: a map with a very long name must still fit.
		if (slug.length() > 40) {
			slug = slug.substring(0, 40).replaceAll("-+$", "");
		}
		return slug.isEmpty() ? "world" : slug;
	}
}
