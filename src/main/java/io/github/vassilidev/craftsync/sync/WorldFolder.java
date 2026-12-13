package io.github.vassilidev.craftsync.sync;

import static io.github.vassilidev.craftsync.CraftSync.LOG;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileVisitResult;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectInserter;
import org.jspecify.annotations.Nullable;

/** Everything that reads or rewrites a world folder on disk. */
public final class WorldFolder {
	static final String ASIDE = WorldState.FILE + ".aside";
	static final String JOURNAL = WorldState.FILE + ".journal";
	private static final long RACY_MS = 3000;

	private WorldFolder() {}

	/** Never synced: the game's lock, CraftSync's own files at the top of the world, and the caches below. */
	static boolean excluded(String path) {
		// Lower-cased: on Mac and Windows CRAFTSYNC.LOCAL.JSON is the same file as craftsync.local.json.
		String lower = path.toLowerCase(Locale.ROOT);
		if (lower.equals("session.lock") || lower.equals(WorldInfo.FILE) || lower.startsWith(WorldState.FILE)) {
			return true;
		}
		// Any folder on the way counts: a cache folder is left out with everything in it.
		for (String name : path.split("/")) {
			if (name.startsWith("DistantHorizons") || name.equals(".DS_Store")) {
				return true;
			}
		}
		return false;
	}

	/** {@link #stat} of every file that is synced. */
	static Map<String, long[]> scan(Path world) throws IOException {
		recover(world);
		Map<String, long[]> files = new TreeMap<>();
		// The world folder itself may be a link, to a bigger disk most often: Java would only see the link.
		Path root = world.toRealPath();
		boolean windows = File.separatorChar == '\\';
		Files.walkFileTree(root, new SimpleFileVisitor<>() {
			// A link inside is refused, never skipped: what it holds would count as deleted on the other computers.
			@Override
			public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
				if (dir.equals(root)) {
					return FileVisitResult.CONTINUE;
				}
				String path = root.relativize(dir).toString().replace('\\', '/');
				if (excluded(path)) {
					return FileVisitResult.SKIP_SUBTREE;
				}
				if (attrs.isOther() && isLink(dir)) {
					throw new SyncException(new Message("craftsync.error.link", path), SyncException.Next.RETRY);
				}
				return FileVisitResult.CONTINUE;
			}

			@Override
			public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
				String path = root.relativize(file).toString().replace('\\', '/');
				if (excluded(path)) {
					return FileVisitResult.CONTINUE;
				}
				if (attrs.isSymbolicLink()) {
					throw new SyncException(new Message("craftsync.error.link", path), SyncException.Next.RETRY);
				}
				if (attrs.isRegularFile() || windows && attrs.isOther() && !isLink(file)) {
					// On Windows "other" is also a deduplicated or cloud file, read like any other.
					files.put(path, stat(attrs));
				} else if (attrs.isOther()) {
					// A pipe or a device: reading it would hang, leaving it out would delete it on the other computers.
					throw new SyncException(new Message("craftsync.error.special_file", path), SyncException.Next.RETRY);
				}
				return FileVisitResult.CONTINUE;
			}

			@Override
			public FileVisitResult visitFileFailed(Path file, IOException e) throws IOException {
				// A file that vanished mid-scan is fine; one we can't read must not be mistaken for a deletion.
				if (e instanceof NoSuchFileException) {
					return FileVisitResult.CONTINUE;
				}
				throw e;
			}
		});
		return files;
	}

	/**
	 * Size, date, and the date to record. Some disks keep dates to the second or two (FAT32 USB sticks, some network shares),
	 * so a file rewritten with the same size right after it was read keeps its date. As git does with "racily clean" files,
	 * a recent date on such a disk is recorded as -1: the next scan reads the file again instead of trusting it.
	 */
	static long[] stat(BasicFileAttributes attrs) {
		long mtime = attrs.lastModifiedTime().toMillis();
		// A date on a whole second is the sign of such a disk; elsewhere it is rare, and only costs reading the file again.
		boolean racy = mtime % 1000 == 0 && System.currentTimeMillis() - mtime < RACY_MS;
		return new long[]{attrs.size(), mtime, racy ? -1 : mtime};
	}

	static Set<String> changedSince(Map<String, long[]> scan, Map<String, FileMeta> previous) {
		Set<String> changed = new HashSet<>();
		scan.forEach((path, stat) -> {
			FileMeta old = previous.get(path);
			if (old == null || old.size() != stat[0] || old.mtime() != stat[1]) {
				changed.add(path);
			}
		});
		return changed;
	}

	/** Every file with its git hash; only files whose size or date moved since {@code previous} are hashed again. */
	static Map<String, FileMeta> manifest(Path world, Map<String, FileMeta> previous) throws IOException {
		Map<String, long[]> scan = scan(world);
		Set<String> changed = changedSince(scan, previous);
		Map<String, FileMeta> manifest = new TreeMap<>();
		ObjectInserter.Formatter formatter = new ObjectInserter.Formatter();
		for (Map.Entry<String, long[]> e : scan.entrySet()) {
			String path = e.getKey();
			if (changed.contains(path)) {
				try (InputStream in = Files.newInputStream(world.resolve(path))) {
					String sha = formatter.idFor(Constants.OBJ_BLOB, e.getValue()[0], in).name();
					manifest.put(path, FileMeta.of(e.getValue(), sha));
				}
			} else {
				manifest.put(path, previous.get(path));
			}
		}
		return manifest;
	}

	static boolean sameContent(Map<String, FileMeta> local, Map<String, String> other) {
		if (local.size() != other.size()) {
			return false;
		}
		for (Map.Entry<String, FileMeta> e : local.entrySet()) {
			if (!e.getValue().sha().equals(other.get(e.getKey()))) {
				return false;
			}
		}
		return true;
	}

	static Map<String, String> shas(Map<String, FileMeta> files) {
		Map<String, String> out = new TreeMap<>();
		files.forEach((path, meta) -> out.put(path, meta.sha()));
		return out;
	}

	static Map<String, String> names(Map<String, ObjectId> files) {
		Map<String, String> out = new TreeMap<>();
		files.forEach((path, id) -> out.put(path, id.name()));
		return out;
	}

	/** True when none of {@code paths} moved since {@code scan}: a copy made in between can't be torn. */
	static boolean unchanged(Path world, Map<String, long[]> scan, Set<String> paths) throws IOException {
		for (String path : paths) {
			BasicFileAttributes attrs = Files.readAttributes(world.resolve(path), BasicFileAttributes.class);
			long[] before = scan.get(path);
			if (attrs.size() != before[0] || attrs.lastModifiedTime().toMillis() != before[1]) {
				return false;
			}
		}
		return true;
	}

	/**
	 * Moves downloaded files into the world. Replaced files wait in a folder inside the world and a journal lists the files
	 * that didn't exist before, so a failure, or even a crash, can always put the world back exactly as it was.
	 */
	static void swapIn(Path world, Path downloaded, List<String> todo, List<String> gone) throws IOException {
		recover(world);
		Path aside = world.resolve(ASIDE);
		// recover() leaves a dangling link a map could ship as journal: the write would create its target.
		Files.deleteIfExists(world.resolve(JOURNAL));
		Files.write(world.resolve(JOURNAL), todo.stream().filter(path -> !Files.exists(world.resolve(path))).toList());
		try {
			for (String path : Stream.concat(todo.stream(), gone.stream()).toList()) {
				Path current = require(world, path);
				if (Files.exists(current)) {
					Path keep = aside.resolve(path);
					Files.createDirectories(keep.getParent());
					Files.move(current, keep);
				}
			}
			for (String path : todo) {
				Path target = require(world, path);
				Files.createDirectories(target.getParent());
				Files.move(downloaded.resolve(path), target);
			}
		} catch (IOException e) {
			recover(world);
			throw e;
		}
		// Deleting the journal is the commit point: from here on the new version is the world.
		Files.delete(world.resolve(JOURNAL));
		deleteTree(aside);
	}

	/** Undoes an interrupted {@link #swapIn}: new files go away, the files set aside come back. */
	public static void recover(Path world) throws IOException {
		Path journal = world.resolve(JOURNAL);
		Path aside = world.resolve(ASIDE);
		if (!Files.exists(journal)) {
			deleteTree(aside);
			return;
		}
		LOG.warn("Restoring {} after an interrupted download", world);
		// Any world can hold these files, a downloaded map included: nothing they name may lead outside of it.
		for (String created : Files.readAllLines(journal)) {
			Path file = inside(world, created);
			// A download only creates files: a folder here comes from a journal CraftSync didn't write.
			if (file != null && !Files.isDirectory(file, LinkOption.NOFOLLOW_LINKS)) {
				Files.deleteIfExists(file);
			}
		}
		for (Path file : walk(aside)) {
			Path target = Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) ? inside(world, aside.relativize(file).toString()) : null;
			if (target != null) {
				Files.createDirectories(target.getParent());
				Files.move(file, target, StandardCopyOption.REPLACE_EXISTING);
			}
		}
		Files.delete(journal);
		deleteTree(aside);
	}

	/** {@code path} in the world, or null when it leads outside: "..", an absolute path, or a folder that is a link. */
	static @Nullable Path inside(Path world, String path) {
		Path root = world.toAbsolutePath().normalize();
		Path target;
		try {
			target = root.resolve(path).normalize();
		} catch (InvalidPathException e) {
			return null;
		}
		if (!target.startsWith(root) || target.equals(root)) {
			return null;
		}
		for (Path dir = target.getParent(); !dir.equals(root); dir = dir.getParent()) {
			if (isLink(dir)) {
				return null;
			}
		}
		return target;
	}

	private static Path require(Path world, String path) throws IOException {
		Path target = inside(world, path);
		if (target == null) {
			throw new IOException("Refusing to write " + path + " outside " + world);
		}
		return target;
	}

	/** A link goes, never what it points to. */
	static void deleteTree(Path dir) throws IOException {
		for (Path p : walk(dir).reversed()) {
			try {
				Files.deleteIfExists(p);
			} catch (AccessDeniedException e) {
				// Windows won't delete a read-only file: git writes its objects so, and a world may hold some too.
				if (!p.getFileSystem().supportedFileAttributeViews().contains("dos")) {
					throw e;
				}
				Files.setAttribute(p, "dos:readonly", false, LinkOption.NOFOLLOW_LINKS);
				Files.deleteIfExists(p);
			}
		}
	}

	/** {@code p} and everything under it, without ever entering a link. */
	private static List<Path> walk(Path p) throws IOException {
		List<Path> all = new ArrayList<>(List.of(p));
		if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS) && !isLink(p)) {
			try (Stream<Path> children = Files.list(p)) {
				for (Path child : children.toList()) {
					all.addAll(walk(child));
				}
			}
		}
		return all;
	}

	/**
	 * A symbolic link, or a Windows folder that leads somewhere else (a junction). Java takes a junction for a plain folder and
	 * only calls it "other", like any reparse point (deduplicated or cloud files): its real path tells where it actually leads.
	 */
	private static boolean isLink(Path p) {
		BasicFileAttributes attrs;
		try {
			attrs = Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
		} catch (IOException e) {
			return false;
		}
		if (!attrs.isOther()) {
			return attrs.isSymbolicLink();
		}
		Path absolute = p.toAbsolutePath();
		try {
			return !absolute.toRealPath().equals(absolute.getParent().toRealPath().resolve(absolute.getFileName().toString()));
		} catch (IOException e) {
			// A junction to a folder that no longer exists.
			return true;
		}
	}

	/** Copies a world without its sync state: the copy is a separate world. */
	public static void copyTree(Path from, Path to) throws IOException {
		// The world folder itself may be a link; inside it, a link is left out: what it points to could be anywhere.
		Path root = from.toRealPath();
		for (Path p : walk(root)) {
			String path = root.relativize(p).toString().replace('\\', '/');
			if (excluded(path)) {
				continue;
			}
			Path target = to.resolve(root.relativize(p).toString());
			if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS) && !isLink(p)) {
				Files.createDirectories(target);
			} else if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
				Files.copy(p, target, StandardCopyOption.COPY_ATTRIBUTES);
			}
		}
	}
}
