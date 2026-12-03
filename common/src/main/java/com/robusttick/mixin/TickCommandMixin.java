package com.robusttick.mixin;

import com.robusttick.RobustTick;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;
import net.minecraft.server.commands.TickCommand;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Blocks {@code /tick step} while robust mode is on.
 *
 * <p>A single step advances the server one tick without opening a round, so the
 * client never runs that tick and the recording is missing one frame. Freeze
 * and unfreeze remain available; only the step command is refused, and the
 * refusal is explained in chat instead of silently doing nothing.
 */
@Mixin(TickCommand.class)
public abstract class TickCommandMixin {
	private static final String STEP_BLOCKED =
			"Robust tick is on: /tick step would advance the server without a client tick and leave a "
					+ "gap in the recording. Run /tick robust false first.";

	@Inject(method = "step", at = @At("HEAD"), cancellable = true)
	private static void robusttick$blockStep(CommandSourceStack source, int time,
			CallbackInfoReturnable<Integer> callback) {
		if (RobustTick.isEnabled(source.getServer())) {
			source.sendFailure(Component.translatableWithFallback(
					"robusttick.command.step_blocked", STEP_BLOCKED));
			callback.setReturnValue(0);
		}
	}
}
