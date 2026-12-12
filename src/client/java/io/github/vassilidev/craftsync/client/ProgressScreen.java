package io.github.vassilidev.craftsync.client;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.LoadingDotsText;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Util;
import org.jspecify.annotations.Nullable;

final class ProgressScreen extends Screen {
	private static final int SLOW_TICKS = 15 * 20;

	private final @Nullable Runnable playLocal;
	private @Nullable Button playLocalButton;
	private int ticks;

	ProgressScreen(Component title) {
		this(title, null);
	}

	/** With {@code playLocal}, a "play without waiting" button shows up if GitHub doesn't answer at all. */
	ProgressScreen(Component title, @Nullable Runnable playLocal) {
		super(title);
		this.playLocal = playLocal;
	}

	@Override
	protected void init() {
		Runnable action = playLocal;
		if (action != null) {
			playLocalButton = addRenderableWidget(Button.builder(Component.translatable("craftsync.play_offline"), b -> action.run())
				.bounds(width / 2 - 80, height / 2 + 34, 160, 20)
				.build());
			updatePlayLocal();
		}
	}

	@Override
	public void tick() {
		ticks++;
		updatePlayLocal();
	}

	/**
	 * Only offered when nothing is moving: not while a newer version is coming down (playing the old copy would split the
	 * world), and not while the last session is still being uploaded from the world folder.
	 */
	private void updatePlayLocal() {
		if (playLocalButton != null) {
			playLocalButton.visible = ticks >= SLOW_TICKS && WorldSync.activity == null && WorldSync.progress < 0 && !WorldSync.finishing;
		}
	}

	@Override
	public boolean shouldCloseOnEsc() {
		return false;
	}

	@Override
	public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float a) {
		super.extractRenderState(graphics, mouseX, mouseY, a);
		int cx = width / 2;
		int cy = height / 2;
		graphics.blitSprite(RenderPipelines.GUI_TEXTURED, CraftSyncClient.SYNCING, cx - 16, cy - 48, 32, 32);
		Component activity = WorldSync.activity;
		graphics.centeredText(font, activity != null ? activity : title, cx, cy - 6, 0xFFFFFFFF);
		float progress = WorldSync.progress;
		if (progress >= 0) {
			int x = cx - 91;
			graphics.fill(x - 1, cy + 9, x + 183, cy + 16, 0xFF000000);
			graphics.fill(x, cy + 10, x + 182, cy + 15, 0xFF3A3A3A);
			graphics.fill(x, cy + 10, x + (int) (182 * Math.min(progress, 1f)), cy + 15, 0xFF5BD75B);
		} else {
			graphics.centeredText(font, LoadingDotsText.get(Util.getMillis()), cx, cy + 10, 0xFFA0A0A0);
		}
	}
}
