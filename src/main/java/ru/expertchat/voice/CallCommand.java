package ru.expertchat.voice;

import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

final class CallCommand implements TabExecutor {
    private static final String PERMISSION = "expertchat.call";
    private static final String ADMIN_PERMISSION = "expertchat.call.admin";
    private static final List<String> ACTIONS = List.of("panel", "group", "chat", "mic", "accept", "decline", "cancel", "invite", "leave", "end",
            "kick", "transfer", "status", "help");
    private final CallService calls;

    CallCommand(CallService calls) {
        this.calls = calls;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        String action = args.length == 0 ? "status" : args[0].toLowerCase(Locale.ROOT);
        if (action.equals("admin")) {
            admin(sender, args);
            return true;
        }
        if (!(sender instanceof Player player)) {
            CallMessages.ONLY_PLAYERS.send(sender);
            return true;
        }
        if (!player.hasPermission(PERMISSION) && !List.of("leave", "end", "cancel", "decline").contains(action)) {
            CallMessages.NO_PERMISSION.send(sender);
            return true;
        }
        String argument = args.length == 2 ? args[1] : null;
        if (args.length > 2 || (argument != null && !List.of("accept", "decline", "cancel", "invite", "kick", "transfer", "player", "chat", "switch", "mic").contains(action))) {
            CallMessages.HELP.send(sender);
            return true;
        }
        switch (action) {
            case "panel" -> calls.panel(player);
            case "mic" -> calls.microphone(player, argument);
            case "switch" -> calls.confirmSwitch(player, argument);
            case "group" -> calls.startGroup(player);
            case "chat" -> {
                if (argument == null) CallMessages.HELP.send(sender);
                else calls.joinConversationCall(player, argument);
            }
            case "accept" -> calls.accept(player, argument);
            case "decline" -> calls.decline(player, argument);
            case "cancel" -> {
                Player target = argument == null ? null : calls.target(player, argument);
                if (argument != null && target == null) {
                    CallMessages.NO_OUTGOING.send(player);
                } else {
                    calls.cancel(player, target);
                }
            }
            case "invite" -> calls.inviteToGroup(player, argument == null ? null : calls.target(player, argument));
            case "leave" -> calls.leave(player);
            case "end" -> calls.end(player);
            case "kick" -> calls.kick(player, argument == null ? null : calls.target(player, argument));
            case "transfer" -> calls.transfer(player, argument == null ? null : calls.target(player, argument));
            case "status" -> calls.status(player);
            case "help" -> CallMessages.HELP.send(sender);
            case "player" -> calls.startPersonal(player, argument == null ? calls.target(player, args[0]) : calls.target(player, argument));
            default -> calls.startPersonal(player, calls.target(player, args[0]));
        }
        return true;
    }

    private void admin(CommandSender sender, String[] args) {
        if (!sender.hasPermission(ADMIN_PERMISSION)) {
            CallMessages.NO_PERMISSION.send(sender);
        } else if (args.length < 2 || args[1].equalsIgnoreCase("status")) {
            calls.adminStatus(sender);
        } else if (args.length == 2 && args[1].equalsIgnoreCase("list")) {
            calls.adminList(sender);
        } else if (args.length == 3) {
            switch (args[1].toLowerCase(Locale.ROOT)) {
                case "join" -> {
                    if (sender instanceof Player player) calls.adminJoin(player, args[2]);
                    else CallMessages.ONLY_PLAYERS.send(sender);
                }
                case "kick" -> calls.adminKick(sender, args[2]);
                case "end" -> calls.adminEnd(sender, args[2]);
                default -> CallMessages.ADMIN_HELP.send(sender);
            }
        } else {
            CallMessages.ADMIN_HELP.send(sender);
        }
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        boolean admin = sender.hasPermission(ADMIN_PERMISSION);
        boolean player = sender instanceof Player && sender.hasPermission(PERMISSION);
        if (args.length == 1) {
            List<String> result = new ArrayList<>();
            if (player) {
                result.addAll(ACTIONS);
                result.addAll(calls.visiblePlayers(sender));
            }
            if (admin) {
                result.add("admin");
            }
            return matches(result, args[0]);
        }
        if (admin && args[0].equalsIgnoreCase("admin")) {
            if (args.length == 2) {
                return matches(List.of("status", "list", "join", "kick", "end"), args[1]);
            }
            if (args.length == 3 && List.of("join", "kick", "end").contains(args[1].toLowerCase(Locale.ROOT))) {
                return matches(calls.adminTargets(args[1].equalsIgnoreCase("kick")), args[2]);
            }
        }
        if (player && args.length == 2 && List.of("player", "invite", "cancel", "kick", "transfer").contains(args[0].toLowerCase(Locale.ROOT))) {
            return matches(calls.visiblePlayers(sender), args[1]);
        }
        if (player && args.length == 2 && args[0].equalsIgnoreCase("mic")) return matches(List.of("on", "off"), args[1]);
        return List.of();
    }

    private static List<String> matches(List<String> options, String prefix) {
        String filter = prefix.toLowerCase(Locale.ROOT);
        return options.stream().filter(value -> value.toLowerCase(Locale.ROOT).startsWith(filter)).distinct().sorted().toList();
    }
}
