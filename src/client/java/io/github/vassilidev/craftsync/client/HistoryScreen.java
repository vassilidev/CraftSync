package io.github.vassilidev.craftsync.client;

import static io.github.vassilidev.craftsync.CraftSync.LOG;
import static io.github.vassilidev.craftsync.client.CraftSyncClient.SYNC;

import io.github.vassilidev.craftsync.sync.Sync;
import java.nio.file.Path;
import java.util.List;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.ImageWidget;
import net.minecraft.client.gui.components.MultiLineTextWidget;
import net.minecraft.client.gui.components.PopupScreen;
import net.minecraft.client.gui.components.ScrollableLayout;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.layouts.GridLayout;
import net.minecraft.client.gui.layouts.HeaderAndFooterLayout;
import net.minecraft.client.gui.layouts.LinearLayout;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import org.jspecify.annotations.Nullable;

/** The versions of a world online, one per play session: any of them can be brought back, on every computer. */
final class HistoryScreen extends Screen {
	private static final int TEXT_WIDTH = 300;

	private final SyncScreen parent;
	private final Path world;
	private final String name;
	private HeaderAndFooterLayout layout = new HeaderAndFooterLayout(this, 48, 33);
	private @Nullable List<Sync.Version> versions;
	private @Nullable Exception error;
	private boolean loading;

	HistoryScreen(SyncScreen parent, Path world, String name) {
		super(Component.translatable("craftsync.history.title", name));
		this.parent = parent;
		this.world = world;
		this.name = name;
	}

	@Override
	protected void init() {
		layout = new HeaderAndFooterLayout(this, 48, 33);
		LinearLayout header = layout.addToHeader(LinearLayout.vertical().spacing(4));
		header.defaultCellSetting().alignHorizontallyCenter();
		LinearLayout titleRow = header.addChild(LinearLayout.horizontal().spacing(6));
		titleRow.defaultCellSetting().alignVerticallyMiddle();
		titleRow.addChild(ImageWidget.sprite(16, 16, CraftSyncClient.HISTORY));
		titleRow.addChild(new StringWidget(title.copy().withStyle(ChatFormatting.BOLD), font));
		header.addChild(new StringWidget(Component.translatable("craftsync.history.subtitle").withStyle(ChatFormatting.GRAY), font));

		LinearLayout content = LinearLayout.vertical().spacing(8);
		content.defaultCellSetting().alignHorizontallyCenter();
		if (error != null) {
			content.addChild(new MultiLineTextWidget(SyncFlows.describe(error), font).setMaxWidth(TEXT_WIDTH).setCentered(true));
			content.addChild(Button.builder(Component.translatable("craftsync.retry"), b -> {
				error = null;
				rebuildWidgets();
			}).width(100).build());
		} else if (versions == null) {
			content.addChild(new StringWidget(Component.translatable("craftsync.loading").withStyle(ChatFormatting.GRAY), font));
			load();
		} else {
			content.addChild(list(versions));
		}
		layout.addToContents(new ScrollableLayout(minecraft, content, layout.getContentHeight()));
		layout.addToFooter(Button.builder(CommonComponents.GUI_BACK, b -> onClose()).width(200).build());
		layout.visitWidgets(this::addRenderableWidget);
		repositionElements();
	}

	private GridLayout list(List<Sync.Version> list) {
		GridLayout grid = new GridLayout().columnSpacing(12).rowSpacing(6);
		grid.defaultCellSetting().alignVerticallyMiddle();
		GridLayout.RowHelper rows = grid.createRowHelper(2);
		for (int i = 0; i < list.size(); i++) {
			Sync.Version version = list.get(i);
			LinearLayout text = LinearLayout.vertical().spacing(2);
			text.addChild(new StringWidget(Component.literal(SyncFlows.date(version.time())), font));
			Component where = version.restored()
				? Component.translatable("craftsync.history.restored", version.host())
				: Component.translatable("craftsync.history.played", version.host());
			text.addChild(new StringWidget(where.copy().withStyle(ChatFormatting.GRAY), font).setMaxWidth(180));
			rows.addChild(text);
			if (i == 0) {
				rows.addChild(new StringWidget(Component.translatable("craftsync.history.latest").withStyle(ChatFormatting.GREEN), font),
					rows.newCellSettings().alignHorizontallyCenter());
			} else {
				rows.addChild(Button.builder(Component.translatable("craftsync.history.restore"), b -> confirm(version)).width(100).build());
			}
		}
		return grid;
	}

	private void load() {
		if (loading) {
			return;
		}
		loading = true;
		SYNC.execute(() -> {
			try {
				List<Sync.Version> list = SYNC.versions(world);
				minecraft.execute(() -> {
					versions = list;
					loading = false;
					rebuildIfShown();
				});
			} catch (Exception e) {
				LOG.warn("Could not list the versions of {}", name, e);
				minecraft.execute(() -> {
					error = e;
					loading = false;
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

	private void confirm(Sync.Version version) {
		minecraft.gui.setScreen(new PopupScreen.Builder(this, Component.translatable("craftsync.history.confirm.title"))
			.setWidth(340)
			.addMessage(Component.translatable("craftsync.history.confirm.message", name, SyncFlows.date(version.time()), version.host()))
			.addButton(Component.translatable("craftsync.history.restore"), p -> SyncFlows.runTask(this,
				Component.translatable("craftsync.activity.restore", name), () -> SYNC.restore(world, version), () -> {
					CraftSyncClient.toast("craftsync.toast.restored", name, SyncFlows.date(version.time()));
					minecraft.gui.setScreen(new SyncScreen(parent.parent));
				}))
			.addButton(CommonComponents.GUI_CANCEL, p -> minecraft.gui.setScreen(this))
			.build());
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
