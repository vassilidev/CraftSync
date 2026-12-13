package io.github.vassilidev.craftsync.client;

import static io.github.vassilidev.craftsync.CraftSync.LOG;
import static io.github.vassilidev.craftsync.client.CraftSyncClient.SYNC;

import io.github.vassilidev.craftsync.github.Account;
import io.github.vassilidev.craftsync.sync.Sync;
import io.github.vassilidev.craftsync.sync.SyncException;
import io.github.vassilidev.craftsync.sync.WorldFolder;
import io.github.vassilidev.craftsync.sync.WorldState;
import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.worldselection.WorldOpenFlows;
import net.minecraft.network.chat.Component;

/** Runs before vanilla opens a world: synced worlds are brought up to date first. */
public final class WorldOpening {
	private static boolean bypass;

	private WorldOpening() {}

	/** True when CraftSync took over the opening; it calls {@code openWorld} again once the world is ready. */
	public static boolean intercept(WorldOpenFlows flows, String levelId, Runnable onCancel) {
		if (bypass) {
			bypass = false;
			return false;
		}
		Minecraft mc = Minecraft.getInstance();
		Path world = mc.getLevelSource().getLevelPath(levelId);
		WorldState state = WorldState.of(world);
		if (state == null) {
			// Only CraftSync's own downloads leave a journal: one in any other world is not ours to replay.
			return false;
		}
		try {
			WorldFolder.recover(world);
		} catch (IOException e) {
			SyncFlows.showError(mc.gui.screen(), e, () -> flows.openWorld(levelId, onCancel));
			return true;
		}
		if (!Account.connected()) {
			return false;
		}

		Screen parent = mc.gui.screen();
		Runnable open = () -> {
			bypass = true;
			flows.openWorld(levelId, onCancel);
		};
		// Whichever comes first wins: the check's answer, or the player choosing to play without waiting.
		AtomicBoolean settled = new AtomicBoolean();
		Runnable playLocal = () -> {
			if (settled.compareAndSet(false, true)) {
				open.run();
			}
		};
		Runnable back = () -> {
			if (settled.compareAndSet(false, true)) {
				onCancel.run();
			}
		};
		mc.gui.setScreen(new ProgressScreen(Component.translatable("craftsync.checking", state.name()), playLocal, back));
		SYNC.execute(() -> {
			try {
				Sync.Check check = SYNC.check(world);
				mc.execute(() -> {
					if (settled.compareAndSet(false, true)) {
						SyncFlows.resolve(parent, world, check, open);
					}
				});
			} catch (Exception e) {
				LOG.warn("Sync check failed, opening the local copy", e);
				mc.execute(() -> {
					if (!settled.get()) {
						CraftSyncClient.toast(SyncException.isOffline(e) ? Component.translatable("craftsync.toast.offline") : SyncFlows.describe(e));
					}
					playLocal.run();
				});
			}
		});
		return true;
	}
}
