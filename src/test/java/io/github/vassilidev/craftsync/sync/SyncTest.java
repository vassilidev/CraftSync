package io.github.vassilidev.craftsync.sync;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.eclipse.jgit.internal.JGitText;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectInserter;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.lib.TreeFormatter;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/** Two computers sharing one repository, played through the engine the way the game drives it. */
class SyncTest {
	private static final Sync.Here HERE = new Sync.Here(4790, List.of("create"));

	@TempDir
	Path tmp;
	private LocalStorage remote;
	private final List<Message> toasts = Collections.synchronizedList(new ArrayList<>());

	@BeforeEach
	void setUp() throws Exception {
		remote = new LocalStorage(tmp.resolve("remote.git"));
	}

	private final List<Sync> pcs = new ArrayList<>();

	private Sync pc(String name) {
		Sync sync = new Sync(tmp.resolve(name), tmp.resolve(name + "-data"), remote, toasts::add, () -> HERE);
		pcs.add(sync);
		return sync;
	}

	@AfterEach
	void closeCaches() throws Exception {
		// Windows can't delete the temporary folder while git holds files of it open.
		for (Sync sync : pcs) {
			sync.close();
		}
	}

	private Path newWorld(String pc) throws IOException {
		Path world = tmp.resolve(pc + "-saves").resolve("Monde");
		write(world, "level.dat", "level");
		write(world, "region/r.0.0.mca", "region");
		// Played a while ago: a date that could be on a whole second just now would make the engine read the files again.
		FileTime before = FileTime.fromMillis(System.currentTimeMillis() - 3_600_001);
		Files.setLastModifiedTime(world.resolve("level.dat"), before);
		Files.setLastModifiedTime(world.resolve("region/r.0.0.mca"), before);
		return world;
	}

	private static void write(Path world, String path, String text) throws IOException {
		Path file = world.resolve(path);
		Files.createDirectories(file.getParent());
		Files.writeString(file, text);
	}

	/** Eight region files of 1000 bytes that don't compress, so a pack holding them is that big. */
	private static void writeRandom(Path world) throws IOException {
		Random random = new Random(1);
		for (int i = 0; i < 8; i++) {
			byte[] bytes = new byte[1000];
			random.nextBytes(bytes);
			Files.write(world.resolve("region/r." + i + ".1.mca"), bytes);
		}
	}

	private void deleteRemoteBranch(String branch) throws IOException {
		try (Repository repo = new FileRepositoryBuilder().setGitDir(tmp.resolve("remote.git").toFile()).build()) {
			RefUpdate ref = repo.updateRef(Constants.R_HEADS + branch);
			ref.setForceUpdate(true);
			ref.delete();
		}
	}

	/** The state as a version before 0.2.5 wrote it: without the account. */
	private static void forgetAccount(Path world) throws IOException {
		Path file = world.resolve(WorldState.FILE);
		JsonObject state = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
		state.remove("accountId");
		Files.writeString(file, state.toString());
	}

	private static String read(Path world, String path) throws IOException {
		return Files.readString(world.resolve(path));
	}

	private static void drain(Sync sync) throws InterruptedException {
		CountDownLatch done = new CountDownLatch(1);
		sync.execute(done::countDown);
		assertTrue(done.await(60, SECONDS));
	}

	private boolean toasted(String key) {
		synchronized (toasts) {
			return toasts.stream().anyMatch(m -> m.key().equals(key));
		}
	}

	/** Computer A turns sync on, computer B gets the world: same files, same version. */
	private Path[] shared(Sync a, Sync b) throws Exception {
		Path worldA = newWorld("a");
		a.enable(worldA, "Monde");
		Path worldB = tmp.resolve("b-saves").resolve("Monde");
		b.clone(worldB, b.remoteWorlds().getFirst());
		return new Path[] {worldA, worldB};
	}

	@Test
	void anotherComputerGetsTheSameWorld() throws Exception {
		Sync a = pc("a");
		Sync b = pc("b");
		Path[] worlds = shared(a, b);

		List<Sync.RemoteWorld> online = b.remoteWorlds();
		assertEquals(1, online.size());
		assertEquals("Monde", online.getFirst().info().name());
		assertEquals("region", read(worlds[1], "region/r.0.0.mca"));
		assertEquals("level", read(worlds[1], "level.dat"));
		assertFalse(Files.exists(worlds[1].resolve(WorldInfo.FILE)));
		assertEquals(WorldState.of(worlds[0]).commit, WorldState.of(worlds[1]).commit);
		assertEquals(Sync.Plan.PLAY, b.check(worlds[1]).plan());
		assertFalse(a.send(worlds[0]), "nothing new to upload");
	}

	@Test
	void aNewerVersionIsDownloadedBeforePlaying() throws Exception {
		Sync a = pc("a");
		Sync b = pc("b");
		Path[] worlds = shared(a, b);
		write(worlds[1], "region/r.0.0.mca", "played on B");
		write(worlds[1], "region/r.1.0.mca", "new chunk");
		assertTrue(b.send(worlds[1]));

		Sync.Check check = a.check(worlds[0]);
		assertEquals(Sync.Plan.DOWNLOAD, check.plan());
		a.download(worlds[0], check.head());
		assertEquals("played on B", read(worlds[0], "region/r.0.0.mca"));
		assertEquals("new chunk", read(worlds[0], "region/r.1.0.mca"));
		assertEquals(Sync.Plan.PLAY, a.check(worlds[0]).plan());
		assertFalse(Files.exists(worlds[0].resolve(WorldFolder.JOURNAL)));
		assertFalse(Files.exists(worlds[0].resolve(WorldFolder.ASIDE)));
	}

	@Test
	void neverUploadsOverAVersionThisComputerHasNotSeen() throws Exception {
		Sync a = pc("a");
		Sync b = pc("b");
		Path[] worlds = shared(a, b);
		write(worlds[1], "region/r.0.0.mca", "played on B");
		assertTrue(b.send(worlds[1]));
		String fromB = WorldState.of(worlds[1]).commit;
		write(worlds[0], "region/r.0.0.mca", "played on A, offline");

		SyncException refused = assertThrows(SyncException.class, () -> a.send(worlds[0]));
		assertEquals("craftsync.error.moved", refused.text.key());
		assertEquals(fromB, remote.head(WorldState.of(worlds[0]).branch).name());

		Sync.Check check = a.check(worlds[0]);
		assertEquals(Sync.Plan.CONFLICT, check.plan());

		// "Keep this computer's version": it goes on top of B's, which stays in the history.
		a.uploadClosedWorld(worlds[0], check.head());
		RevCommit head = remote.head(WorldState.of(worlds[0]).branch);
		assertEquals(fromB, head.getParent(0).name());
		assertEquals(Sync.Plan.DOWNLOAD, b.check(worlds[1]).plan());
	}

	@Test
	void aFolderCopiedByHandIsNotTheSyncedWorld() throws Exception {
		Sync a = pc("a");
		Path world = newWorld("a");
		a.enable(world, "Monde");
		Path copy = world.resolveSibling("Monde (copie)");
		try (Stream<Path> files = Files.walk(world)) {
			for (Path file : files.toList()) {
				Path target = copy.resolve(world.relativize(file).toString());
				if (Files.isDirectory(file)) {
					Files.createDirectories(target);
				} else {
					Files.copy(file, target);
				}
			}
		}

		assertNull(WorldState.of(copy));
		assertNull(WorldState.knownBranch(copy));
		a.enable(copy, "Monde (copie)");
		assertNotEquals(WorldState.of(world).branch, WorldState.of(copy).branch);
	}

	@Test
	void aWorldSharedByAnotherAccountIsNotSyncedHere() throws Exception {
		Sync a = pc("a");
		Path world = newWorld("a");
		a.enable(world, "Monde");
		String branch = WorldState.of(world).branch;

		// The folder, zipped and sent to a friend: their game must not sync it to their account.
		remote.accountId = "2";
		assertNull(WorldState.of(world));
		a.enable(world, "Monde");
		assertNotEquals(branch, WorldState.of(world).branch);

		// Back with the first account, the friend's world stays theirs, even with sync stopped.
		remote.accountId = "1";
		assertNull(WorldState.of(world));
		WorldState.unlink(world);
		assertFalse(WorldState.resumable(world));
	}

	@Test
	void aWorldTooBigForOnePushGoesUpInParts() throws Exception {
		long limit = Sync.maxPush;
		Sync.maxPush = 3000;
		try {
			Sync a = pc("a");
			Sync b = pc("b");
			Path world = newWorld("a");
			writeRandom(world);
			a.enable(world, "Monde");

			// The repository took each push as one pack: none may be over the limit, give or take the trees.
			try (Stream<Path> packs = Files.list(tmp.resolve("remote.git/objects/pack"))) {
				List<Long> sizes = packs.filter(f -> f.toString().endsWith(".pack")).map(f -> f.toFile().length()).toList();
				assertTrue(sizes.size() > 2, sizes.toString());
				assertTrue(sizes.stream().allMatch(size -> size < 3000 + 1500), sizes.toString());
			}
			assertNull(remote.head("upload/" + WorldState.of(world).branch));
			Path copy = tmp.resolve("b-saves").resolve("Monde");
			b.clone(copy, b.remoteWorlds().getFirst());
			for (int i = 0; i < 8; i++) {
				assertTrue(Arrays.equals(Files.readAllBytes(world.resolve("region/r." + i + ".1.mca")), Files.readAllBytes(copy.resolve("region/r." + i + ".1.mca"))));
			}
		} finally {
			Sync.maxPush = limit;
		}
	}

	@Test
	void aRefusedBigUploadLeavesNoPartsOnline() throws Exception {
		long limit = Sync.maxPush;
		Sync.maxPush = 3000;
		try {
			Sync a = pc("a");
			Sync b = pc("b");
			Path[] worlds = shared(a, b);
			String branch = WorldState.of(worlds[0]).branch;
			RevCommit seen = remote.head(branch);
			write(worlds[1], "level.dat", "b");
			assertTrue(b.send(worlds[1]));

			writeRandom(worlds[0]);
			assertThrows(SyncException.class, () -> a.uploadClosedWorld(worlds[0], seen));
			assertNull(remote.head("upload/" + branch));
		} finally {
			Sync.maxPush = limit;
		}
	}

	@Test
	void aWorldSyncedBeforeAccountIdsByAnotherAccountIsLeftOut() throws Exception {
		// A friend's world, synced from their game: uploaded, but to their repository, so this one doesn't have its branch.
		Sync friend = pc("friend");
		Path theirs = tmp.resolve("a-saves").resolve("Ami");
		write(theirs, "level.dat", "ami");
		friend.enable(theirs, "Ami");
		deleteRemoteBranch(WorldState.of(theirs).branch);
		forgetAccount(theirs);

		Sync a = pc("a");
		Path mine = newWorld("a");
		a.enable(mine, "Monde");
		forgetAccount(mine);

		SyncException other = assertThrows(SyncException.class, () -> a.check(theirs));
		assertEquals("craftsync.error.other_account", other.text.key());
		assertNull(WorldState.of(theirs));
		assertEquals(Sync.Plan.PLAY, a.check(mine).plan());
		assertNotNull(WorldState.of(mine));
	}

	@Test
	void aJournalNamingAFolderDoesNotLockTheWorld() throws Exception {
		Path world = newWorld("a");
		Files.writeString(world.resolve(WorldFolder.JOURNAL), "region\n");
		WorldFolder.recover(world);
		assertEquals("region", read(world, "region/r.0.0.mca"));
		assertFalse(Files.exists(world.resolve(WorldFolder.JOURNAL)));
	}

	@Test
	void aMapCannotHaveFilesOutsideItEmptiedOrMovedIn() throws Exception {
		Path world = newWorld("a");
		write(tmp, "documents/thesis.txt", "thesis");
		// What a junction does on Windows; a symbolic link takes the same path through the code.
		Files.createDirectories(world.resolve(WorldFolder.ASIDE));
		Files.createSymbolicLink(world.resolve(WorldFolder.ASIDE).resolve("region"), tmp.resolve("documents"));
		Files.createSymbolicLink(world.resolve("data"), tmp.resolve("documents"));
		Files.writeString(world.resolve(WorldFolder.JOURNAL), "data/thesis.txt\n");

		WorldFolder.recover(world);
		assertEquals("thesis", read(tmp, "documents/thesis.txt"));
		assertFalse(Files.exists(world.resolve("region/thesis.txt")));
		assertFalse(Files.exists(world.resolve(WorldFolder.ASIDE), LinkOption.NOFOLLOW_LINKS));
	}

	@Test
	void aLinkInAWorldBlocksItsUploadInsteadOfDeletingWhatItHolds() throws Exception {
		Sync a = pc("a");
		Path world = newWorld("a");
		a.enable(world, "Monde");
		write(tmp, "other-disk/r.0.0.mca", "far away");
		Files.createSymbolicLink(world.resolve("DIM1"), tmp.resolve("other-disk"));

		SyncException refused = assertThrows(SyncException.class, () -> a.send(world));
		assertEquals("craftsync.error.link", refused.text.key());
		assertEquals("DIM1", refused.text.args()[0]);
	}

	@Test
	@EnabledOnOs(OS.WINDOWS)
	void aJunctionIsALinkOnWindows() throws Exception {
		Path world = newWorld("a");
		write(tmp, "documents/thesis.txt", "thesis");
		junction(world.resolve("data"), tmp.resolve("documents"));
		Files.createDirectories(world.resolve(WorldFolder.ASIDE));
		junction(world.resolve(WorldFolder.ASIDE).resolve("region"), tmp.resolve("documents"));
		Files.writeString(world.resolve(WorldFolder.JOURNAL), "data/thesis.txt\n");

		SyncException refused = assertThrows(SyncException.class, () -> WorldFolder.scan(world));
		assertEquals("craftsync.error.link", refused.text.key());
		assertEquals("thesis", read(tmp, "documents/thesis.txt"));
		assertFalse(Files.exists(world.resolve(WorldFolder.ASIDE), LinkOption.NOFOLLOW_LINKS));
		assertFalse(Files.exists(world.resolve("region/thesis.txt")));

		Path copy = tmp.resolve("copy");
		WorldFolder.copyTree(world, copy);
		assertFalse(Files.exists(copy.resolve("data"), LinkOption.NOFOLLOW_LINKS));
		assertEquals("level", read(copy, "level.dat"));
		// Before the temporary folder is cleaned up, which would follow it.
		Files.delete(world.resolve("data"));
	}

	private static void junction(Path link, Path target) throws Exception {
		assertEquals(0, new ProcessBuilder("cmd", "/c", "mklink", "/J", link.toString(), target.toString()).inheritIO().start().waitFor());
	}

	@Test
	void aWorldCopyLeavesLinksAndSyncFilesOut() throws Exception {
		Path world = newWorld("a");
		Path secret = tmp.resolve("secret.txt");
		Files.writeString(secret, "secret");
		Files.createSymbolicLink(world.resolve("link.txt"), secret);
		Files.writeString(world.resolve("CRAFTSYNC.LOCAL.JSON.OFF"), "{}");

		Path copy = tmp.resolve("copy");
		WorldFolder.copyTree(world, copy);
		assertFalse(Files.exists(copy.resolve("link.txt"), LinkOption.NOFOLLOW_LINKS));
		assertFalse(Files.exists(copy.resolve("CRAFTSYNC.LOCAL.JSON.OFF")));
		assertEquals("level", read(copy, "level.dat"));
	}

	@Test
	void turningSyncBackOnContinuesTheSameWorldOnline() throws Exception {
		Sync a = pc("a");
		Path world = newWorld("a");
		a.enable(world, "Monde");
		String branch = WorldState.of(world).branch;

		WorldState.unlink(world);
		assertFalse(WorldState.isSynced(world));
		assertEquals(branch, WorldState.knownBranch(world));
		a.enable(world, "Monde");
		assertEquals(branch, WorldState.of(world).branch);
	}

	@Test
	void anInterruptedDownloadPutsTheWorldBack() throws Exception {
		Path world = newWorld("a");
		write(world, "region/r.0.0.mca", "new");
		write(world, "region/r.9.9.mca", "created by the download");
		write(world.resolve(WorldFolder.ASIDE), "region/r.0.0.mca", "old");
		Files.write(world.resolve(WorldFolder.JOURNAL), List.of("region/r.9.9.mca"));

		WorldFolder.recover(world);
		assertEquals("old", read(world, "region/r.0.0.mca"));
		assertEquals("level", read(world, "level.dat"));
		assertFalse(Files.exists(world.resolve("region/r.9.9.mca")));
		assertFalse(Files.exists(world.resolve(WorldFolder.JOURNAL)));
		assertFalse(Files.exists(world.resolve(WorldFolder.ASIDE)));
	}

	@Test
	void aTrappedWorldCannotReachOutsideItself() throws Exception {
		// A downloaded map can ship its own "interrupted download": every world goes through recover when opened.
		Path world = newWorld("a");
		Path victim = tmp.resolve("victim.dat");
		Files.writeString(victim, "keep me");
		Path mods = Files.createDirectories(tmp.resolve("mods"));
		Files.createSymbolicLink(world.resolve("link"), mods);
		write(world.resolve(WorldFolder.ASIDE), "link/evil.jar", "evil");
		Files.write(world.resolve(WorldFolder.JOURNAL), List.of("../../victim.dat", victim.toString()));

		WorldFolder.recover(world);
		assertTrue(Files.exists(victim));
		assertFalse(Files.exists(mods.resolve("evil.jar")));
		assertFalse(Files.exists(world.resolve(WorldFolder.JOURNAL)));
		assertFalse(Files.exists(world.resolve(WorldFolder.ASIDE)));
		assertEquals("level", read(world, "level.dat"));
	}

	@Test
	void aDownloadedMapCannotPassForASyncedWorld() throws Exception {
		Sync a = pc("a");
		Path world = newWorld("a");
		Path jar = tmp.resolve("fabric-api.jar");
		Files.writeString(jar, "jar");
		// Its own state, never uploaded and naming no account, with links where the state and the journal are written.
		Files.writeString(world.resolve(WorldState.FILE), "{\"branch\":\"worlds/map-abcdef\",\"name\":\"Map\"}");
		Files.createSymbolicLink(world.resolve(WorldState.FILE + ".tmp"), jar);
		Path created = tmp.resolve("created.jar");
		Files.createSymbolicLink(world.resolve(WorldFolder.JOURNAL), created);

		assertThrows(SyncException.class, () -> a.check(world));
		assertNull(WorldState.of(world));
		assertEquals("jar", read(tmp, "fabric-api.jar"));

		write(tmp, "download/new.dat", "new");
		WorldFolder.swapIn(world, tmp.resolve("download"), List.of("new.dat"), List.of());
		assertFalse(Files.exists(created, LinkOption.NOFOLLOW_LINKS));
		assertEquals("new", read(world, "new.dat"));

		// Even naming this account, a state this game folder didn't write is only trusted if the repository has its branch.
		Files.writeString(world.resolve(WorldState.FILE), "{\"branch\":\"worlds/map-abcdef\",\"name\":\"Map\",\"accountId\":\"1\"}");
		assertThrows(SyncException.class, () -> a.check(world));
		assertNull(WorldState.of(world));

		Files.writeString(world.resolve(WorldState.FILE), "{\"branch\":\"worlds/../../../mods/broken.jar\",\"name\":\"Map\"}");
		assertNull(WorldState.of(world));
	}

	@Test
	void aWorldTurnedOnBeforeTheAccountIdIsKnownStaysSynced() throws Exception {
		Sync a = pc("a");
		Path world = newWorld("a");
		// Turned on from the pause menu, offline, with a login saved before 0.2.5: the state names no account.
		remote.accountId = null;
		WorldState.create("Monde").save(world);
		remote.accountId = "1";
		assertEquals(Sync.Plan.PLAY, a.check(world).plan());
		assertNotNull(WorldState.of(world));
	}

	@Test
	void aPausedStateShippedWithAMapIsNotResumed() throws Exception {
		Sync a = pc("a");
		Path world = newWorld("a");
		Files.writeString(world.resolve(WorldState.FILE + ".off"), "{\"branch\":\"worlds/map-abcdef\",\"name\":\"Map\"}");
		a.enable(world, "Monde");
		String branch = WorldState.of(world).branch;
		assertNotEquals("worlds/map-abcdef", branch);
		assertEquals("region", new String(remote.readFile(branch, "region/r.0.0.mca")));
	}

	@Test
	void aFileRewrittenWithinTheSameSecondIsReadAgain() throws Exception {
		Path world = newWorld("a");
		// A disk that keeps dates to the second, like a FAT32 USB stick: both versions get the same date and size.
		FileTime second = FileTime.fromMillis(System.currentTimeMillis() / 1000 * 1000);
		Files.setLastModifiedTime(world.resolve("level.dat"), second);
		Map<String, FileMeta> first = WorldFolder.manifest(world, Map.of());
		write(world, "level.dat", "LEVEL");
		Files.setLastModifiedTime(world.resolve("level.dat"), second);
		assertNotEquals(first.get("level.dat").sha(), WorldFolder.manifest(world, first).get("level.dat").sha());
	}

	@Test
	void aWorldOpenedOfflineIsSyncedOnceBackOnline() throws Exception {
		Sync a = pc("a");
		Path world = newWorld("a");
		a.enable(world, "Monde");
		String branch = WorldState.of(world).branch;
		remote.offline = true;
		a.begin(world, new FakeGame());
		drain(a);
		assertEquals(Sync.Live.READY, a.live(), "not paused for the whole game");

		remote.offline = false;
		write(world, "region/r.0.0.mca", "played offline");
		a.sendNow();
		a.onSave(true);
		drain(a);
		a.onSave(true);
		drain(a);
		assertEquals("played offline", new String(remote.readFile(branch, "region/r.0.0.mca")));
	}

	@Test
	void aWorldRenamedInTheGameIsRenamedOnline() throws Exception {
		Sync a = pc("a");
		Path world = newWorld("a");
		a.enable(world, "Monde");
		FakeGame game = new FakeGame();
		game.name = "Château";
		a.begin(world, game);
		drain(a);
		assertEquals("Château", a.remoteWorlds().getFirst().info().name());
	}

	@Test
	void aLockLeftByACrashIsCleared() throws Exception {
		Sync a = pc("a");
		Path world = newWorld("a");
		a.enable(world, "Monde");
		String branch = WorldState.of(world).branch;
		Path lock = tmp.resolve("a/repo.git/refs/heads/" + branch + ".lock");
		Files.createDirectories(lock.getParent());
		Files.writeString(lock, "");
		write(world, "region/r.0.0.mca", "after the crash");
		assertTrue(pc("a").send(world));
		assertEquals("after the crash", new String(remote.readFile(branch, "region/r.0.0.mca")));
	}

	@Test
	void thePlayersGitHooksDontRun() throws Exception {
		Sync a = pc("a");
		Path world = newWorld("a");
		a.enable(world, "Monde");
		// Where git looks for hooks by default; a core.hooksPath in ~/.gitconfig works the same way.
		Path hook = tmp.resolve("a/repo.git/hooks/pre-push");
		Files.createDirectories(hook.getParent());
		Files.writeString(hook, "#!/bin/sh\nexit 1\n");
		hook.toFile().setExecutable(true);
		write(world, "region/r.0.0.mca", "pushed anyway");
		assertTrue(a.send(world));
	}

	@Test
	void aCancelledFirstUploadLeavesTheWorldUnsynced() throws Exception {
		Sync a = pc("a");
		Path world = newWorld("a");
		Activity.cancelWith(() -> true);
		try {
			assertThrows(SyncException.class, () -> a.enable(world, "Monde"));
		} finally {
			Activity.cancelWith(null);
		}
		assertNull(WorldState.of(world));
	}

	@Test
	void aVeryLongWorldNameStillMakesAValidBranch() {
		String branch = WorldState.create("A".repeat(300)).branch;
		assertTrue(branch.length() < 60);
		assertTrue(WorldState.isBranch(branch));
	}

	@Test
	void errorsDontNameTheGitHubAccount() {
		SocketException offline = new SocketException("Network is unreachable");
		Exception jgit = new Exception("https://github.com/someone/craftsync-worlds.git: cannot open git-upload-pack",
			new Exception("https://github.com/someone/craftsync-worlds.git: cannot open git-upload-pack", offline));
		IOException hidden = GitStore.hideAccount(jgit);
		assertFalse(hidden.getMessage().contains("someone"));
		assertEquals(offline, hidden.getCause());
		assertTrue(SyncException.isOffline(hidden));
	}

	@Test
	void aRepositoryDeletedOnGitHubSaysWhatToDo() throws Exception {
		Sync a = pc("a");
		Path world = newWorld("a");
		a.enable(world, "Monde");
		WorldFolder.deleteTree(tmp.resolve("remote.git"));
		assertEquals("craftsync.error.repo_gone", assertThrows(SyncException.class, () -> a.send(world)).text.key());
	}

	@Test
	void aPlaySessionIsOneCommitOnTopOfTheVersionItStartedFrom() throws Exception {
		Sync a = pc("a");
		Path world = newWorld("a");
		a.enable(world, "Monde");
		String branch = WorldState.of(world).branch;
		String before = WorldState.of(world).commit;
		FakeGame game = new FakeGame();

		a.begin(world, game);
		drain(a);
		assertEquals(Sync.Live.READY, a.live());
		assertEquals(before, remote.head(branch).getParent(0).name());

		a.onSave(false);
		assertEquals(1, game.flushes.get(), "an autosave forces the chunks to disk");
		write(world, "region/r.0.0.mca", "first save");
		a.onSave(true);
		drain(a);
		assertEquals("first save", new String(remote.readFile(branch, "region/r.0.0.mca")));
		assertEquals(before, remote.head(branch).getParent(0).name());

		write(world, "region/r.0.0.mca", "closed the world");
		a.end();
		drain(a);
		assertTrue(toasted("craftsync.toast.sent"));
		RevCommit head = remote.head(branch);
		assertEquals(before, head.getParent(0).name());
		assertEquals("closed the world", new String(remote.readFile(branch, "region/r.0.0.mca")));
		assertTrue(new String(remote.readFile(branch, WorldInfo.FILE)).contains("\"open\": false"));
		WorldState state = WorldState.of(world);
		assertEquals(head.name(), state.commit);
		assertNull(state.pending);
		assertEquals(Sync.Live.OFF, a.live());
	}

	@Test
	void playingAnOldCopyPausesUploadsInsteadOfOverwriting() throws Exception {
		Sync a = pc("a");
		Sync b = pc("b");
		Path[] worlds = shared(a, b);
		write(worlds[1], "region/r.0.0.mca", "played on B");
		assertTrue(b.send(worlds[1]));
		String fromB = WorldState.of(worlds[1]).commit;

		a.begin(worlds[0], new FakeGame());
		drain(a);
		assertEquals(Sync.Live.PAUSED, a.live());
		assertTrue(toasted("craftsync.toast.conflict_later"));

		write(worlds[0], "region/r.0.0.mca", "played on A anyway");
		a.onSave(true);
		a.end();
		drain(a);
		assertEquals(fromB, remote.head(WorldState.of(worlds[0]).branch).name());
	}

	@Test
	void aFileNameLeavingTheWorldIsRefused() throws Exception {
		Sync a = pc("a");
		Sync b = pc("b");
		Path[] worlds = shared(a, b);
		String branch = WorldState.of(worlds[1]).branch;
		// Someone with access to the repository pushes "../evil.jar": git itself accepts it.
		try (Repository repo = new FileRepositoryBuilder().setGitDir(tmp.resolve("remote.git").toFile()).build();
			ObjectInserter ins = repo.newObjectInserter()) {
			ObjectId blob = ins.insert(Constants.OBJ_BLOB, "evil".getBytes());
			TreeFormatter up = new TreeFormatter();
			up.append("evil.jar", FileMode.REGULAR_FILE, blob);
			TreeFormatter root = new TreeFormatter();
			root.append("..", FileMode.TREE, ins.insert(up));
			root.append("level.dat", FileMode.REGULAR_FILE, blob);
			ObjectId commit = GitStore.insertCommit(ins, ins.insert(root), remote.head(branch), "evil");
			ins.flush();
			RefUpdate ref = repo.updateRef(Constants.R_HEADS + branch);
			ref.setNewObjectId(commit);
			ref.forceUpdate();
		}

		Sync.Check check = b.check(worlds[1]);
		SyncException refused = assertThrows(SyncException.class, () -> b.download(worlds[1], check.head()));
		assertEquals("craftsync.error.unsafe_path", refused.text.key());
		assertFalse(Files.exists(worlds[1].resolveSibling("evil.jar")));
		assertFalse(Files.exists(tmp.resolve("b/evil.jar")));
		assertEquals("level", read(worlds[1], "level.dat"));
	}

	@Test
	void ourOwnFilesAreSkippedWhateverTheirCase() {
		// Mac and Windows treat these as the very files CraftSync keeps in the world.
		assertTrue(WorldFolder.excluded("CRAFTSYNC.LOCAL.JSON.OFF"));
		assertTrue(WorldFolder.excluded("Craftsync.Json"));
		assertTrue(WorldFolder.excluded("Session.Lock"));
		assertFalse(WorldFolder.excluded("region/craftsync.json"));
	}

	@Test
	void turningSyncOnMidGameOnlyCopiesWhatTheGameWroteSince() throws Exception {
		Sync a = pc("a");
		Path world = newWorld("a");
		FakeGame game = new FakeGame();
		a.enableOpenWorld(world, "Monde", game);
		drain(a);
		drain(a);
		assertEquals(1, game.saves.get(), "the upload is asked for right away");

		write(world, "region/r.0.0.mca", "played meanwhile");
		a.onSave(true);
		try (Stream<Path> staged = Files.walk(tmp.resolve("a/staging"))) {
			assertEquals(List.of("r.0.0.mca"), staged.filter(Files::isRegularFile).map(f -> f.getFileName().toString()).toList());
		}
		drain(a);
		String branch = WorldState.of(world).branch;
		assertEquals("level", new String(remote.readFile(branch, "level.dat")));
		assertEquals("played meanwhile", new String(remote.readFile(branch, "region/r.0.0.mca")));
		assertTrue(toasted("craftsync.toast.sent"));
	}

	@Test
	void aLostReplyThenAnOfflineSaveIsStillNotAConflict() throws Exception {
		Sync a = pc("a");
		Path world = newWorld("a");
		a.enable(world, "Monde");
		String branch = WorldState.of(world).branch;
		FakeGame game = new FakeGame();
		a.begin(world, game);
		drain(a);
		// A snapshot reached the repository but its reply was lost: the session only knows it as pending.
		ObjectId landed = commitOnRemote(branch, Map.of("level.dat", "level", "region/r.0.0.mca", "landed"));
		a.liveState().pending = landed.name();

		// The next save fails before reaching the repository.
		remote.offline = true;
		write(world, "region/r.0.0.mca", "offline save");
		a.onSave(true);
		drain(a);
		assertEquals(landed.name(), a.liveState().pending, "still remembered as ours");

		remote.offline = false;
		write(world, "region/r.0.0.mca", "back online");
		a.sendNow();
		// Offline, a save only looks for the network; once found, it asks the game for the save that goes up.
		int saves = game.saves.get();
		a.onSave(true);
		drain(a);
		assertEquals(saves + 1, game.saves.get());
		a.onSave(true);
		drain(a);
		assertEquals(Sync.Live.READY, a.live());
		assertEquals("back online", new String(remote.readFile(branch, "region/r.0.0.mca")));
	}

	@Test
	void anOlderVersionComesBackOnEveryComputer() throws Exception {
		Sync a = pc("a");
		Sync b = pc("b");
		Path[] worlds = shared(a, b);
		write(worlds[0], "region/r.0.0.mca", "second");
		a.send(worlds[0]);
		List<Sync.Version> versions = a.versions(worlds[0]);
		assertEquals(2, versions.size());

		a.restore(worlds[0], versions.get(1));
		assertEquals("region", read(worlds[0], "region/r.0.0.mca"));
		List<Sync.Version> after = a.versions(worlds[0]);
		assertEquals(3, after.size(), "the version it replaced stays");
		assertTrue(after.getFirst().restored());
		assertEquals(4790, a.check(worlds[0]).info().dataVersion());
		assertEquals(Sync.Plan.DOWNLOAD, b.check(worlds[1]).plan());
	}

	@Test
	void unsentChangesGoUpAtTheNextStart() throws Exception {
		Sync a = pc("a");
		Path world = newWorld("a");
		a.enable(world, "Monde");
		write(world.resolveSibling("Pas synchro"), "level.dat", "local");
		// Saved by the game, which closed before the upload.
		write(world, "region/r.0.0.mca", "last save");

		a.resumeUploads(world.getParent());
		drain(a);
		assertEquals("last save", new String(remote.readFile(WorldState.of(world).branch, "region/r.0.0.mca")));
		assertTrue(toasted("craftsync.toast.sent"));
		assertNull(WorldState.of(world.resolveSibling("Pas synchro")));
	}

	@Test
	void aBackupPutBackIsNotSilentlyReplaced() throws Exception {
		Sync a = pc("a");
		Path world = newWorld("a");
		a.enable(world, "Monde");
		Path backup = tmp.resolve("backup");
		copyAll(world, backup);
		write(world, "region/r.0.0.mca", "later");
		a.send(world);

		WorldFolder.deleteTree(world);
		copyAll(backup, world);
		assertEquals(Sync.Plan.OLDER, a.check(world).plan());
	}

	@Test
	void changesMadeInAFolderThisGameNeverSyncedAreNotTakenAsItsProgress() throws Exception {
		Sync a = pc("a");
		Path world = newWorld("a");
		a.enable(world, "Monde");
		// A map made from a zip of the world, opened in a game folder that never synced it.
		Files.delete(tmp.resolve("a-data").resolve("known-worlds"));
		write(world, "region/r.0.0.mca", "changed elsewhere");

		assertEquals(Sync.Plan.CONFLICT, a.check(world).plan());
		assertEquals("craftsync.error.moved", assertThrows(SyncException.class, () -> a.send(world)).text.key());
	}

	@Test
	void aWorldDeletedOnlineStopsSyncingHere() throws Exception {
		Sync a = pc("a");
		Path world = newWorld("a");
		a.enable(world, "Monde");
		deleteRemoteBranch(WorldState.of(world).branch);

		assertEquals("craftsync.error.world_removed", assertThrows(SyncException.class, () -> a.check(world)).text.key());
		assertNull(WorldState.of(world));
		a.enable(world, "Monde");
		assertNotNull(remote.head(WorldState.of(world).branch), "turned on again, it goes up as a new world");
	}

	@Test
	void theGameThatSavedTheLatestVersionIsKnownBeforeOpeningIt() throws Exception {
		Sync a = pc("a");
		Path world = newWorld("a");
		a.enable(world, "Monde");
		WorldInfo info = a.check(world).info();
		assertEquals(4790, info.dataVersion());
		assertEquals(List.of("create"), info.missingMods(List.of()));
		assertEquals(List.of(), info.missingMods(List.of("create", "sodium")));
	}

	@Test
	void aWorldFolderThatIsALinkIsSyncedThroughIt() throws Exception {
		Path world = newWorld("a");
		Path link = tmp.resolve("linked");
		Files.createSymbolicLink(link, world);
		assertEquals(Set.of("level.dat", "region/r.0.0.mca"), WorldFolder.scan(link).keySet());
	}

	@Test
	void cacheFoldersAreLeftOutWithEverythingInThem() throws Exception {
		Path world = newWorld("a");
		write(world, "data/DistantHorizons/lod.sqlite", "cache");
		write(tmp, "elsewhere/x", "x");
		Files.createSymbolicLink(world.resolve("data/DistantHorizons/link"), tmp.resolve("elsewhere"));
		write(world, "region/.DS_Store", "finder");
		assertEquals(Set.of("level.dat", "region/r.0.0.mca"), WorldFolder.scan(world).keySet());
	}

	@Test
	@DisabledOnOs(OS.WINDOWS)
	void aPipeInAWorldBlocksItsUpload() throws Exception {
		Path world = newWorld("a");
		assertEquals(0, new ProcessBuilder("mkfifo", world.resolve("region/pipe").toString()).start().waitFor());
		SyncException refused = assertThrows(SyncException.class, () -> WorldFolder.scan(world));
		assertEquals("craftsync.error.special_file", refused.text.key());
	}

	@Test
	void whatTheComputerKnowsOfItsWorldsLeavesTheCacheFolder() throws Exception {
		write(tmp, "old/known-worlds", "worlds/monde-abc123\n");
		write(tmp, "old/versions.json", "{\"/saves/Monde\":\"abc\"}");
		Sync a = new Sync(tmp.resolve("old"), tmp.resolve("data"), remote, toasts::add, () -> HERE);
		pcs.add(a);
		assertFalse(Files.exists(tmp.resolve("old/known-worlds")));
		assertFalse(Files.exists(tmp.resolve("old/versions.json")));
		assertEquals(List.of("worlds/monde-abc123"), Files.readAllLines(tmp.resolve("data/known-worlds")));
		assertTrue(read(tmp, "data/versions.json").contains("abc"));
	}

	@Test
	void aDownloadedWorldRecordsItsVersionUnderItsOwnFolder() throws Exception {
		Sync a = pc("a");
		Sync b = pc("b");
		Path worldB = shared(a, b)[1];
		WorldState older = WorldState.of(worldB);
		older.commit = ObjectId.zeroId().name();
		assertTrue(WorldState.putBack(worldB, older));
	}

	@Test
	void aWorldStaysOpenElsewhereUntilThatGameClosesIt() throws Exception {
		Sync a = pc("a");
		assertTrue(a.openElsewhere(new WorldInfo("Monde", "Fixe", "another-pc", 0, true, 0, null)), "however long ago it last saved");
		assertFalse(a.openElsewhere(new WorldInfo("Monde", "Fixe", "another-pc", 0, false, 0, null)));
	}

	@Test
	void aVersionIsNotBroughtBackUnderAGameStillPlayingIt() throws Exception {
		Sync a = pc("a");
		Path world = newWorld("a");
		a.enable(world, "Monde");
		String branch = WorldState.of(world).branch;
		Sync.Version first = a.versions(world).getFirst();
		String open = Json.GSON.toJson(new WorldInfo("Monde", "Fixe", "another-pc", System.currentTimeMillis(), true, 0, null));
		commitOnRemote(branch, Map.of("level.dat", "level", "region/r.0.0.mca", "region", WorldInfo.FILE, open));

		SyncException refused = assertThrows(SyncException.class, () -> a.restore(world, first));
		assertEquals("craftsync.error.restore_open", refused.text.key());
	}

	@Test
	void theModsAWorldWasPlayedWithIncludeItsWorldgen() throws Exception {
		Sync a = pc("a");
		Path world = newWorld("a");
		a.enable(world, "Monde");
		a.begin(world, new FakeGame());
		drain(a);
		WorldInfo info = WorldInfo.parse(remote.readFile(WorldState.of(world).branch, WorldInfo.FILE));
		assertEquals(List.of("create", "terralith"), info.mods());
		assertEquals(List.of("terralith"), info.missingMods(Set.of("create")));
	}

	@Test
	void unsentChangesThatCanNoLongerGoUpAreToldAtStart() throws Exception {
		Sync a = pc("a");
		Sync b = pc("b");
		Path[] worlds = shared(a, b);
		write(worlds[0], "region/r.0.0.mca", "played on a");
		a.send(worlds[0]);
		write(worlds[1], "region/r.0.0.mca", "played on b");

		b.resumeUploads(worlds[1].getParent());
		drain(b);
		assertTrue(toasted("craftsync.toast.choose_later"));
		assertEquals("played on b", read(worlds[1], "region/r.0.0.mca"));
	}

	@Test
	void aTransferThatStopsGoingThroughEndsAsOfflineInsteadOfBlocking() throws Exception {
		GitStore git = new GitStore(tmp.resolve("g"), remote);
		long stalled = GitStore.stalledMs;
		GitStore.stalledMs = 500;
		try (ServerSocket server = new ServerSocket(0)) {
			// The server takes the connection and never reads: writes block once the buffers are full, as when the network drops.
			Exception e = assertThrows(Exception.class, () -> git.watched(() -> {
				try (Socket socket = new Socket("localhost", server.getLocalPort())) {
					git.progress.beginTask(JGitText.get().writingObjects, 1);
					while (true) {
						socket.getOutputStream().write(new byte[1 << 16]);
					}
				}
			}));
			assertTrue(SyncException.isOffline(e), e.toString());
		} finally {
			GitStore.stalledMs = stalled;
		}
	}

	@Test
	void cancellingATransferStopsItAtOnce() throws Exception {
		GitStore git = new GitStore(tmp.resolve("g"), remote);
		Activity.cancelWith(() -> true);
		try {
			SyncException e = assertThrows(SyncException.class, () -> git.watched(() -> {
				Thread.sleep(60_000);
				return null;
			}));
			assertEquals("craftsync.cancelled", e.text.key());
		} finally {
			Activity.cancelWith(null);
		}
	}

	private static void copyAll(Path from, Path to) throws IOException {
		List<Path> files;
		try (Stream<Path> walk = Files.walk(from)) {
			files = walk.toList();
		}
		for (Path file : files) {
			Path target = to.resolve(from.relativize(file).toString());
			if (Files.isDirectory(file)) {
				Files.createDirectories(target);
			} else {
				Files.copy(file, target, StandardCopyOption.COPY_ATTRIBUTES);
			}
		}
	}

	@Test
	void pathsAreCheckedForTheSystemThatWritesThem() throws Exception {
		GitStore.checkPath("region/r.0.0.mca", true);
		GitStore.checkPath("..\\..\\mods\\x.jar", false);
		assertEquals("craftsync.error.unsafe_path", assertThrows(SyncException.class, () -> GitStore.checkPath("../x.jar", false)).text.key());
		assertEquals("craftsync.error.unsafe_path", assertThrows(SyncException.class, () -> GitStore.checkPath("..\\..\\mods\\x.jar", true)).text.key());
		assertEquals("craftsync.error.windows_name", assertThrows(SyncException.class, () -> GitStore.checkPath("data/a:b.dat", true)).text.key());
		assertEquals("craftsync.error.windows_name", assertThrows(SyncException.class, () -> GitStore.checkPath("data/aux.dat", true)).text.key());
	}

	private ObjectId commitOnRemote(String branch, Map<String, String> files) throws Exception {
		try (Repository repo = new FileRepositoryBuilder().setGitDir(tmp.resolve("remote.git").toFile()).build();
			ObjectInserter ins = repo.newObjectInserter()) {
			Map<String, ObjectId> tree = new TreeMap<>();
			for (Map.Entry<String, String> e : files.entrySet()) {
				tree.put(e.getKey(), ins.insert(Constants.OBJ_BLOB, e.getValue().getBytes()));
			}
			ObjectId commit = GitStore.insertCommit(ins, GitStore.writeTree(ins, tree), remote.head(branch), "landed");
			ins.flush();
			RefUpdate ref = repo.updateRef(Constants.R_HEADS + branch);
			ref.setNewObjectId(commit);
			ref.forceUpdate();
			return commit;
		}
	}

	@Test
	void ourOwnUnconfirmedPushIsNotAnotherComputer() throws Exception {
		WorldState state = new WorldState("worlds/monde-abcdef", "Monde");
		state.commit = "1111111111111111111111111111111111111111";
		state.pending = "2222222222222222222222222222222222222222";
		state.files = new TreeMap<>();
		assertFalse(Sync.movedElsewhere(state, ObjectId.fromString(state.pending), Map.of("level.dat", "x")));
		assertTrue(Sync.movedElsewhere(state, ObjectId.fromString("3333333333333333333333333333333333333333"), Map.of("level.dat", "x")));
	}

	private static final class FakeGame implements Game {
		final AtomicInteger flushes = new AtomicInteger();
		final AtomicInteger saves = new AtomicInteger();
		String name = "Monde";

		@Override
		public boolean running() {
			return true;
		}

		@Override
		public String name() {
			return name;
		}

		@Override
		public void flushNow() {
			flushes.incrementAndGet();
		}

		@Override
		public void requestSave() {
			saves.incrementAndGet();
		}

		@Override
		public Set<String> worldgenMods() {
			return Set.of("terralith");
		}
	}
}
