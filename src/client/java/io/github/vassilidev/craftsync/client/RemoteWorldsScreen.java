package io.github.vassilidev.craftsync.client;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.ImageWidget;
import net.minecraft.client.gui.components.MultiLineTextWidget;
import net.minecraft.client.gui.components.ScrollableLayout;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.layouts.GridLayout;
import net.minecraft.client.gui.layouts.HeaderAndFooterLayout;
import net.minecraft.client.gui.layouts.LinearLayout;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.worldselection.SelectWorldScreen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FileUtil;
import org.jspecify.annotations.Nullable;

/** Worlds that exist on GitHub but not on this computer yet. */
final class RemoteWorldsScreen extends Screen {
	private final Screen back;
	private final HeaderAndFooterLayout layout = new HeaderAndFooterLayout(this, 33, 33);
	private @Nullable List<WorldSync.RemoteWorld> worlds;
	private @Nullable Exception error;
	private boolean loading;

	RemoteWorldsScreen(Screen back) {
		super(Component.translatable("craftsync.fetch.title"));
		this.back = back;
	}

	@Override
	protected void init() {
		layout.addTitleHeader(title, font);
		LinearLayout column = LinearLayout.vertical().spacing(8);
		column.defaultCellSetting().alignHorizontallyCenter();
		if (error != null) {
			column.addChild(new MultiLineTextWidget(SyncFlows.describe(error), font).setMaxWidth(280).setCentered(true));
			column.addChild(Button.builder(Component.translatable("craftsync.retry"), b -> {
				error = null;
				rebuildWidgets();
			}).width(120).build());
		} else if (worlds == null) {
			column.addChild(new StringWidget(Component.translatable("craftsync.fetch.loading"), font));
			load();
		} else if (worlds.isEmpty()) {
			column.addChild(new MultiLineTextWidget(Component.translatable("craftsync.fetch.empty"), font).setMaxWidth(280).setCentered(true));
		} else {
			GridLayout grid = new GridLayout().columnSpacing(8).rowSpacing(6);
			grid.defaultCellSetting().alignVerticallyMiddle();
			GridLayout.RowHelper rows = grid.createRowHelper(3);
			for (WorldSync.RemoteWorld world : worlds) {
				rows.addChild(ImageWidget.sprite(16, 16, CraftSyncClient.CLOUD));
				LinearLayout text = LinearLayout.vertical().spacing(2);
				text.addChild(new StringWidget(Component.literal(world.info().name()), font).setMaxWidth(170));
				Component played = Component.translatable("craftsync.fetch.played", world.info().host(), SyncFlows.date(world.info().time()));
				text.addChild(new StringWidget(played.copy().withStyle(ChatFormatting.GRAY), font).setMaxWidth(170));
				rows.addChild(text);
				rows.addChild(Button.builder(Component.translatable("craftsync.fetch.get"), b -> get(world)).width(80).build());
			}
			column.addChild(grid);
		}
		layout.addToContents(new ScrollableLayout(minecraft, column, layout.getContentHeight()));
		layout.addToFooter(Button.builder(CommonComponents.GUI_BACK, b -> onClose()).width(150).build());
		layout.visitWidgets(this::addRenderableWidget);
		repositionElements();
	}

	private void load() {
		if (loading) {
			return;
		}
		loading = true;
		Path saves = minecraft.getLevelSource().getBaseDir();
		WorldSync.IO.execute(() -> {
			try {
				Set<String> known;
				try (Stream<Path> dirs = Files.isDirectory(saves) ? Files.list(saves) : Stream.empty()) {
					known = dirs.map(WorldSync::state).filter(Objects::nonNull).map(state -> state.branch).collect(Collectors.toSet());
				}
				List<WorldSync.RemoteWorld> list = WorldSync.remoteWorlds(known);
				minecraft.execute(() -> {
					worlds = list;
					loading = false;
					rebuildWidgets();
				});
			} catch (Exception e) {
				CraftSyncClient.LOGGER.warn("Could not list remote worlds", e);
				minecraft.execute(() -> {
					error = e;
					loading = false;
					rebuildWidgets();
				});
			}
		});
	}

	private void get(WorldSync.RemoteWorld world) {
		Path saves = minecraft.getLevelSource().getBaseDir();
		SyncFlows.runTask(this, Component.translatable("craftsync.activity.download", world.info().name()), () -> {
			Files.createDirectories(saves);
			String id = FileUtil.findAvailableName(saves, world.info().name(), "");
			WorldSync.clone(saves.resolve(id), world);
		}, () -> minecraft.gui.setScreen(new SelectWorldScreen(new TitleScreen())));
	}

	@Override
	protected void repositionElements() {
		layout.arrangeElements();
	}

	@Override
	public void onClose() {
		minecraft.gui.setScreen(back);
	}
}
