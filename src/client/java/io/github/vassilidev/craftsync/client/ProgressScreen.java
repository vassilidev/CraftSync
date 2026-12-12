package io.github.vassilidev.craftsync.client;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.LoadingDotsText;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Util;

final class ProgressScreen extends Screen {
	ProgressScreen(Component title) {
		super(title);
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
