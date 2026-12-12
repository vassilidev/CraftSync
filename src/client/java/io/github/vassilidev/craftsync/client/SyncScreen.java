package io.github.vassilidev.craftsync.client;

import com.mojang.blaze3d.Blaze3D;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.ImageWidget;
import net.minecraft.client.gui.components.MultiLineTextWidget;
import net.minecraft.client.gui.components.PopupScreen;
import net.minecraft.client.gui.components.ScrollableLayout;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.layouts.GridLayout;
import net.minecraft.client.gui.layouts.HeaderAndFooterLayout;
import net.minecraft.client.gui.layouts.LinearLayout;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.storage.LevelStorageSource;
import net.minecraft.world.level.storage.LevelSummary;
import org.jspecify.annotations.Nullable;

/** The CraftSync menu: first-time setup, GitHub login, then the list of worlds with their sync switch. */
final class SyncScreen extends Screen {
	private static final int TEXT_WIDTH = 300;

	final Screen parent;
	private final HeaderAndFooterLayout layout = new HeaderAndFooterLayout(this, 48, 33);
	private @Nullable List<LevelSummary> worlds;
	private boolean loadingWorlds;
	private @Nullable EditBox clientIdField;
	private int ticks;

	SyncScreen(Screen parent) {
		super(Component.translatable("craftsync.title"));
		this.parent = parent;
	}

	@Override
	protected void init() {
		LinearLayout header = layout.addToHeader(LinearLayout.vertical().spacing(4));
		header.defaultCellSetting().alignHorizontallyCenter();
		LinearLayout titleRow = header.addChild(LinearLayout.horizontal().spacing(6));
		titleRow.defaultCellSetting().alignVerticallyMiddle();
		titleRow.addChild(ImageWidget.sprite(16, 16, CraftSyncClient.CLOUD));
		titleRow.addChild(new StringWidget(title.copy().withStyle(ChatFormatting.BOLD), font));
		Component subtitle = Account.connected()
			? Component.translatable("craftsync.subtitle.connected", Account.login())
			: Component.translatable("craftsync.subtitle.disconnected");
		header.addChild(new StringWidget(subtitle.copy().withStyle(ChatFormatting.GRAY), font));

		LinearLayout content = LinearLayout.vertical().spacing(8);
		content.defaultCellSetting().alignHorizontallyCenter();
		clientIdField = null;
		if (!Account.hasClientId()) {
			setupGuide(content);
		} else if (!Account.connected()) {
			loginIntro(content);
		} else {
			worldList(content);
		}
		layout.addToContents(new ScrollableLayout(minecraft, content, layout.getContentHeight()));

		LinearLayout footer = layout.addToFooter(LinearLayout.horizontal().spacing(8));
		if (Account.connected()) {
			footer.addChild(Button.builder(Component.translatable("craftsync.fetch"), b -> minecraft.gui.setScreen(new RemoteWorldsScreen(this)))
				.width(150)
				.tooltip(Tooltip.create(Component.translatable("craftsync.fetch.tooltip")))
				.build());
		}
		footer.addChild(Button.builder(CommonComponents.GUI_DONE, b -> onClose()).width(100).build());

		layout.visitWidgets(this::addRenderableWidget);
		repositionElements();
	}

	private void setupGuide(LinearLayout column) {
		column.addChild(paragraph(Component.translatable("craftsync.setup.intro"), true));
		LinearLayout steps = column.addChild(LinearLayout.vertical().spacing(4));
		for (int i = 1; i <= 3; i++) {
			steps.addChild(paragraph(Component.translatable("craftsync.setup.step" + i).withStyle(ChatFormatting.GRAY), false));
		}
		column.addChild(Button.builder(Component.translatable("craftsync.setup.open"), b -> Blaze3D.openUri(newAppPage())).width(220).build());

		LinearLayout row = column.addChild(LinearLayout.horizontal().spacing(4));
		EditBox field = new EditBox(font, 170, 20, Component.translatable("craftsync.setup.hint"));
		field.setMaxLength(64);
		field.setHint(Component.translatable("craftsync.setup.hint").withStyle(ChatFormatting.DARK_GRAY));
		Button save = Button.builder(Component.translatable("craftsync.setup.save"), b -> saveClientId(field.getValue())).width(70).build();
		field.setResponder(value -> save.active = Account.looksLikeClientId(value));
		field.setValue(pastedClientId());
		save.active = Account.looksLikeClientId(field.getValue());
		row.addChild(field);
		row.addChild(save);
		clientIdField = field;
	}

	private void loginIntro(LinearLayout column) {
		column.addChild(paragraph(Component.translatable("craftsync.login.intro"), true));
		LinearLayout steps = column.addChild(LinearLayout.vertical().spacing(4));
		for (int i = 1; i <= 3; i++) {
			steps.addChild(new StringWidget(Component.translatable("craftsync.intro.step" + i).withStyle(ChatFormatting.GRAY), font));
		}
		column.addChild(Button.builder(Component.translatable("craftsync.login"), b -> minecraft.gui.setScreen(new LoginScreen(this))).width(200).build());
		column.addChild(Button.builder(Component.translatable("craftsync.signup"), b -> Blaze3D.openUri(URI.create("https://github.com/signup"))).width(200).build());
	}

	private void worldList(LinearLayout column) {
		if (worlds == null) {
			column.addChild(new StringWidget(Component.translatable("craftsync.loading"), font));
			loadWorlds();
			return;
		}
		if (worlds.isEmpty()) {
			column.addChild(paragraph(Component.translatable("craftsync.no_worlds"), true));
		} else {
			GridLayout grid = new GridLayout().columnSpacing(8).rowSpacing(4);
			grid.defaultCellSetting().alignVerticallyMiddle();
			GridLayout.RowHelper rows = grid.createRowHelper(4);
			for (LevelSummary world : worlds) {
				addRow(rows, world);
			}
			column.addChild(grid);
		}
		column.addChild(Button.builder(Component.translatable("craftsync.logout"), b -> logout()).width(120).build());
	}

	private void addRow(GridLayout.RowHelper rows, LevelSummary world) {
		Path dir = minecraft.getLevelSource().getLevelPath(world.getLevelId());
		boolean synced = WorldSync.isSynced(dir);
		String name = world.getLevelName();
		rows.addChild(ImageWidget.sprite(16, 16, synced ? CraftSyncClient.CLOUD : CraftSyncClient.CLOUD_OFF));
		rows.addChild(new StringWidget(Component.literal(name), font).setMaxWidth(130));

		Button sync = Button.builder(Component.translatable(synced ? "craftsync.sync.on" : "craftsync.sync.off"), b -> {
				if (synced) {
					confirmStop(name, dir);
				} else {
					SyncFlows.runTask(this, Component.translatable("craftsync.activity.upload", name), () -> WorldSync.enable(dir, name), this::refresh);
				}
			})
			.width(110)
			.tooltip(Tooltip.create(Component.translatable(synced ? "craftsync.sync.on.tooltip" : "craftsync.sync.off.tooltip")))
			.build();
		if (world.isLocked() || world.isDisabled()) {
			sync.active = false;
			sync.setTooltip(Tooltip.create(Component.translatable("craftsync.sync.locked")));
		}
		rows.addChild(sync);

		String copyName = Component.translatable("craftsync.duplicate.suffix", name).getString();
		rows.addChild(Button.builder(Component.translatable("craftsync.duplicate"), b -> SyncFlows.runTask(this,
				Component.translatable("craftsync.activity.copy", name), () -> SyncFlows.copyWorld(world.getLevelId(), copyName), this::refresh))
			.width(70)
			.tooltip(Tooltip.create(Component.translatable("craftsync.duplicate.tooltip")))
			.build());
	}

	private void loadWorlds() {
		if (loadingWorlds) {
			return;
		}
		loadingWorlds = true;
		LevelStorageSource source = minecraft.getLevelSource();
		try {
			source.loadLevelSummaries(source.findLevelCandidates()).thenAcceptAsync(list -> {
				worlds = list.stream().sorted(Comparator.comparingLong(LevelSummary::getLastPlayed).reversed()).toList();
				if (minecraft.gui.screen() == this) {
					rebuildWidgets();
				}
			}, minecraft);
		} catch (Exception e) {
			CraftSyncClient.LOGGER.warn("Could not list worlds", e);
			worlds = List.of();
		}
	}

	private void refresh() {
		minecraft.gui.setScreen(new SyncScreen(parent));
	}

	private void confirmStop(String name, Path dir) {
		minecraft.gui.setScreen(new PopupScreen.Builder(this, Component.translatable("craftsync.stop.title", name))
			.addMessage(Component.translatable("craftsync.stop.message"))
			.addButton(Component.translatable("craftsync.stop"), p -> {
				try {
					WorldSync.unlink(dir);
					refresh();
				} catch (IOException e) {
					SyncFlows.showError(this, e, () -> confirmStop(name, dir));
				}
			})
			.addButton(CommonComponents.GUI_CANCEL, p -> minecraft.gui.setScreen(this))
			.build());
	}

	private void saveClientId(String value) {
		try {
			Account.setClientId(value);
		} catch (IOException e) {
			SyncFlows.showError(this, e, () -> saveClientId(value));
			return;
		}
		minecraft.gui.setScreen(new LoginScreen(this));
	}

	private void logout() {
		try {
			Account.logout();
		} catch (IOException e) {
			CraftSyncClient.LOGGER.warn("Logout failed", e);
		}
		rebuildWidgets();
	}

	private String pastedClientId() {
		String clipboard = minecraft.keyboardHandler.getClipboard().strip();
		return Account.looksLikeClientId(clipboard) ? clipboard : "";
	}

	/** GitHub's "new OAuth app" form; the query fills it in when GitHub honours it, the steps on screen cover the rest. */
	private URI newAppPage() {
		return URI.create("https://github.com/settings/applications/new"
			+ "?oauth_application%5Bname%5D=" + enc(title.getString())
			+ "&oauth_application%5Burl%5D=" + enc("http://localhost")
			+ "&oauth_application%5Bcallback_url%5D=" + enc("http://localhost"));
	}

	private static String enc(String value) {
		return URLEncoder.encode(value, StandardCharsets.UTF_8);
	}

	private MultiLineTextWidget paragraph(Component text, boolean centered) {
		return new MultiLineTextWidget(text, font).setMaxWidth(TEXT_WIDTH).setCentered(centered);
	}

	@Override
	public void tick() {
		// The Client ID is copied in the browser: pick it up as soon as the player comes back to the game.
		if (clientIdField != null && clientIdField.getValue().isEmpty() && ++ticks % 10 == 0) {
			String pasted = pastedClientId();
			if (!pasted.isEmpty()) {
				clientIdField.setValue(pasted);
			}
		}
	}

	@Override
	protected void repositionElements() {
		layout.arrangeElements();
	}

	@Override
	public void onClose() {
		minecraft.gui.setScreen(parent);
	}
}
