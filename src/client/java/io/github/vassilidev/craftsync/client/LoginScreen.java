package io.github.vassilidev.craftsync.client;

import com.mojang.blaze3d.Blaze3D;
import io.github.vassilidev.craftsync.github.Account;
import java.net.URI;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.layouts.LinearLayout;
import net.minecraft.client.gui.screens.LoadingDotsText;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Util;
import org.joml.Matrix3x2fStack;
import org.jspecify.annotations.Nullable;

/** GitHub device login: shows the code, opens the page, and waits until the player has approved it. */
final class LoginScreen extends Screen {
	private static final int WHITE = 0xFFFFFFFF;
	private static final int GREY = 0xFFA0A0A0;
	private static final int GREEN = 0xFF5BD75B;

	private final SyncScreen back;
	private volatile Account.@Nullable DeviceCode code;
	private volatile boolean cancelled;
	private boolean started;

	LoginScreen(SyncScreen back) {
		super(Component.translatable("craftsync.login.title"));
		this.back = back;
	}

	@Override
	protected void init() {
		if (!started) {
			started = true;
			start();
		}
		LinearLayout buttons = LinearLayout.horizontal().spacing(8);
		buttons.addChild(Button.builder(Component.translatable("craftsync.login.open"), b -> openPage()).width(110).build());
		buttons.addChild(Button.builder(Component.translatable("craftsync.login.copy"), b -> copyCode()).width(110).build());
		buttons.addChild(Button.builder(CommonComponents.GUI_CANCEL, b -> onClose()).width(80).build());
		buttons.arrangeElements();
		buttons.setPosition((width - buttons.getWidth()) / 2, height / 2 + 48);
		buttons.visitWidgets(this::addRenderableWidget);
	}

	private void start() {
		// Its own thread: waiting for the player to approve can take minutes and must not hold up world uploads.
		Thread.ofPlatform().daemon().name("CraftSync login").start(() -> {
			try {
				Account.DeviceCode c = Account.startLogin();
				code = c;
				minecraft.execute(() -> {
					copyCode();
					openPage();
				});
				if (Account.finishLogin(c, () -> cancelled)) {
					minecraft.execute(() -> minecraft.gui.setScreen(new SyncScreen(back.parent)));
				}
			} catch (Exception e) {
				if (!cancelled) {
					minecraft.execute(() -> SyncFlows.showError(back, e, () -> minecraft.gui.setScreen(new LoginScreen(back))));
				}
			}
		});
	}

	private void openPage() {
		Account.DeviceCode c = code;
		if (c != null) {
			Blaze3D.openUri(URI.create(c.uri()));
		}
	}

	private void copyCode() {
		Account.DeviceCode c = code;
		if (c != null) {
			minecraft.keyboardHandler.setClipboard(c.userCode());
		}
	}

	@Override
	public void onClose() {
		cancelled = true;
		minecraft.gui.setScreen(back);
	}

	@Override
	public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float a) {
		super.extractRenderState(graphics, mouseX, mouseY, a);
		int cx = width / 2;
		int cy = height / 2;
		graphics.centeredText(font, title.copy().withStyle(ChatFormatting.BOLD), cx, cy - 74, WHITE);
		Account.DeviceCode c = code;
		if (c == null) {
			graphics.centeredText(font, LoadingDotsText.get(Util.getMillis()), cx, cy - 10, GREY);
			return;
		}
		int left = cx - 140;
		graphics.text(font, Component.translatable("craftsync.login.step1"), left, cy - 54, WHITE);
		graphics.text(font, Component.translatable("craftsync.login.step2"), left, cy - 40, WHITE);
		Matrix3x2fStack pose = graphics.pose();
		pose.pushMatrix();
		pose.translate(cx, cy - 26);
		pose.scale(3f, 3f);
		graphics.centeredText(font, c.userCode(), 0, 0, GREEN);
		pose.popMatrix();
		graphics.centeredText(font, Component.translatable("craftsync.login.copied"), cx, cy - 2, GREY);
		graphics.text(font, Component.translatable("craftsync.login.step3"), left, cy + 12, WHITE);
		graphics.text(font, Component.translatable("craftsync.login.step4").append(LoadingDotsText.get(Util.getMillis())), left, cy + 26, GREY);
	}
}
