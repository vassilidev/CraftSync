package io.github.vassilidev.craftsync.client;

import static io.github.vassilidev.craftsync.CraftSync.LOG;
import static io.github.vassilidev.craftsync.client.CraftSyncClient.SYNC;

import com.mojang.blaze3d.Blaze3D;
import io.github.vassilidev.craftsync.CraftSync;
import io.github.vassilidev.craftsync.github.Account;
import io.github.vassilidev.craftsync.sync.Sync;
import io.github.vassilidev.craftsync.sync.WorldInfo;
import io.github.vassilidev.craftsync.sync.WorldState;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.ImageWidget;
import net.minecraft.client.gui.components.MultiLineTextWidget;
import net.minecraft.client.gui.components.PopupScreen;
import net.minecraft.client.gui.components.ScrollableLayout;
import net.minecraft.client.gui.components.SpriteIconButton;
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
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.storage.LevelStorageSource;
import net.minecraft.world.level.storage.LevelSummary;
import org.jspecify.annotations.Nullable;

/** The CraftSync menu: first-time setup, GitHub login, then every world with what can be done with it. */
final class SyncScreen extends Screen {
	private static final int TEXT_WIDTH = 300;
	// The name the guide suggested for the player's GitHub app, beside the Client ID it gives.
	private static final Path APP_NAME = FabricLoader.getInstance().getConfigDir().resolve("craftsync-app-name.txt");
	private static final int NAME_WIDTH = 150;

	/** A world's sync state and the branch it had, even with sync stopped. */
	private record Local(@Nullable WorldState state, @Nullable String branch) {}

	final Screen parent;
	private HeaderAndFooterLayout layout = new HeaderAndFooterLayout(this, 48, 33);
	private @Nullable List<LevelSummary> worlds;
	private Map<String, Local> local = Map.of();
	private @Nullable List<Sync.RemoteWorld> remote;
	private @Nullable Exception remoteError;
	private boolean loadingWorlds;
	private boolean loadingRemote;
	private @Nullable EditBox clientIdField;
	private int ticks;
	private int nameWidth = NAME_WIDTH;

	SyncScreen(Screen parent) {
		super(Component.translatable("craftsync.title"));
		this.parent = parent;
	}

	@Override
	protected void init() {
		// A new layout on every rebuild: a reused one keeps the old widgets, invisible but still catching clicks.
		layout = new HeaderAndFooterLayout(this, 48, 33);
		// Icon, gaps, the widest buttons and the scroll bar: on a narrow screen a long name is cut, never the buttons.
		nameWidth = Math.clamp(width - 262, 60, NAME_WIDTH);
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
		// A second computer only needs the Client ID of the app made on the first one.
		column.addChild(paragraph(Component.translatable("craftsync.setup.other").withStyle(ChatFormatting.YELLOW), true));
		column.addChild(Button.builder(Component.translatable("craftsync.setup.find"), b -> Blaze3D.openUri(URI.create("https://github.com/settings/apps"))).width(220).build());
		column.addChild(Button.builder(Component.translatable("craftsync.setup.tutorial"), b -> Blaze3D.openUri(tutorialPage())).width(220).build());
		column.addChild(paragraph(Component.translatable("craftsync.setup.step1").withStyle(ChatFormatting.GRAY), false));
		column.addChild(Button.builder(Component.translatable("craftsync.setup.repo"), b -> Blaze3D.openUri(newRepoPage())).width(220).build());
		column.addChild(paragraph(Component.translatable("craftsync.setup.step2").withStyle(ChatFormatting.GRAY), false));
		column.addChild(Button.builder(Component.translatable("craftsync.setup.open"), b -> Blaze3D.openUri(newAppPage())).width(220).build());
		column.addChild(paragraph(Component.translatable("craftsync.setup.step3").withStyle(ChatFormatting.GRAY), false));
		column.addChild(paragraph(Component.translatable("craftsync.setup.step4").withStyle(ChatFormatting.GRAY), false));
		column.addChild(Button.builder(Component.translatable("craftsync.setup.install"), b -> Blaze3D.openUri(installPage())).width(220).build());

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
		// Two columns only: Minecraft's grid gives a cell spanning several columns an equal share of each, so a long line
		// spanning a narrow icon column would widen it and push the buttons off the screen.
		GridLayout.RowHelper rows = grid.createRowHelper(2);

		section(rows, "craftsync.section.local", 0);
		if (worlds.isEmpty()) {
			rows.addChild(note(Component.translatable("craftsync.no_worlds").withStyle(ChatFormatting.GRAY)), 2);
		}
		Set<String> here = new HashSet<>();
		for (LevelSummary world : worlds) {
			localRow(rows, world, here);
		}

		section(rows, "craftsync.section.online", 10);
		if (remoteError != null) {
			rows.addChild(note(SyncFlows.describe(remoteError)), 2);
			rows.addChild(Button.builder(Component.translatable("craftsync.retry"), b -> {
				remoteError = null;
				rebuildWidgets();
			}).width(100).build(), 2);
		} else if (remote == null) {
			rows.addChild(note(Component.translatable("craftsync.online.loading").withStyle(ChatFormatting.GRAY)), 2);
			loadRemote();
		} else if (remote.isEmpty()) {
			rows.addChild(note(Component.translatable("craftsync.online.empty").withStyle(ChatFormatting.GRAY)), 2);
		} else {
			for (Sync.RemoteWorld world : remote) {
				remoteRow(rows, world, here.contains(world.branch()));
			}
		}
		column.addChild(grid);
	}

	private void section(GridLayout.RowHelper rows, String key, int gap) {
		rows.addChild(new StringWidget(Component.translatable(key).withStyle(ChatFormatting.YELLOW), font), 2, rows.newCellSettings().paddingTop(gap));
	}

	private void localRow(GridLayout.RowHelper rows, LevelSummary world, Set<String> here) {
		Path dir = minecraft.getLevelSource().getLevelPath(world.getLevelId());
		String name = world.getLevelName();
		Local read = local.getOrDefault(world.getLevelId(), new Local(null, null));
		WorldState state = read.state();
		if (read.branch() != null) {
			here.add(read.branch());
		}

		rows.addChild(world(state != null ? CraftSyncClient.CLOUD : CraftSyncClient.CLOUD_OFF, name, SyncFlows.status(state)));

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
			if (state.uploaded()) {
				buttons.addChild(SpriteIconButton.builder(Component.translatable("craftsync.history"), b -> minecraft.gui.setScreen(new HistoryScreen(this, dir, name)), true)
					.sprite(CraftSyncClient.HISTORY, 16, 16)
					.width(20)
					.tooltip(Component.translatable("craftsync.history.tooltip"))
					.build());
			}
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
		rows.addChild(world(CraftSyncClient.CLOUD, info.name(), here
			? Component.translatable("craftsync.status.here")
			: Component.translatable("craftsync.status.remote", info.host(), SyncFlows.date(info.time()))));
		rows.addChild(here
			? button("craftsync.copy", 62, b -> SyncFlows.copy(this, world, this::refresh))
			: button("craftsync.get", 100, b -> SyncFlows.download(this, world, this::refresh)));
	}

	private LinearLayout world(Identifier icon, String name, Component status) {
		LinearLayout row = LinearLayout.horizontal().spacing(8);
		row.defaultCellSetting().alignVerticallyMiddle();
		row.addChild(ImageWidget.sprite(16, 16, icon));
		LinearLayout text = row.addChild(LinearLayout.vertical().spacing(2));
		text.addChild(new StringWidget(Component.literal(name), font).setMaxWidth(nameWidth));
		text.addChild(new StringWidget(status.copy().withStyle(ChatFormatting.GRAY), font).setMaxWidth(nameWidth));
		return row;
	}

	/** No wider than the world column, which it would otherwise widen (see worldList). */
	private MultiLineTextWidget note(Component text) {
		return new MultiLineTextWidget(text, font).setMaxWidth(Math.min(TEXT_WIDTH, 2 * (24 + nameWidth)));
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
			source.loadLevelSummaries(source.findLevelCandidates()).thenApplyAsync(list -> {
				// Read here, off the render thread: the state of a big world lists thousands of files.
				Map<String, Local> read = new HashMap<>();
				for (LevelSummary world : list) {
					Path dir = source.getLevelPath(world.getLevelId());
					read.put(world.getLevelId(), new Local(WorldState.of(dir), WorldState.knownBranch(dir)));
				}
				return Map.entry(list, read);
			}, Thread::startVirtualThread).thenAcceptAsync(loaded -> {
				local = loaded.getValue();
				worlds = loaded.getKey().stream().sorted(Comparator.comparingLong(LevelSummary::getLastPlayed).reversed()).toList();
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

	/** The mod has no secret to revoke the login with: only the player can, on GitHub, so the popup takes them there. */
	private void logout() {
		URI revoke = URI.create("https://github.com/settings/apps/authorizations");
		try {
			Account.logout();
		} catch (IOException e) {
			LOG.warn("Logout failed", e);
		}
		minecraft.gui.setScreen(new PopupScreen.Builder(this, Component.translatable("craftsync.logout.title"))
			.setWidth(320)
			.addMessage(Component.translatable("craftsync.logout.message"))
			.addButton(Component.translatable("craftsync.logout.revoke"), p -> {
				Blaze3D.openUri(revoke);
				minecraft.gui.setScreen(this);
			})
			.addButton(CommonComponents.GUI_DONE, p -> minecraft.gui.setScreen(this))
			.build());
	}

	private String pastedClientId() {
		String clipboard = minecraft.keyboardHandler.getClipboard().strip();
		return Account.looksLikeClientId(clipboard) ? clipboard : "";
	}

	/** GitHub's "new repository" form, filled in: the player only has to confirm. */
	private static URI newRepoPage() {
		return URI.create("https://github.com/new?owner=%40me&name=craftsync-worlds&visibility=private"
			+ "&description=" + enc("Minecraft worlds synced by CraftSync"));
	}

	/**
	 * GitHub's "new GitHub App" form, filled in: only this account can install it, and it may only read and write the
	 * files of the repositories it is installed on.
	 */
	private static URI newAppPage() {
		return URI.create("https://github.com/settings/apps/new?name=" + enc(appName())
			+ "&url=" + enc("https://modrinth.com/mod/craftsync") + "&public=false&contents=write"
			// Not in GitHub's list of parameters, but it ticks the box; without the first, the webhook box blocks the form.
			+ "&webhook_active=false&device_flow_enabled=true");
	}

	/**
	 * The app's installation page, found from the name the guide suggested; the list of the player's apps if it isn't known.
	 * A guess: GitHub only tells an app's final name to one made from a manifest, which can't turn device flow on. The setup
	 * guide covers a name changed on GitHub.
	 */
	private static URI installPage() {
		return Files.exists(APP_NAME)
			? URI.create("https://github.com/apps/" + appName().toLowerCase(Locale.ROOT).replace(' ', '-') + "/installations/new")
			: URI.create("https://github.com/settings/apps");
	}

	/** App names are unique across GitHub, hence the random end; kept so that the install button finds the same app. */
	private static String appName() {
		try {
			if (Files.exists(APP_NAME)) {
				return Files.readString(APP_NAME).strip();
			}
			String name = "CraftSync " + HexFormat.of().toHexDigits(new Random().nextInt()).substring(0, 6);
			Files.writeString(APP_NAME, name);
			return name;
		} catch (IOException e) {
			LOG.warn("Could not keep the GitHub app name", e);
			return "CraftSync " + HexFormat.of().toHexDigits(new Random().nextInt()).substring(0, 6);
		}
	}

	/** The illustrated setup guide on the mod's website, in French for a game in French; the mod's page for a build without one. */
	private URI tutorialPage() {
		String language = minecraft.options.languageCode.startsWith("fr") ? "fr/" : "";
		return URI.create(FabricLoader.getInstance().getModContainer(CraftSync.MOD_ID)
			.flatMap(mod -> mod.getMetadata().getContact().get("homepage"))
			.map(home -> (home.endsWith("/") ? home : home + "/") + language + "setup.html")
			.orElse("https://modrinth.com/mod/craftsync"));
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
