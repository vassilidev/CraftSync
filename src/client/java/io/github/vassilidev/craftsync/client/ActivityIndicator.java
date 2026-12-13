package io.github.vassilidev.craftsync.client;

import io.github.vassilidev.craftsync.sync.Activity;
import io.github.vassilidev.craftsync.sync.Message;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.toasts.SystemToast;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.network.chat.Component;
import org.jspecify.annotations.Nullable;

/** What CraftSync is doing: an icon with the percentage in game, a toast in the menus. */
final class ActivityIndicator {
	private static final SystemToast.SystemToastId TOAST = new SystemToast.SystemToastId(2000L);

	private static int ticks;

	private ActivityIndicator() {}

	static void register() {
		HudElementRegistry.addLast(CraftSyncClient.id("activity"), (graphics, delta) -> draw(graphics));
		ClientTickEvents.END_CLIENT_TICK.register(ActivityIndicator::tick);
	}

	private static void draw(GuiGraphicsExtractor graphics) {
		if (Activity.current() == null) {
			return;
		}
		int x = graphics.guiWidth() - 20;
		graphics.blitSprite(RenderPipelines.GUI_TEXTURED, CraftSyncClient.SYNCING, x, 4, 16, 16);
		Component percent = percent();
		if (percent != null) {
			Font font = Minecraft.getInstance().font;
			graphics.text(font, percent, x - 2 - font.width(percent), 8, 0xFFFFFFFF);
		}
	}

	static @Nullable Component percent() {
		float progress = Activity.progress();
		return progress < 0 ? null : Component.translatable("craftsync.percent", (int) (progress * 100));
	}

	/** What CraftSync is doing, with how far along it is when that is known. */
	static Component withPercent(Component text) {
		Component percent = percent();
		return percent == null ? text : text.copy().append(" ").append(percent);
	}

	/** In the menus, an upload or download that takes a while shows as a toast; in game the HUD icon is enough. */
	private static void tick(Minecraft client) {
		Message activity = Activity.current();
		ticks = activity == null ? 0 : ticks + 1;
		if (ticks > 20 && client.level == null && !(client.gui.screen() instanceof ProgressScreen)) {
			SystemToast.addOrUpdate(client.gui.toastManager(), TOAST, Component.translatable("craftsync.title"),
				withPercent(CraftSyncClient.text(activity)));
		} else {
			SystemToast.forceHide(client.gui.toastManager(), TOAST);
		}
	}
}
