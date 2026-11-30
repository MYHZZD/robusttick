package com.robusttick;

import carpet.CarpetExtension;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.BoolArgumentType;
import com.mojang.brigadier.tree.CommandNode;
import net.minecraft.commands.CommandBuildContext;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.server.MinecraftServer;

/**
 * Carpet addon hooks.
 *
 * <p>Carpet calls {@link #registerCommands} after all vanilla commands have been
 * registered, so the existing {@code /tick} node can be extended in place. Adding
 * a new root literal instead would collide with the vanilla node's requirement.
 */
public final class RobustTickExtension implements CarpetExtension {
	@Override
	public void registerCommands(CommandDispatcher<CommandSourceStack> dispatcher, CommandBuildContext buildContext) {
		CommandNode<CommandSourceStack> tick = dispatcher.getRoot().getChild("tick");
		if (tick == null) {
			RobustTickMod.LOGGER.error("The vanilla /tick command is missing; /tick robust was not registered");
			return;
		}

		tick.addChild(Commands.literal("robust")
				.then(Commands.literal("status")
						.executes(context -> RobustTick.status(context.getSource())))
				.then(Commands.argument("enabled", BoolArgumentType.bool())
						.executes(context -> RobustTick.setEnabled(
								context.getSource(),
								BoolArgumentType.getBool(context, "enabled"))))
				.build());
	}

	@Override
	public void onServerLoaded(MinecraftServer server) {
		RobustTick.attach(server);
	}

	@Override
	public void onServerClosed(MinecraftServer server) {
		RobustTick.detach(server);
	}

	@Override
	public void onTick(MinecraftServer server) {
		RobustTick.onServerTick(server);
	}
}
