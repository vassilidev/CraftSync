package io.github.vassilidev.craftsync.client.mixin;

import io.github.vassilidev.craftsync.client.CraftSyncClient;
import net.minecraft.client.gui.screens.worldselection.WorldOpenFlows;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(WorldOpenFlows.class)
abstract class WorldOpenFlowsMixin {
	@Inject(method = "openWorld", at = @At("HEAD"), cancellable = true)
	private void craftsync$syncBeforeOpen(String levelId, Runnable onCancel, CallbackInfo ci) {
		if (CraftSyncClient.interceptOpen((WorldOpenFlows) (Object) this, levelId, onCancel)) {
			ci.cancel();
		}
	}
}
