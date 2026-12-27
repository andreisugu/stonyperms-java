package dev.stonyperms.velocity;

import com.velocitypowered.api.command.SimpleCommand;
import com.velocitypowered.api.proxy.ConsoleCommandSource;
import dev.stonyperms.core.cmd.CommandHandler;

import java.util.List;
import java.util.function.Supplier;

/**
 * Velocity {@link SimpleCommand} registering {@code /spv}, {@code /stonypermsvelocity},
 * {@code /sp}, {@code /perm}, and {@code /perms} (intentionally leaving {@code /stonyperms}
 * free to pass through to backend game servers) and forwarding execution and tab-completion
 * to {@link CommandHandler}.
 */
final class VelocityCommand implements SimpleCommand {

    private final Supplier<CommandHandler> handlerSupplier;

    VelocityCommand(Supplier<CommandHandler> handlerSupplier) {
        this.handlerSupplier = handlerSupplier;
    }

    @Override
    public void execute(Invocation invocation) {
        CommandHandler handler = handlerSupplier.get();
        if (handler == null) {
            return;
        }
        handler.execute(invocation.source(), invocation.alias(), invocation.arguments());
    }

    @Override
    public List<String> suggest(Invocation invocation) {
        CommandHandler handler = handlerSupplier.get();
        if (handler == null) {
            return List.of();
        }
        String[] args = invocation.arguments();
        if (args.length == 0) {
            args = new String[]{""};
        }
        return handler.tabComplete(invocation.source(), args);
    }

    @Override
    public boolean hasPermission(Invocation invocation) {
        var source = invocation.source();
        if (source instanceof ConsoleCommandSource) {
            return true;
        }
        return source.hasPermission("stonyperms.admin")
                || source.hasPermission("stonyperms.write")
                || source.hasPermission("stonyperms.*");
    }
}
