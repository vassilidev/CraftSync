package io.github.vassilidev.craftsync.client;

import static io.github.vassilidev.craftsync.CraftSync.LOG;
import static io.github.vassilidev.craftsync.client.CraftSyncClient.SYNC;

import com.mojang.blaze3d.Blaze3D;
import io.github.vassilidev.craftsync.github.Account;
import io.github.vassilidev.craftsync.sync.Sync;
import io.github.vassilidev.craftsync.sync.WorldInfo;
import io.github.vassilidev.craftsync.sync.WorldState;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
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
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.worldselection.CreateWorldScreen;
import net.minecraft.client.gui.screens.worldselection.SelectWorldScreen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.storage.LevelStorageSource;
import net.minecraft.world.level.storage.LevelSummary;
import org.jspecify.annotations.Nullable;

/** The CraftSync menu: first-time setup, GitHub login, then every world with what can be done with it. */
final class SyncScreen extends Screen {
	private static final int TEXT_WIDTH = 300;
	private static final int NAME_WIDTH = 150;

	final Screen parent;
	private HeaderAndFooterLayout layout = new HeaderAndFooterLayout(this, 48, 33);
	private @Nullable List<LevelSummary> worlds;
	private @Nullable List<Sync.RemoteWorld> remote;
	private @Nullable Exception remoteError;
	private boolean loadingWorlds;
	private boolean loadingRemote;
	private @Nullable EditBox clientIdField;
	private int ticks;

	SyncScreen(Screen parent) {
		super(Component.translatable("craftsync.title"));
		this.parent = parent;
	}

	@Override
	protected void init() {
		// A new layout on every rebuild: a reused one keeps the old widgets, invisible but still catching clicks.
		layout = new HeaderAndFooterLayout(this, 48, 33);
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
			footer.addChild(Button.builder(Component.translatable("craftsync.logout"), b -> logout()).width(100).build());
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

	/** Worlds on this computer, then worlds on GitHub: each with its state and the actions that make sense for it. */
	private void worldList(LinearLayout column) {
		if (worlds == null) {
			column.addChild(new StringWidget(Component.translatable("craftsync.loading"), font));
			loadWorlds();
			return;
		}
		GridLayout grid = new GridLayout().columnSpacing(8).rowSpacing(6);
		grid.defaultCellSetting().alignVerticallyMiddle();
		GridLayout.RowHelper rows = grid.createRowHelper(3);

		section(rows, "craftsync.section.local", 0);
		if (worlds.isEmpty()) {
			rows.addChild(paragraph(Component.translatable("craftsync.no_worlds").withStyle(ChatFormatting.GRAY), false), 3);
		}
		Set<String> here = new HashSet<>();
		for (LevelSummary world : worlds) {
			localRow(rows, world, here);
		}

		section(rows, "craftsync.section.online", 10);
		if (remoteError != null) {
			rows.addChild(paragraph(SyncFlows.describe(remoteError), false), 3);
			rows.addChild(Button.builder(Component.translatable("craftsync.retry"), b -> {
				remoteError = null;
				rebuildWidgets();
			}).width(100).build(), 3);
		} else if (remote == null) {
			rows.addChild(new StringWidget(Component.translatable("craftsync.online.loading").withStyle(ChatFormatting.GRAY), font), 3);
			loadRemote();
		} else if (remote.isEmpty()) {
			rows.addChild(paragraph(Component.translatable("craftsync.online.empty").withStyle(ChatFormatting.GRAY), false), 3);
		} else {
			for (Sync.RemoteWorld world : remote) {
				remoteRow(rows, world, here.contains(world.branch()));
			}
		}
		column.addChild(grid);
	}

	private void section(GridLayout.RowHelper rows, String key, int gap) {
		rows.addChild(new StringWidget(Component.translatable(key).withStyle(ChatFormatting.YELLOW), font), 3, rows.newCellSettings().paddingTop(gap));
	}

	private void localRow(GridLayout.RowHelper rows, LevelSummary world, Set<String> here) {
		Path dir = minecraft.getLevelSource().getLevelPath(world.getLevelId());
		String name = world.getLevelName();
		WorldState state = WorldState.isSynced(dir) ? WorldState.of(dir) : null;
		String branch = WorldState.knownBranch(dir);
		if (branch != null) {
			here.add(branch);
		}

		rows.addChild(ImageWidget.sprite(16, 16, state != null ? CraftSyncClient.CLOUD : CraftSyncClient.CLOUD_OFF));
		rows.addChild(nameAndStatus(name, SyncFlows.status(state)));

		LinearLayout buttons = LinearLayout.horizontal().spacing(4);
		if (state == null) {
			buttons.addChild(button("craftsync.sync.enable", 100, b -> SyncFlows.runTask(this,
				Component.translatable("craftsync.activity.upload", name), () -> SYNC.enable(dir, name), () -> {
					CraftSyncClient.toast("craftsync.toast.enabled", name);
					refresh();
				})));
		} else {
			buttons.addChild(button("craftsync.send", 62, b -> SyncFlows.send(this, dir, this::refresh)));
			buttons.addChild(button("craftsync.receive", 66, b -> SyncFlows.receive(this, dir, this::refresh)));
			buttons.addChild(button("craftsync.stop", 52, b -> confirmStop(name, dir)));
		}
		if (world.isLocked() || world.isDisabled()) {
			buttons.visitWidgets(widget -> {
				widget.active = false;
				widget.setTooltip(Tooltip.create(Component.translatable("craftsync.sync.locked")));
			});
		}
		rows.addChild(buttons);
	}

	private void remoteRow(GridLayout.RowHelper rows, Sync.RemoteWorld world, boolean here) {
		WorldInfo info = world.info();
		rows.addChild(ImageWidget.sprite(16, 16, CraftSyncClient.CLOUD));
		rows.addChild(nameAndStatus(info.name(), here
			? Component.translatable("craftsync.status.here")
			: Component.translatable("craftsync.status.remote", info.host(), SyncFlows.date(info.time()))));
		rows.addChild(here
			? button("craftsync.copy", 62, b -> SyncFlows.copy(this, world, this::refresh))
			: button("craftsync.get", 100, b -> SyncFlows.download(this, world, this::refresh)));
	}

	private LinearLayout nameAndStatus(String name, Component status) {
		LinearLayout text = LinearLayout.vertical().spacing(2);
		text.addChild(new StringWidget(Component.literal(name), font).setMaxWidth(NAME_WIDTH));
		text.addChild(new StringWidget(status.copy().withStyle(ChatFormatting.GRAY), font).setMaxWidth(NAME_WIDTH));
		return text;
	}

	private Button button(String key, int width, Button.OnPress onPress) {
		return Button.builder(Component.translatable(key), onPress)
			.width(width)
			.tooltip(Tooltip.create(Component.translatable(key + ".tooltip")))
			.build();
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
				rebuildIfShown();
			}, minecraft);
		} catch (Exception e) {
			LOG.warn("Could not list worlds", e);
			worlds = List.of();
		}
	}

	private void loadRemote() {
		if (loadingRemote) {
			return;
		}
		loadingRemote = true;
		SYNC.execute(() -> {
			try {
				List<Sync.RemoteWorld> list = SYNC.remoteWorlds();
				minecraft.execute(() -> {
					remote = list;
					loadingRemote = false;
					rebuildIfShown();
				});
			} catch (Exception e) {
				LOG.warn("Could not list the worlds on GitHub", e);
				minecraft.execute(() -> {
					remoteError = e;
					loadingRemote = false;
					rebuildIfShown();
				});
			}
		});
	}

	private void rebuildIfShown() {
		if (minecraft.gui.screen() == this) {
			rebuildWidgets();
		}
	}

	private void refresh() {
		minecraft.gui.setScreen(new SyncScreen(parent));
	}

	private void confirmStop(String name, Path dir) {
		minecraft.gui.setScreen(new PopupScreen.Builder(this, Component.translatable("craftsync.stop.title", name))
			.addMessage(Component.translatable("craftsync.stop.message"))
			// On the sync thread, behind the last upload of a world just closed, which writes the sync state back.
			.addButton(Component.translatable("craftsync.stop"), p -> SyncFlows.runTask(this,
				Component.translatable("craftsync.stopping", name), () -> WorldState.unlink(dir), this::refresh))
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
			LOG.warn("Logout failed", e);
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
		// Opened from "create a world" because there was none: once one is downloaded, the world list is where to go.
		if (parent instanceof CreateWorldScreen && worlds != null && !worlds.isEmpty()) {
			minecraft.gui.setScreen(new SelectWorldScreen(new TitleScreen()));
		} else {
			minecraft.gui.setScreen(parent);
		}
	}
}
