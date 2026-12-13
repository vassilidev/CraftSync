package io.github.vassilidev.craftsync.client;

import static io.github.vassilidev.craftsync.client.CraftSyncClient.SYNC;

import io.github.vassilidev.craftsync.github.Account;
import io.github.vassilidev.craftsync.sync.Sync;
import io.github.vassilidev.craftsync.sync.WorldState;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.fabricmc.fabric.api.client.gametest.v1.world.TestWorldSave;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.worldselection.SelectWorldScreen;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.transport.RefSpec;

/**
 * Walks through every CraftSync screen with a few demo worlds, in English then French, and writes the pictures of the
 * website, the README and the mod pages into docs/img/shots (needs cwebp). Needs a CraftSync login on this computer;
 * the demo worlds go to that account and their branches are deleted at the end.
 */
public class ScreenshotTour implements FabricClientGameTest {
	private static final Set<String> DEMO = Set.of("Cozy Village", "Mega Base", "Creative Tests", "Island Escape");
	private static final Path GAME = FabricLoader.getInstance().getGameDir().toAbsolutePath();
	private static final Path SHOTS = GAME.resolve("../../../docs/img/shots").normalize();

	@Override
	public void runTest(ClientGameTestContext context) {
		if (!Account.connected()) {
			throw new IllegalStateException("Log in to CraftSync once in the game first");
		}
		// This run folder belongs to the tour: no world and no picture left from the last run.
		deleteTree(GAME.resolve("saves"));
		deleteTree(GAME.resolve("screenshots"));
		context.getInput().resizeWindow(1920, 1080);
		context.runOnClient(mc -> {
			mc.options.guiScale().set(3);
			mc.resizeGui();
		});

		List<String> branches = new ArrayList<>();
		try {
			TestWorldSave village = synced(context, "Cozy Village", branches);
			synced(context, "Mega Base", branches);
			createWorld(context, "Creative Tests");
			TestWorldSave island = synced(context, "Island Escape", branches);
			// Only online now, as if it had been played on another computer.
			deleteTree(path(island));

			tour(context, "en_us", SHOTS, village);
			tour(context, "fr_fr", SHOTS.resolve("fr"), village);
		} catch (Exception e) {
			throw new RuntimeException(e);
		} finally {
			deleteBranches(branches);
		}
	}

	private static void tour(ClientGameTestContext context, String lang, Path out, TestWorldSave village) {
		CompletableFuture<Void> reload = context.computeOnClient(mc -> {
			mc.getLanguageManager().setSelected(lang);
			mc.options.languageCode = lang;
			return mc.reloadResourcePacks();
		});
		context.waitFor(mc -> reload.isDone(), 20 * 60);
		context.waitTicks(40);

		context.setScreen(() -> new SelectWorldScreen(new TitleScreen()));
		settle(context, 1000);
		publish(shot(context, lang + "-world-list"), out, "world-list");

		SyncScreen screen = context.computeOnClient(mc -> new SyncScreen(new SelectWorldScreen(new TitleScreen())));
		context.setScreen(() -> screen);
		context.waitFor(mc -> remote(screen) != null, 20 * 60);
		// A fresh screen given only the demo worlds keeps the owner's real worlds out of the pictures.
		List<Sync.RemoteWorld> demo = remote(screen).stream().filter(w -> DEMO.contains(w.info().name())).toList();
		context.setScreen(() -> {
			SyncScreen filtered = new SyncScreen(new SelectWorldScreen(new TitleScreen()));
			setRemote(filtered, demo);
			return filtered;
		});
		context.waitTicks(10);
		publish(shot(context, lang + "-craftsync-screen"), out, "craftsync-screen");

		context.waitFor(mc -> !SYNC.finishing(), 20 * 60);
		try (TestSingleplayerContext game = village.open()) {
			context.waitTicks(40);
			context.runOnClient(mc -> mc.pauseGame(false));
			// Pausing saves the world, which starts an upload: wait for it to finish.
			settle(context, 2000);
			context.waitFor(mc -> SYNC.live() == Sync.Live.READY, 20 * 60);
			settle(context, 500);
			publish(shot(context, lang + "-pause-menu"), out, "pause-menu");

			context.runOnClient(mc -> SYNC.sendNow());
			context.waitTicks(2);
			publish(shot(context, lang + "-pause-uploading"), out, "uploading");
			context.waitFor(mc -> SYNC.live() == Sync.Live.READY, 20 * 60);
		}
		context.setScreen(TitleScreen::new);
		context.waitTicks(5);
	}

	/** Parks the cursor in a corner and clears the toasts first, so nothing covers the screen. */
	private static Path shot(ClientGameTestContext context, String name) {
		context.getInput().setCursorPos(1919, 1079);
		context.runOnClient(mc -> mc.gui.toastManager().clear());
		context.waitTick();
		return context.takeScreenshot(name);
	}

	/** The pages show 1280×720 WebP pictures. */
	private static void publish(Path png, Path dir, String name) {
		try {
			Files.createDirectories(dir);
			Process cwebp = new ProcessBuilder("cwebp", "-quiet", "-q", "80", "-resize", "1280", "720", png.toString(), "-o", dir.resolve(name + ".webp").toString())
				.inheritIO()
				.start();
			if (cwebp.waitFor() != 0) {
				throw new IllegalStateException("cwebp failed on " + png);
			}
		} catch (IOException e) {
			throw new UncheckedIOException("Install cwebp (brew install webp) to write the pictures", e);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException(e);
		}
	}

	/** Deletes the demo worlds' branches online, and only them. */
	private static void deleteBranches(List<String> branches) {
		if (branches.isEmpty()) {
			return;
		}
		try (Git git = Git.open(GAME.resolve("craftsync/repo.git").toFile())) {
			git.push()
				.setRemote(Account.STORAGE.url())
				.setCredentialsProvider(Account.STORAGE.credentials())
				.setRefSpecs(branches.stream().map(branch -> new RefSpec(":" + Constants.R_HEADS + branch)).toList())
				.call();
		} catch (Exception e) {
			throw new RuntimeException("Delete these branches by hand: " + branches, e);
		}
	}

	/** A new world with sync on; its branch is remembered for the cleanup even if a later step fails. */
	private static TestWorldSave synced(ClientGameTestContext context, String name, List<String> branches) throws Exception {
		TestWorldSave save = createWorld(context, name);
		SYNC.enable(path(save), name);
		branches.add(WorldState.knownBranch(path(save)));
		return save;
	}

	private static TestWorldSave createWorld(ClientGameTestContext context, String name) {
		try (TestSingleplayerContext game = context.worldBuilder()
			.setUseConsistentSettings(false)
			.adjustSettings(settings -> settings.setName(name))
			.create()) {
			context.waitTicks(60);
			return game.getWorldSave();
		}
	}

	private static Path path(TestWorldSave save) {
		return save.getSaveDirectory().toAbsolutePath().normalize();
	}

	@SuppressWarnings("unchecked")
	private static List<Sync.RemoteWorld> remote(SyncScreen screen) {
		try {
			return (List<Sync.RemoteWorld>) remoteField().get(screen);
		} catch (ReflectiveOperationException e) {
			throw new RuntimeException(e);
		}
	}

	private static void setRemote(SyncScreen screen, List<Sync.RemoteWorld> worlds) {
		try {
			remoteField().set(screen, worlds);
		} catch (ReflectiveOperationException e) {
			throw new RuntimeException(e);
		}
	}

	private static Field remoteField() throws NoSuchFieldException {
		Field field = SyncScreen.class.getDeclaredField("remote");
		field.setAccessible(true);
		return field;
	}

	/** Gives background work (network, uploads) real time, then lets the client catch up on what it queued. */
	private static void settle(ClientGameTestContext context, long millis) {
		try {
			Thread.sleep(millis);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
		context.waitTicks(10);
	}

	private static void deleteTree(Path dir) {
		if (!Files.exists(dir)) {
			return;
		}
		try (Stream<Path> files = Files.walk(dir)) {
			for (Path p : files.sorted(Comparator.reverseOrder()).toList()) {
				Files.delete(p);
			}
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}
}
