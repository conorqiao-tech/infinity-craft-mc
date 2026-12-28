package dev.convergence;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.tree.RootCommandNode;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.ParseContext;
import net.minecraft.commands.ServerPlayerSuggestionContext;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

/** Captures the live registration dispatcher and runs GameTest commands through MC 26.4.1 ParseBox. */
public final class GameTestCommands implements ModInitializer {
    private static volatile CommandDispatcher<CommandSourceStack> registered;

    @Override
    public void onInitialize() {
        CommandRegistrationCallback.EVENT.register((dispatcher, access, environment) -> registered = dispatcher);
    }

    static CommandDispatcher<CommandSourceStack> dispatcher(MinecraftServer server) {
        Objects.requireNonNull(server, "server");
        CommandDispatcher<CommandSourceStack> current = registered;
        if (current == null) {
            throw new IllegalStateException("Command dispatcher was not captured during registration");
        }
        return current;
    }

    static RootCommandNode<CommandSourceStack> root(MinecraftServer server) {
        return dispatcher(server).getRoot();
    }

    static int execute(MinecraftServer server, String command, CommandSourceStack source) throws CommandSyntaxException {
        Objects.requireNonNull(server, "server");
        var chain = server.getCommands().parseBox().parse(command, ParseContext.of(source)).unpack();
        return chain.executeAll(source, (ctx, ok, value) -> {});
    }

    static CompletableFuture<Suggestions> suggestions(MinecraftServer server, ServerPlayer player, String input) {
        Objects.requireNonNull(server, "server");
        Objects.requireNonNull(player, "player");
        return server.getCommands().suggestionBox()
            .parse(input, new ServerPlayerSuggestionContext(player))
            .computeSuggestions();
    }
}
