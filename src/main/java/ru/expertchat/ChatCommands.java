package ru.expertchat;

import io.papermc.paper.command.brigadier.BasicCommand;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.command.TabExecutor;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import ru.expertchat.ChatModel.Message;
import ru.expertchat.ChatModel.Mode;
import ru.expertchat.ChatModel.Penalty;
import ru.expertchat.ChatModel.Report;
import ru.expertchat.api.ExpertChatApi.CardType;
import ru.expertchat.api.ExpertChatApi.Channel;
import ru.expertchat.api.ExpertChatApi.Content;
import ru.expertchat.api.ExpertChatApi.Restriction;
import ru.expertchat.media.MediaService;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

final class ChatCommands implements TabExecutor, Listener {
    private static final List<String> COMMANDS = List.of("expertchat", "chat", "ecmsg", "ecreply", "ecignore", "showitem", "showinv", "showender");
    private static final List<String> PLAY = List.of("local", "global", "toggle", "channel", "settings", "history", "send",
            "answer", "edit", "delete", "react", "pin", "report", "sticker", "stickers", "attachment", "space");
    private static final List<String> SPACE_ACTIONS = List.of("create", "group", "invite", "accept", "decline", "leave", "rename", "kick", "moderator", "transfer", "delete");
    private static final Set<String> SWITCHES = Set.of("mentions", "notifications", "calls", "groupcalls", "localspy", "socialspy");
    private static final Set<String> REACTIONS = Set.of("👍", "👎", "❤️", "😂", "🎉", "🔥", "😮", "😢", "+1", "-1");
    private final ExpertChatPlugin plugin;
    private final ChatService chat;
    private final MediaService media;
    private final Map<String, PluginCommand> delegates = new HashMap<>();
    private record AttachmentDestination(Player peer, String caption) {}

    ChatCommands(ExpertChatPlugin plugin, ChatService chat, MediaService media) {
        this.plugin = plugin;
        this.chat = chat;
        this.media = media;
    }

    void install() {
        for (String name : COMMANDS) {
            PluginCommand command = java.util.Objects.requireNonNull(plugin.getCommand(name));
            command.setExecutor(this);
            command.setTabCompleter(this);
            delegates.put(name, command);
        }
        plugin.getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, event -> installAliases(event.registrar()));
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void redirectLegacyPrivateMessage(PlayerCommandPreprocessEvent event) {
        if (!chat.config().settings().getBoolean("aliases.exclusive-private")) return;
        String[] tokens = event.getMessage().substring(1).stripLeading().split("\\s+");
        String label = lower(tokens[0]);
        int argumentsStart = 1;
        if (label.equals("cmi") || label.equals("cmi:cmi") || label.equals("essentials:essentials")) {
            if (tokens.length < 2) return;
            label = lower(tokens[1]);
            argumentsStart = 2;
        } else if (label.startsWith("minecraft:") || label.startsWith("cmi:") || label.startsWith("essentials:")) {
            label = label.substring(label.indexOf(':') + 1);
        } else {
            return;
        }
        String target = switch (label) {
            case "msg", "tell", "w", "m", "pm", "message", "whisper" -> "ecmsg";
            case "reply", "r" -> "ecreply";
            default -> null;
        };
        if (target == null) return;
        event.setCancelled(true);
        delegates.get(target).execute(event.getPlayer(), target, Arrays.copyOfRange(tokens, argumentsStart, tokens.length));
    }

    private void installAliases(Commands registrar) {
        var config = chat.config().settings();
        boolean override = config.getBoolean("aliases.override-existing");
        if (config.getBoolean("aliases.msg")) {
            aliases(registrar, "ecmsg", "ecmsg", "", List.of("msg"), override);
        }
        if (config.getBoolean("aliases.reply")) {
            aliases(registrar, "ecreply", "ecreply", "", List.of("reply", "r"), override);
        }
        if (config.getBoolean("aliases.mute")) {
            aliases(registrar, "ecmute", "expertchat", "mute", List.of("mute"), override);
        }
    }

    private void aliases(Commands registrar, String canonical, String target, String prepend, List<String> names, boolean override) {
        PluginCommand delegate = java.util.Objects.requireNonNull(delegates.get(target));
        BasicCommand basic = new BasicCommand() {
            @Override public void execute(CommandSourceStack source, String[] arguments) {
                delegate.execute(source.getSender(), canonical, prefix(prepend, arguments));
            }

            @Override public Collection<String> suggest(CommandSourceStack source, String[] arguments) {
                return delegate.tabComplete(source.getSender(), canonical, prefix(prepend, arguments));
            }

            @Override public String permission() {
                return prepend.equals("mute") ? "expertchat.moderate" : "expertchat.use";
            }
        };
        registrar.register(canonical, delegate.getDescription(), override ? List.of() : names, basic);
        if (override) {
            names.forEach(name -> registrar.register(name, delegate.getDescription(), basic));
        }
    }

    private static String[] prefix(String extra, String[] args) {
        if (extra.isEmpty()) {
            return args;
        }
        String[] result = new String[args.length + 1];
        result[0] = extra;
        System.arraycopy(args, 0, result, 1, args.length);
        return result;
    }

    @Override public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        try {
            if (command.getName().equals("expertchat") && args.length != 0 && admin(sender, args)) {
                return true;
            }
            if (!(sender instanceof Player player)) {
                tell(sender, "player-only");
                return true;
            }
            if (!chat.ready(player)) {
                return true;
            }
            switch (command.getName()) {
                case "expertchat" -> {
                    if (args.length == 2 && args[0].equalsIgnoreCase("card")) {
                        openCard(player, UUID.fromString(args[1]));
                    } else if (args.length == 0) {
                        if (!plugin.openBridge(player)) {
                            menu(player);
                        }
                    } else {
                        menu(player);
                    }
                }
                case "chat" -> chat(player, args);
                case "ecmsg" -> {
                    require(args, 2, "/msg <player> <message>");
                    Player peer = online(player, args[0]);
                    if (peer != null) {
                        observe(player, chat.text(player, peer, tail(args, 1), null));
                    }
                }
                case "ecreply" -> {
                    require(args, 1, "/reply <message>");
                    UUID peer = chat.reply(player);
                    if (peer == null) {
                        tell(player, "no-reply");
                    } else {
                        Player target = Bukkit.getPlayer(peer);
                        if (target == null || !chat.visible(player, target)) {
                            tell(player, "not-found");
                        } else {
                            observe(player, chat.text(player, target, tail(args, 0), null));
                        }
                    }
                }
                case "ecignore" -> {
                    require(args, 1, "/ignore <player>");
                    resolve(player, args[0], target -> chat.toggleIgnore(player, target, args[0]));
                }
                case "showitem" -> show(player, CardType.ITEM);
                case "showinv" -> show(player, CardType.INVENTORY);
                case "showender" -> show(player, CardType.ENDER);
                default -> throw new IllegalArgumentException("Unknown command");
            }
        } catch (IllegalArgumentException invalid) {
            sender.sendMessage(Component.text(invalid.getMessage() == null ? "Invalid arguments" : invalid.getMessage(), NamedTextColor.YELLOW));
        }
        return true;
    }

    private void chat(Player player, String[] args) {
        if (args.length == 0) {
            menu(player);
            return;
        }
        String action = lower(args[0]);
        switch (action) {
            case "local" -> chat.select(player, chat.config().defaultChannel());
            case "global" -> chat.select(player, chat.config().globalChannel());
            case "toggle" -> chat.select(player, chat.selected(player).id().equals(chat.config().globalChannel())
                    ? chat.config().defaultChannel() : chat.config().globalChannel());
            case "channel" -> {
                require(args, 2, "/chat channel <name>");
                chat.select(player, lower(args[1]));
            }
            case "space" -> spaces(player, args);
            case "settings" -> {
                if (args.length < 3) {
                    settings(player);
                } else {
                    setting(player, lower(args[1]), lower(args[2]));
                }
            }
            case "send" -> {
                require(args, 2, "/chat send <message>");
                observe(player, chat.text(player, null, tail(args, 1), null));
            }
            case "history" -> history(player, args);
            case "answer", "edit", "delete", "react", "pin", "report" -> messageAction(player, action, args);
            case "sticker", "stickers", "attachment" -> attachments(player, action, args);
            default -> menu(player);
        }
    }

    private void spaces(Player player, String[] args) {
        require(args, 2, "/chat space <" + String.join("|", SPACE_ACTIONS) + ">");
        String operation = lower(args[1]);
        switch (operation) {
            case "create" -> {
                require(args, 3, "/chat space create <name>");
                chat.finish(chat.createSpace(player, tail(args, 2)), id -> {
                    if (id == null) player.sendMessage(Component.text("Не удалось создать канал.", NamedTextColor.RED));
                    else player.sendMessage(action("Канал создан: " + id, "/chat channel " + id));
                }, () -> tell(player, "unavailable"));
            }
            case "group" -> {
                require(args, 4, "/chat space group <игрок[,игрок]> <название>");
                Set<UUID> members = new java.util.LinkedHashSet<>();
                for (String name : args[2].split(",", -1)) {
                    Player member = online(player, name);
                    if (member == null) return;
                    members.add(member.getUniqueId());
                }
                chat.finish(chat.createSpace(player, tail(args, 3), members, true), id -> {
                    if (id == null) tell(player, "denied");
                    else player.sendMessage(action("Группа создана: " + id, "/chat channel " + id));
                }, () -> tell(player, "unavailable"));
            }
            case "invite" -> {
                require(args, 4, "/chat space invite <id> <player>");
                Player target = online(player, args[3]);
                if (target == null) return;
                chat.finish(chat.inviteSpace(player, args[2], target), ok ->
                        player.sendMessage(ok ? Component.text("Приглашение отправлено.", NamedTextColor.GREEN)
                                : Component.text("Нет доступа к этому каналу.", NamedTextColor.RED)),
                        () -> tell(player, "unavailable"));
            }
            case "accept" -> {
                require(args, 3, "/chat space accept <id>");
                chat.finish(chat.acceptSpace(player, args[2]), ok -> player.sendMessage(ok
                        ? Component.text("Ты вошёл в канал.", NamedTextColor.GREEN)
                        : Component.text("Приглашение не найдено или устарело.", NamedTextColor.YELLOW)),
                        () -> tell(player, "unavailable"));
            }
            case "leave" -> {
                require(args, 3, "/chat space leave <id>");
                chat.finish(chat.leaveSpace(player, args[2]), ok -> player.sendMessage(ok
                        ? Component.text("Ты вышел из канала.", NamedTextColor.GREEN)
                        : Component.text("Владелец не может выйти из своего канала.", NamedTextColor.YELLOW)),
                        () -> tell(player, "unavailable"));
            }
            case "decline" -> {
                require(args, 3, "/chat space decline <id>");
                spaceResult(player, chat.declineSpace(player, args[2]), "Приглашение отклонено.");
            }
            case "rename" -> {
                require(args, 4, "/chat space rename <id> <название>");
                spaceResult(player, chat.renameSpace(player, args[2], tail(args, 3)), "Канал переименован.");
            }
            case "kick", "transfer", "moderator" -> {
                require(args, operation.equals("moderator") ? 5 : 4, "/chat space " + operation + " <id> <игрок>"
                        + (operation.equals("moderator") ? " <on|off>" : ""));
                var target = online(player, args[3]);
                if (target == null) return;
                if (operation.equals("moderator") && !Set.of("on", "off").contains(args[4])) {
                    throw new IllegalArgumentException("/chat space moderator <id> <игрок> <on|off>");
                }
                var change = switch (operation) {
                    case "kick" -> chat.kickSpace(player, args[2], target.getUniqueId());
                    case "transfer" -> chat.transferSpace(player, args[2], target.getUniqueId());
                    default -> chat.moderateSpace(player, args[2], target.getUniqueId(), args[4].equals("on"));
                };
                spaceResult(player, change, "Участники канала обновлены.");
            }
            case "delete" -> {
                require(args, 3, "/chat space delete <id> [confirm]");
                String id = args[2];
                if (!chat.isSpaceMember(id, player.getUniqueId())) {
                    tell(player, "denied");
                } else if (args.length != 4 || !args[3].equals("confirm")) {
                    player.sendMessage(action("[Подтвердить удаление канала]", "/chat space delete " + id + " confirm"));
                } else {
                    spaceResult(player, chat.deleteSpace(player, id), "Канал удалён.");
                }
            }
            default -> throw new IllegalArgumentException("/chat space <" + String.join("|", SPACE_ACTIONS) + ">");
        }
    }

    private void spaceResult(Player player, java.util.concurrent.CompletableFuture<Boolean> operation, String message) {
        chat.finish(operation, applied -> {
            if (applied) player.sendMessage(Component.text(message, NamedTextColor.GREEN));
            else tell(player, "denied");
        }, () -> tell(player, "unavailable"));
    }

    private void menu(Player player) {
        player.sendMessage(Component.text("ExpertChat", NamedTextColor.LIGHT_PURPLE)
                .append(Component.text(" · " + chat.selected(player).label(), NamedTextColor.GRAY)));
        for (Channel channel : chat.channels(player)) {
            if (chat.canSend(player, channel.id(), Content.TEXT)) {
                player.sendMessage(action(channel.label(), "/chat channel " + channel.id()));
            }
        }
        player.sendMessage(action("История / History", "/chat history").append(Component.space())
                .append(action("Настройки / Settings", "/chat settings")).append(Component.space())
                .append(action("Стикеры / Stickers", "/chat stickers")));
    }

    void settings(Player player) {
        if (!chat.ready(player)) {
            return;
        }
        player.sendMessage(Component.text("ExpertChat · " + chat.preferences(player).mode(), NamedTextColor.LIGHT_PURPLE));
        player.sendMessage(action("Prefix", "/chat settings mode prefix").append(Component.space())
                .append(action("Toggle", "/chat settings mode toggle")));
        for (String key : SWITCHES.stream().sorted().toList()) {
            if (maySet(player, key)) {
                boolean value = chat.preferences(player).on(key, !key.endsWith("spy"));
                player.sendMessage(action(key + " · " + (value ? "ON" : "OFF"), "/chat settings " + key + " " + (value ? "off" : "on")));
            }
        }
        if (!chat.preferences(player).ignored().isEmpty()) {
            player.sendMessage(Component.text("Ignore · " + chat.preferences(player).ignored().size(), NamedTextColor.GRAY));
        }
    }

    private void setting(Player player, String option, String value) {
        if (option.equals("mode")) {
            Mode mode = Mode.valueOf(value.toUpperCase(Locale.ROOT));
            chat.setMode(player, mode);
        } else if (SWITCHES.contains(option) && maySet(player, option) && Set.of("on", "off").contains(value)) {
            chat.putPreference(player, option, Boolean.toString(value.equals("on")), () -> tell(player, "setting", option, value));
        } else {
            tell(player, "denied");
        }
    }

    private static boolean maySet(Player player, String key) {
        return switch (key) {
            case "localspy" -> player.hasPermission("expertchat.spy.local");
            case "socialspy" -> player.hasPermission("expertchat.spy.social");
            default -> true;
        };
    }

    private void history(Player player, String[] args) {
        if (args.length > 1 && args[1].equalsIgnoreCase("dm")) {
            require(args, 3, "/chat history dm <player> [before <timestamp> <uuid>] [query]");
            if (!player.hasPermission("expertchat.dm")) {
                tell(player, "denied");
                return;
            }
            String name = args[2];
            resolve(player, name, target -> history(player, ChatModel.direct(player.getUniqueId(), target), "dm " + name, args, 3));
            return;
        }
        String destination = args.length < 2 ? chat.selected(player).id() : lower(args[1]);
        if (!chat.canHistory(player, chat.channel(destination))) {
            tell(player, "denied");
            return;
        }
        history(player, destination, destination, args, args.length < 2 ? 1 : 2);
    }

    private void history(Player player, String destination, String label, String[] args, int start) {
        ChatStorage.Cursor before = null;
        if (args.length > start + 2 && args[start].equalsIgnoreCase("before")) {
            before = new ChatStorage.Cursor(Long.parseLong(args[start + 1]), UUID.fromString(args[start + 2]));
            start += 3;
        }
        String search = bounded(tail(args, start), 160);
        chat.finish(chat.history(player, destination, before, search), page -> {
            if (!player.isOnline()) {
                return;
            }
            if (page.lines().isEmpty()) {
                tell(player, "history-empty");
            }
            page.lines().forEach(player::sendMessage);
            if (page.next() != null) {
                player.sendMessage(chat.config().text("history-more").clickEvent(ClickEvent.runCommand(
                        "/chat history " + label + " before " + page.next().created() + " " + page.next().id() + " " + search)));
            }
        }, () -> tell(player, "history-error"));
    }

    private void openCard(Player player, UUID id) {
        chat.finish(chat.storage.card(id), card -> {
            if (card == null) {
                tell(player, "card-expired");
                return;
            }
            chat.finish(chat.storage.visible(player.getUniqueId(), card.message(), false), message -> {
                if (message == null || !player.isOnline() || !chat.canReadNow(player, message, false)
                        || card.expires() < System.currentTimeMillis() || (card.type().equals("ENDER")
                        && !chat.config().settings().getBoolean("cards.ender-enabled"))) {
                    tell(player, "card-expired");
                    return;
                }
                ChatCards.open(player, card);
            }, () -> tell(player, "card-expired"));
        }, () -> tell(player, "card-expired"));
    }

    private void messageAction(Player player, String action, String[] args) {
        require(args, Set.of("answer", "edit", "react", "report").contains(action) ? 3 : 2,
                "/chat " + action + " <uuid>" + (Set.of("answer", "edit", "react", "report").contains(action) ? " <text>" : ""));
        UUID id = UUID.fromString(args[1]);
        String text = tail(args, 2);
        if (action.equals("react") && !REACTIONS.contains(text)) {
            throw new IllegalArgumentException("Reactions: " + String.join(" ", REACTIONS));
        }
        boolean moderator = action.equals("delete") && player.hasPermission("expertchat.moderate");
        chat.finish(chat.visibleRecord(player, id, moderator), record -> {
            if (record == null) {
                tell(player, "not-found");
                return;
            }
            switch (action) {
                case "answer" -> observe(player, chat.answer(player, record, text));
                case "edit" -> updateMessage(player, record, chat.edit(player, record, text));
                case "delete" -> {
                    if (moderator || player.getUniqueId().equals(record.author())) {
                        delete(player, record);
                    } else {
                        tell(player, "denied");
                    }
                }
                case "react" -> {
                    if (chat.allowReaction(player, record)) {
                        chat.finish(chat.storage.react(id, player.getUniqueId(), text), ignored -> {
                            chat.changed(record.destination(), id);
                            tell(player, "updated");
                        }, () -> tell(player, "unavailable"));
                    }
                }
                case "pin" -> {
                    if (!record.direct() && player.hasPermission("expertchat.pin")) {
                        updateMessage(player, record, chat.storage.pin(id, !record.pinned()));
                    } else {
                        tell(player, "denied");
                    }
                }
                case "report" -> {
                    if (!player.hasPermission("expertchat.report")) tell(player, "denied");
                    else changed(player, chat.storage.report(new Report(UUID.randomUUID(), id, player.getUniqueId(),
                            bounded(text, 512), System.currentTimeMillis(), null)));
                }
                default -> throw new IllegalStateException(action);
            }
        }, () -> tell(player, "unavailable"));
    }

    private void delete(Player player, Message record) {
        var removal = chat.storage.delete(record.id()).thenCompose(removed -> {
            if (removed > 0) {
                chat.storage.audit(player.getName(), "delete", record.id().toString());
                return media.removeMessage(record.id()).handle((ignored, error) -> removed);
            }
            return CompletableFuture.completedFuture(removed);
        });
        chat.finish(removal, removed -> {
            if (removed > 0) {
                chat.removed(record.destination(), record.id());
                tell(player, "updated");
            }
        }, () -> tell(player, "unavailable"));
    }

    private void updateMessage(Player player, Message record, CompletableFuture<Integer> change) {
        chat.finish(change, updated -> {
            if (updated > 0) {
                chat.changed(record.destination(), record.id());
                tell(player, "updated");
            }
        }, () -> tell(player, "unavailable"));
    }

    private void attachments(Player player, String action, String[] args) {
        UUID owner = player.getUniqueId();
        if (!action.equals("stickers") && !player.hasPermission("expertchat.media.upload")) {
            tell(player, "denied");
            return;
        }
        if (action.equals("sticker")) {
            require(args, 3, "/chat sticker <pack> <sticker> [--to <player>] [caption]");
            String pack = lower(args[1]);
            String sticker = lower(args[2]);
            AttachmentDestination destination = destination(player, args, 3);
            if (destination == null) {
                return;
            }
            chat.finish(media.stageServerSticker(owner, pack, sticker), found -> found.ifPresentOrElse(attachment ->
                            sendAttachment(player, attachment.id(), destination, () -> media.recordStickerUsed(owner, pack, sticker)),
                    () -> tell(player, "not-found")), () -> tell(player, "unavailable"));
        } else if (action.equals("attachment")) {
            require(args, 2, "/chat attachment <media-uuid> [--to <player>] [caption]");
            AttachmentDestination destination = destination(player, args, 2);
            if (destination != null) {
                sendAttachment(player, UUID.fromString(args[1]), destination, () -> {});
            }
        } else {
            if (args.length > 2 && (args[1].equals("add") || args[1].equals("remove"))) {
                chat.finish(media.installStickerPack(owner, lower(args[2]), args[1].equals("add")),
                        profile -> tell(player, "updated"), () -> tell(player, "unavailable"));
            } else if (args.length > 3 && (args[1].equals("favorite") || args[1].equals("unfavorite"))) {
                chat.finish(media.favoriteSticker(owner, lower(args[2]), lower(args[3]), args[1].equals("favorite")),
                        profile -> tell(player, "updated"), () -> tell(player, "unavailable"));
            } else if (args.length > 1 && args[1].equals("profile")) {
                chat.finish(media.stickerProfile(owner), profile -> player.sendMessage(Component.text(
                        "Installed · " + profile.installed() + "\nFavorites · " + profile.favorites() + "\nRecent · " + profile.recent())),
                        () -> tell(player, "unavailable"));
            } else {
                if (args.length > 2) throw new IllegalArgumentException("/chat stickers [page]");
                int requestedPage = args.length == 2 ? Integer.parseInt(args[1]) : 1;
                if (requestedPage < 1) throw new IllegalArgumentException("/chat stickers [page]");
                chat.finish(media.stickerCatalog(owner, requestedPage), catalog -> {
                    if (!catalog.admitted()) {
                        tell(player, "unavailable");
                        return;
                    }
                    if (catalog.packs().isEmpty()) {
                        tell(player, "not-found");
                    }
                    catalog.packs().forEach(pack -> {
                        player.sendMessage(Component.text(pack.name() + " · " + pack.author() + " · " + pack.category(), NamedTextColor.LIGHT_PURPLE));
                        pack.stickers().forEach(sticker -> player.sendMessage(action(sticker.name(), "/chat sticker " + pack.id() + " " + sticker.id())));
                    });
                    if (catalog.pages() > 1 && catalog.page() <= catalog.pages()) {
                        Component navigation = Component.text("Page " + catalog.page() + "/" + catalog.pages(), NamedTextColor.GRAY);
                        if (catalog.page() > 1) {
                            navigation = navigation.append(Component.space()).append(action("Previous", "/chat stickers " + (catalog.page() - 1)));
                        }
                        if (catalog.page() < catalog.pages()) {
                            navigation = navigation.append(Component.space()).append(action("Next", "/chat stickers " + (catalog.page() + 1)));
                        }
                        player.sendMessage(navigation);
                    }
                }, () -> tell(player, "unavailable"));
            }
        }
    }

    private AttachmentDestination destination(Player player, String[] args, int start) {
        if (args.length <= start || !args[start].equals("--to")) {
            return new AttachmentDestination(null, tail(args, start));
        }
        require(args, start + 2, "--to <player>");
        Player peer = online(player, args[start + 1]);
        return peer == null ? null : new AttachmentDestination(peer, tail(args, start + 2));
    }

    private void sendAttachment(Player player, UUID mediaId, AttachmentDestination destination, Runnable delivered) {
        UUID owner = player.getUniqueId();
        UUID message = UUID.randomUUID();
        chat.finish(media.reserveAttachment(owner, mediaId, message), attachment -> {
            if (!player.isOnline() || !player.hasPermission("expertchat.media.upload") || attachment.isEmpty()) {
                media.releaseAttachment(mediaId, message);
                tell(player, "not-found");
                return;
            }
            var send = chat.media(player, destination.peer, message, Content.valueOf(attachment.get().kind().name()), destination.caption, mediaId,
                    id -> media.activateAttachment(mediaId, id));
            send.whenComplete((id, error) -> {
                if (error != null) {
                    chat.storage.delete(message);
                    media.removeMessage(message);
                    media.releaseAttachment(mediaId, message);
                } else if (id == null) {
                    media.releaseAttachment(mediaId, message);
                } else {
                    delivered.run();
                }
            });
            observe(player, send);
        }, () -> tell(player, "unavailable"));
    }

    private boolean admin(CommandSender sender, String[] args) {
        String action = lower(args[0]);
        if (action.equals("card")) {
            return false;
        }
        if (Set.of("mute", "unmute", "penalties", "reports", "reportclose", "stickers").contains(action)) {
            if (!sender.hasPermission("expertchat.moderate")) {
                tell(sender, "denied");
            } else {
                moderation(sender, action, args);
            }
            return true;
        }
        if (!Set.of("reload", "announce", "diagnostics", "channels", "clear").contains(action)) {
            return false;
        }
        if (!sender.hasPermission("expertchat.admin")) {
            tell(sender, "denied");
            return true;
        }
        switch (action) {
            case "reload" -> plugin.reload(sender);
            case "announce" -> {
                require(args, 3, "/expertchat announce <channel> <message>");
                chat.finish(chat.sendSystem(lower(args[1]), Component.text(bounded(tail(args, 2), 1000))),
                        id -> tell(sender, id == null ? "denied" : "updated"), () -> tell(sender, "unavailable"));
            }
            case "clear" -> {
                Component blank = Component.text("\n".repeat(26));
                Bukkit.getOnlinePlayers().forEach(player -> player.sendMessage(blank));
                chat.storage.audit(sender.getName(), "clear", "display");
            }
            case "channels" -> sender.sendMessage(Component.text(String.join(", ", chat.config().channels().keySet())));
            case "diagnostics" -> sender.sendMessage(Component.text("ExpertChat · SQL " + chat.storage.ready() + " (" + chat.storage.queued()
                    + " queued) · Media " + media.available() + " · HTTP " + media.httpAvailable() + " · Voice " + plugin.voiceAvailable()));
            default -> throw new IllegalStateException(action);
        }
        return true;
    }

    private void moderation(CommandSender sender, String action, String[] args) {
        switch (action) {
            case "mute" -> {
                require(args, 5, "/expertchat mute <player> <restriction> <1s|5m|2h|7d|permanent> <reason>");
                Restriction type = Restriction.valueOf(args[2].toUpperCase(Locale.ROOT));
                long duration = duration(args[3]);
                String reason = bounded(tail(args, 4), 512);
                resolve(sender, args[1], player -> {
                    long now = System.currentTimeMillis();
                    Penalty penalty = new Penalty(UUID.randomUUID(), player, type, sender.getName(), reason, now,
                            duration == 0 ? 0 : now + duration, null, 0);
                    chat.finish(chat.storage.addPenalty(penalty), count -> {
                        chat.penaltyAdded(penalty);
                        plugin.recheckCalls();
                        tell(sender, "updated");
                    }, () -> tell(sender, "unavailable"));
                });
            }
            case "unmute" -> {
                require(args, 3, "/expertchat unmute <player> <restriction>");
                Restriction type = Restriction.valueOf(args[2].toUpperCase(Locale.ROOT));
                resolve(sender, args[1], player -> chat.finish(chat.storage.revokePenalty(player, type, sender.getName()), count -> {
                    chat.penaltyRevoked(player, type);
                    plugin.recheckCalls();
                    tell(sender, count > 0 ? "updated" : "not-found");
                }, () -> tell(sender, "unavailable")));
            }
            case "penalties" -> {
                require(args, 2, "/expertchat penalties <player>");
                resolve(sender, args[1], player -> chat.finish(chat.storage.penalties(player), rows -> {
                    if (rows.isEmpty()) {
                        tell(sender, "not-found");
                    }
                    rows.forEach(row -> sender.sendMessage(Component.text(row.kind() + " · " + row.actor() + " · " + row.reason()
                            + " · " + java.time.Instant.ofEpochMilli(row.created()) + " → "
                            + (row.expires() == 0 ? "∞" : java.time.Instant.ofEpochMilli(row.expires())) + (row.revokedBy() == null ? "" : " · " + row.revokedBy()))));
                }, () -> tell(sender, "unavailable")));
            }
            case "reports" -> chat.finish(chat.storage.reports(), reports -> {
                if (reports.isEmpty()) {
                    tell(sender, "not-found");
                }
                reports.forEach(report -> sender.sendMessage(Component.text(report.id() + " · " + report.message() + " · " + report.reason())));
            }, () -> tell(sender, "unavailable"));
            case "reportclose" -> {
                require(args, 2, "/expertchat reportclose <uuid>");
                changed(sender, chat.storage.handleReport(UUID.fromString(args[1]), sender.getName()));
            }
            case "stickers" -> {
                require(args, 2, "/expertchat stickers reload|block|unblock [pack[/sticker]]");
                if (args[1].equals("reload")) {
                    chat.finish(media.reloadStickers(), ignored -> tell(sender, "updated"), () -> tell(sender, "reload-error"));
                } else if (Set.of("block", "unblock").contains(args[1])) {
                    require(args, 3, "/expertchat stickers block|unblock <pack[/sticker]>");
                    chat.finish(media.blockSticker(lower(args[2]), args[1].equals("block")),
                            ignored -> tell(sender, "updated"), () -> tell(sender, "unavailable"));
                }
            }
            default -> throw new IllegalStateException(action);
        }
    }

    private static long duration(String value) {
        if (Set.of("permanent", "perm").contains(lower(value))) {
            return 0;
        }
        if (!value.matches("[1-9][0-9]{0,5}[smhd]")) {
            throw new IllegalArgumentException("Duration: 10s, 5m, 2h, 7d or permanent");
        }
        int amount = Integer.parseInt(value.substring(0, value.length() - 1));
        return switch (value.charAt(value.length() - 1)) {
            case 's' -> Duration.ofSeconds(amount).toMillis();
            case 'm' -> Duration.ofMinutes(amount).toMillis();
            case 'h' -> Duration.ofHours(amount).toMillis();
            default -> Duration.ofDays(amount).toMillis();
        };
    }

    private void resolve(CommandSender sender, String name, Consumer<UUID> found) {
        Player online = Bukkit.getPlayerExact(name);
        boolean moderator = sender.hasPermission("expertchat.moderate");
        if (online != null) {
            if (sender instanceof Player actor && !moderator && !chat.visible(actor, online)) {
                tell(sender, "not-found");
            } else {
                found.accept(online.getUniqueId());
            }
        } else if (moderator && name.matches("[a-fA-F0-9-]{36}")) {
            found.accept(UUID.fromString(name));
        } else if (name.matches("[a-zA-Z0-9_]{1,16}")) {
            chat.finish(chat.storage.player(name), uuid -> {
                if (uuid == null) {
                    tell(sender, "not-found");
                } else if (!(sender instanceof Player actor) || actor.isOnline()) {
                    try {
                        found.accept(uuid);
                    } catch (IllegalArgumentException invalid) {
                        sender.sendMessage(Component.text(invalid.getMessage(), NamedTextColor.YELLOW));
                    }
                }
            }, () -> tell(sender, "unavailable"));
        } else {
            tell(sender, "not-found");
        }
    }

    private Player online(Player viewer, String name) {
        Player target = Bukkit.getPlayerExact(name);
        if (target == null || !chat.visible(viewer, target)) {
            tell(viewer, "not-found");
            return null;
        }
        return target;
    }

    private void show(Player player, CardType type) { observe(player, chat.showCard(player, type, ChatService.itemContents(player, type))); }
    private void changed(CommandSender sender, CompletableFuture<Integer> pending) {
        chat.finish(pending, size -> { if (size > 0) tell(sender, "updated"); }, () -> tell(sender, "unavailable"));
    }
    private void observe(Player player, CompletableFuture<UUID> pending) {
        chat.finish(pending, ignored -> {}, () -> tell(player, "unavailable"));
    }
    private void tell(CommandSender target, String key, String... args) { chat.config().tell(target, key, args); }
    private static Component action(String text, String command) {
        return Component.text("[" + text + "]", NamedTextColor.AQUA).clickEvent(ClickEvent.runCommand(command));
    }
    private static String lower(String value) { return value.toLowerCase(Locale.ROOT); }
    private static String tail(String[] args, int index) { return String.join(" ", Arrays.copyOfRange(args, index, args.length)); }
    private static String bounded(String text, int limit) {
        return text.substring(0, text.offsetByCodePoints(0, Math.min(limit, text.codePointCount(0, text.length()))));
    }
    private static void require(String[] args, int min, String usage) {
        if (args.length < min) throw new IllegalArgumentException(usage);
    }

    @Override public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        String label = command.getName();
        List<String> values = new ArrayList<>();
        if (label.equals("expertchat")) {
            if (args.length == 1) {
                if (sender.hasPermission("expertchat.admin")) values.addAll(List.of("reload", "announce", "diagnostics", "channels", "clear"));
                if (sender.hasPermission("expertchat.moderate")) values.addAll(List.of("mute", "unmute", "penalties", "reports", "reportclose", "stickers"));
            } else if (sender.hasPermission("expertchat.moderate") && Set.of("mute", "unmute", "penalties").contains(lower(args[0]))) {
                if (args.length == 2) values.addAll(players(sender));
                if (args.length == 3 && !args[0].equals("penalties")) values.addAll(Arrays.stream(Restriction.values()).map(Enum::name).toList());
            } else if (sender.hasPermission("expertchat.admin") && args.length == 2 && args[0].equals("announce")) {
                values.addAll(chat.config().channels().keySet());
            }
        } else if (sender instanceof Player player && chat.loaded(player) && player.hasPermission("expertchat.use")) {
            if (Set.of("ecmsg", "ecignore").contains(label) && args.length == 1) {
                values.addAll(players(sender));
            } else if (label.equals("chat")) {
                if (args.length == 1) {
                    values.addAll(PLAY);
                    if (!player.hasPermission("expertchat.pin")) values.remove("pin");
                    if (!player.hasPermission("expertchat.media.upload")) values.remove("attachment");
                } else if (args.length == 2 && Set.of("channel", "history").contains(args[0])) {
                    boolean history = args[0].equals("history");
                    chat.channels(player).stream().filter(channel -> history ? chat.canHistory(player, channel)
                            : chat.canSend(player, channel.id(), Content.TEXT)).map(Channel::id).forEach(values::add);
                    if (history && player.hasPermission("expertchat.dm")) values.add("dm");
                } else if (args.length == 3 && args[0].equals("history") && args[1].equals("dm")) {
                    values.addAll(players(sender));
                } else if (args[0].equals("space")) {
                    if (args.length == 2) values.addAll(SPACE_ACTIONS);
                    if (args.length == 3 && args[1].equals("group")) values.addAll(players(sender));
                    if (args.length == 3 && !Set.of("create", "group", "accept", "decline").contains(args[1])) {
                        chat.channels(player).stream().map(Channel::id)
                                .filter(id -> chat.isSpaceMember(id, player.getUniqueId())).forEach(values::add);
                    }
                    if (args.length == 4 && Set.of("invite", "kick", "moderator", "transfer").contains(args[1])) values.addAll(players(sender));
                } else if (args[0].equals("settings")) {
                    if (args.length == 2) {
                        values.add("mode");
                        SWITCHES.stream().filter(key -> maySet(player, key)).forEach(values::add);
                    } else if (args.length == 3) {
                        values.addAll(args[1].equals("mode") ? List.of("prefix", "toggle", "selector") : List.of("on", "off"));
                    }
                }
            }
        }
        String typed = args.length == 0 ? "" : lower(args[args.length - 1]);
        return values.stream().filter(value -> lower(value).startsWith(typed)).sorted().toList();
    }

    private List<String> players(CommandSender sender) {
        return Bukkit.getOnlinePlayers().stream().filter(target -> !(sender instanceof Player viewer) || viewer != target && chat.visible(viewer, target))
                .map(Player::getName).sorted().toList();
    }
}
