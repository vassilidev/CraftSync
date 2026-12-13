package io.github.vassilidev.craftsync.client;

import io.github.vassilidev.craftsync.github.Account;
import io.github.vassilidev.craftsync.sync.WorldState;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.fabricmc.fabric.api.client.gametest.v1.world.TestWorldSave;

/** A friend's world, synced before 0.2.5 by their account, opens as a world that isn't synced instead of hanging on "Checking". */
public class OtherAccountWorld implements FabricClientGameTest {
	@Override
	public void runTest(ClientGameTestContext context) {
		if (!Account.connected()) {
			throw new IllegalStateException("Log in to CraftSync once in the game first");
		}
		TestWorldSave save;
		try (TestSingleplayerContext game = context.worldBuilder()
			.setUseConsistentSettings(false)
			.adjustSettings(settings -> settings.setName("Ami"))
			.create()) {
			context.waitTicks(20);
			save = game.getWorldSave();
		}
		Path world = save.getSaveDirectory().toAbsolutePath().normalize();
		try {
			// As a version before 0.2.5 wrote it: uploaded, but to a branch this account's repository doesn't have.
			Files.writeString(world.resolve("craftsync.local.json"), """
				{"branch": "worlds/ami-000000", "name": "Ami", "commit": "%s", "folder": "%s"}
				""".formatted("1".repeat(40), world.getFileName()));
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}

		try (TestSingleplayerContext game = save.open()) {
			context.waitTicks(20);
		}
		if (WorldState.of(world) != null) {
			throw new AssertionError("The friend's world still reads as synced");
		}
	}
}
