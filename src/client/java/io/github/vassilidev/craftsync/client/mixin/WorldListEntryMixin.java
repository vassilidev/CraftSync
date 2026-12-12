package io.github.vassilidev.craftsync.client.mixin;

import io.github.vassilidev.craftsync.client.CraftSyncClient;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.worldselection.WorldSelectionList;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(WorldSelectionList.WorldListEntry.class)
abstract class WorldListEntryMixin {
	@Inject(method = "extractContent", at = @At("TAIL"))
	private void craftsync$cloudBadge(GuiGraphicsExtractor graphics, int mouseX, int mouseY, boolean hovered, float a, CallbackInfo ci) {
		WorldSelectionList.WorldListEntry self = (WorldSelectionList.WorldListEntry) (Object) this;
		Identifier badge = CraftSyncClient.badge(self.getLevelSummary().getLevelId());
		if (badge != null) {
			graphics.blitSprite(RenderPipelines.GUI_TEXTURED, badge, self.getContentRight() - 18, self.getContentY() + 2, 16, 16);
		}
	}
}
