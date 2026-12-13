package io.github.vassilidev.craftsync.client;

import static io.github.vassilidev.craftsync.client.CraftSyncClient.SYNC;

import io.github.vassilidev.craftsync.github.Account;
import io.github.vassilidev.craftsync.sync.Sync;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.fabricmc.fabric.api.client.gametest.v1.world.TestWorldSave;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.worldselection.SelectWorldScreen;

/**
 * Walks through every CraftSync screen with a few demo worlds and saves screenshots for the website and the mod pages.
 * Needs a logged-in config/craftsync.json in build/run/clientGameTest; the demo worlds are uploaded to that account,
 * delete their branches afterwards.
 */
public class ScreenshotTour implements FabricClientGameTest {
	private static final Set<String> DEMO = Set.of("Cozy Village", "Mega Base", "Creative Tests", "Island Escape");

	@Override
	public void runTest(ClientGameTestContext context) {
		if (!Account.connected()) {
			throw new IllegalStateException("Copy a logged-in config/craftsync.json into build/run/clientGameTest/config first");
		}
		context.getInput().resizeWindow(1920, 1080);
		context.runOnClient(mc -> {
			mc.options.guiScale().set(3);
			mc.resizeGui();
		});
		// TOUR_LANG=fr_fr ./gradlew runClientGameTest takes the same pictures in French.
		String lang = System.getenv().getOrDefault("TOUR_LANG", "en_us");
		CompletableFuture<Void> reload = context.computeOnClient(mc -> {
			mc.getLanguageManager().setSelected(lang);
			mc.options.languageCode = lang;
			return mc.reloadResourcePacks();
		});
		context.waitFor(mc -> reload.isDone(), 20 * 60);
		context.waitTicks(40);

		TestWorldSave village = createWorld(context, "Cozy Village");
		TestWorldSave base = createWorld(context, "Mega Base");
		createWorld(context, "Creative Tests");
		TestWorldSave island = createWorld(context, "Island Escape");
		try {
			SYNC.enable(path(village), "Cozy Village");
			SYNC.enable(path(base), "Mega Base");
			SYNC.enable(path(island), "Island Escape");
			// Only online now, as if it had been played on another computer.
			deleteTree(path(island));
		} catch (Exception e) {
			throw new RuntimeException(e);
		}

		context.setScreen(() -> new SelectWorldScreen(new TitleScreen()));
		settle(context, 1000);
		shot(context, "world-list");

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
		shot(context, "craftsync-screen");

		try (TestSingleplayerContext game = village.open()) {
			context.waitTicks(40);
			context.runOnClient(mc -> mc.pauseGame(false));
			// Pausing saves the world, which starts an upload: wait for it to finish.
			settle(context, 2000);
			context.waitFor(mc -> SYNC.live() == Sync.Live.READY, 20 * 60);
			settle(context, 500);
			shot(context, "pause-menu");

			context.runOnClient(mc -> SYNC.sendNow());
			context.waitTicks(2);
			shot(context, "pause-uploading");
			context.waitFor(mc -> SYNC.live() == Sync.Live.READY, 20 * 60);

			context.setScreen(() -> null);
			context.waitTicks(20);
			context.runOnClient(mc -> SYNC.sendNow());
			for (int i = 1; i <= 3; i++) {
				context.waitTicks(2);
				shot(context, "hud-uploading-" + i);
			}
			context.waitFor(mc -> SYNC.live() == Sync.Live.READY, 20 * 60);
		}

		context.setScreen(() -> new SelectWorldScreen(new TitleScreen()));
		for (int i = 1; i <= 3; i++) {
			settle(context, 1500);
			shot(context, "closed-toast-" + i);
		}
		context.setScreen(TitleScreen::new);
		context.waitTicks(5);
	}

	/** Parks the cursor in a corner first, so no tooltip covers the screen. */
	private static void shot(ClientGameTestContext context, String name) {
		context.getInput().setCursorPos(1919, 1079);
		context.waitTick();
		context.takeScreenshot(name);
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

	private static void deleteTree(Path dir) throws IOException {
		try (Stream<Path> files = Files.walk(dir)) {
			for (Path p : files.sorted(Comparator.reverseOrder()).toList()) {
				Files.delete(p);
			}
		}
	}
}
