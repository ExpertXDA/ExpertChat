package ru.expertchat;

import com.google.gson.JsonObject;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import ru.expertchat.ChatModel.Message;
import ru.expertchat.ChatModel.Report;
import ru.expertchat.api.ExpertChatApi.Content;
import ru.expertchat.api.ExpertChatApi.Scope;
import ru.expertchat.bridge.Dev38Messenger;
import ru.expertchat.media.MediaService;
import ru.expertchat.voice.CallService;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;

final class ChatBridgeBackend implements Dev38Messenger.Backend {
    private static final Set<String> REACTIONS = Set.of("👍", "👎", "❤️", "😂", "🎉", "🔥", "😮", "😢", "+1", "-1");
    private static final Set<String> BOOLEANS = Set.of("mentions", "notifications", "calls", "groupcalls", "typing",
            "showtyping", "gifautoplay", "showimages", "reducedmotion", "blur", "glass", "motion");
    private final ChatService chat;
    private final MediaService media;
    private final CallService calls;
    private final Map<UUID, Typing> typing = new HashMap<>();
    private final Map<UUID, Long> versions = new LinkedHashMap<>(1024, 0.75f, true);
    private Consumer<String> activityChanged = ignored -> {};
    private long versionClock;

    private record Typing(String conversation, long until) {}

    ChatBridgeBackend(ChatService chat, MediaService media, CallService calls) {
        this.chat = chat;
        this.media = media;
        this.calls = calls;
    }

    @Override public boolean callsAvailable(Player player) {
        return calls.available() && player.hasPermission("expertchat.call");
    }

    @Override public CompletableFuture<String> createChannel(Player player, String label) {
        return chat.createSpace(player, label);
    }

    @Override public CompletableFuture<String> createGroup(Player player, String label, Set<UUID> members) {
        return chat.createSpace(player, label, members, true);
    }

    @Override public String groupCallAction(Player player, String conversation) {
        if (!callsAvailable(player) || !chat.canJoinGroupChat(conversation, player)) return "";
        boolean ru = player.locale().getLanguage().equals("ru");
        return calls.conversationCallActive(player, conversation) ? (ru ? "Войти в звонок" : "Join call")
                : (ru ? "Позвонить" : "Start call");
    }

    @Override public boolean joinGroupCall(Player player, String conversation) {
        if (!callsAvailable(player)) return false;
        String previousRequest = calls.pendingSwitch(player);
        return calls.joinConversationCall(player, conversation)
                || !java.util.Objects.equals(previousRequest, calls.pendingSwitch(player));
    }

    @Override public String callSummary(Player player) {
        if (!callsAvailable(player)) return "";
        CallService.RoomView room = calls.room(player);
        if (room.id() != null) {
            return player.locale().getLanguage().equals("ru")
                    ? "В звонке · " + room.participants().size() + " участн."
                    : "In call · " + room.participants().size() + " members";
        }
        return room.invited()
                ? (player.locale().getLanguage().equals("ru") ? "Входящий звонок" : "Incoming call") : "";
    }

    void onActivity(Consumer<String> listener) { activityChanged = listener; }

    @Override public List<Dev38Messenger.Conversation> conversations(Player player) {
        if (!chat.loaded(player)) {
            return List.of();
        }
        List<Dev38Messenger.Conversation> result = new ArrayList<>();
        chat.channels(player).stream().filter(channel -> chat.canHistory(player, channel)).forEach(channel -> {
            double radius = channel.scope() == Scope.RADIUS
                    ? channel.worldRadius().getOrDefault(player.getWorld().getName(), channel.radius()) : -1;
            result.add(new Dev38Messenger.Conversation(channel.id(), channel.label(), writable(player, channel.id()),
                    false, radius, channel.symbol()));
        });
        for (ChatStorage.DirectPeer peer : chat.directPeers(player)) {
            String id = ChatModel.direct(player.getUniqueId(), peer.player());
            if (chat.canReadDestination(player, id)) {
                result.add(new Dev38Messenger.Conversation(id, peer.name(), writable(player, id), true, -1, ""));
            }
        }
        return List.copyOf(result);
    }

    private boolean writable(Player player, String conversation) {
        ChatService.Route route = chat.bridgeRoute(player, conversation);
        return route != null && chat.allowedKind(player, Content.TEXT, route.peer() != null);
    }

    @Override public String selectedConversation(Player player) { return chat.selected(player).id(); }

    @Override public List<Dev38Messenger.DirectRecipient> directRecipients(Player player) {
        return Bukkit.getOnlinePlayers().stream().filter(peer -> chat.directAllowed(player, peer))
                .map(peer -> new Dev38Messenger.DirectRecipient(peer.getUniqueId(), peer.getName())).toList();
    }

    @Override public String openDirect(Player player, UUID recipient) {
        Player peer = Bukkit.getPlayer(recipient);
        if (peer == null || !chat.directAllowed(player, peer)) return null;
        chat.rememberDirect(player, peer);
        return ChatModel.direct(player.getUniqueId(), peer.getUniqueId());
    }

    @Override public CompletionStage<Dev38Messenger.Page> history(Player player, String destination, String filter, String cursor,
                                                                   boolean before, int requested) {
        if (!chat.canReadDestination(player, destination) || filter.length() > 160 || requested < 1) {
            return CompletableFuture.completedFuture(emptyPage());
        }
        int limit = Math.min(28, requested);
        ChatStorage.Cursor key;
        try {
            key = decode(cursor);
        } catch (IllegalArgumentException invalid) {
            return CompletableFuture.completedFuture(emptyPage());
        }
        boolean older = key == null || before;
        UUID viewer = player.getUniqueId();
        return chat.storage.history(viewer, destination, key, older, filter.strip(), limit + 1)
                .thenCompose(found -> {
                    List<Message> rows = new ArrayList<>(found.subList(0, Math.min(limit, found.size())));
                    if (older) Collections.reverse(rows);
                    return chat.storage.reactions(rows.stream().map(Message::id).toList()).thenCompose(reactions -> chat.main(() -> {
                        if (!player.isOnline() || !chat.canReadDestination(player, destination) || rows.isEmpty()) {
                            return emptyPage();
                        }
                        var visible = rows.stream().filter(record -> chat.canReadNow(player, record, true)).map(record ->
                                row(record, reactions.getOrDefault(record.id(), ""))).toList();
                        String previous = (older && found.size() > limit || !older && key != null) ? encode(rows.getFirst()) : "";
                        String next = (!older && found.size() > limit || older && key != null) ? encode(rows.getLast()) : "";
                        return new Dev38Messenger.Page(visible, previous, next);
                    }));
                });
    }

    @Override public CompletionStage<Dev38Messenger.Row> row(Player player, String conversation, UUID message) {
        return chat.visibleRecord(player, message, false).thenCompose(record -> {
            if (record == null || !record.destination().equals(conversation)) {
                return CompletableFuture.completedFuture(null);
            }
            return chat.storage.reactions(List.of(message)).thenCompose(reactions -> chat.main(() ->
                    player.isOnline() && chat.canReadNow(player, record, true) ? row(record, reactions.getOrDefault(message, "")) : null));
        });
    }

    @Override public boolean visible(Player player, String conversation, Dev38Messenger.Row row) {
        if (!chat.canReadDestination(player, conversation)) return false;
        UUID author = row.authorId();
        if (author == null) return true;
        Player online = Bukkit.getPlayer(author);
        return !chat.ignores(player, author) && (online == null || chat.visible(player, online));
    }

    private Dev38Messenger.Row row(Message record, String reactions) {
        return new Dev38Messenger.Row(record.id(), record.author(), record.authorName(), preview(record),
                Instant.ofEpochMilli(record.created()), record.attachment(), record.kind().name(),
                record.reply(), Math.max(Math.max(record.created(), record.edited()), versions.getOrDefault(record.id(), 0L)),
                reactions, record.pinned());
    }

    private static Dev38Messenger.Page emptyPage() { return new Dev38Messenger.Page(List.of(), "", ""); }

    private static String preview(Message record) {
        String content = PlainTextComponentSerializer.plainText().serialize(record.body());
        return record.edited() == 0 ? content : content + "  · изменено";
    }

    private static String encode(Message message) { return message.created() + "." + message.id(); }

    private static ChatStorage.Cursor decode(String cursor) {
        if (cursor == null || cursor.isEmpty()) return null;
        if (!cursor.matches("[0-9]{1,18}\\.[0-9a-f-]{36}")) throw new IllegalArgumentException("Bad cursor");
        int split = cursor.indexOf('.');
        return new ChatStorage.Cursor(Long.parseLong(cursor.substring(0, split)), UUID.fromString(cursor.substring(split + 1)));
    }

    void changed(UUID id) {
        versionClock = Math.max(versionClock + 1, System.currentTimeMillis());
        versions.put(id, versionClock);
        if (versions.size() > 8192) versions.remove(versions.keySet().iterator().next());
    }

    @Override public CompletionStage<UUID> submit(Player player, UUID session, long requestId, String wireScope, String id,
                                                   String text, UUID replyId, List<UUID> attachments) {
        return chat.bridgeDraft(player, session, requestId, wireScope, id, text, replyId, attachments, media);
    }

    @Override public boolean allowsAttachment(Player player, String id, String kind) {
        Content content;
        try {
            content = Content.valueOf(kind);
        } catch (IllegalArgumentException invalid) {
            return false;
        }
        ChatService.Route route = chat.bridgeRoute(player, id);
        return route != null && chat.canReadDestination(player, id) && player.hasPermission("expertchat.media.upload")
                && chat.allowedKind(player, content, route.peer() != null)
                && (route.channel() == null ? chat.config().directAttachments().contains(content) : route.channel().attachments().contains(content));
    }

    @Override public int maxDraftCodePoints(Player player) {
        return Math.min(512, chat.config().settings().getInt("chat.max-length"));
    }

    @Override public void activity(Player player, String id, boolean active) {
        Typing previous = typing.remove(player.getUniqueId());
        if (active && chat.loaded(player) && chat.preferences(player).on("typing", true) && writable(player, id)) {
            typing.put(player.getUniqueId(), new Typing(id, System.currentTimeMillis() + 6500));
        }
        if (previous != null && !previous.conversation.equals(id)) {
            activityChanged.accept(previous.conversation);
        }
        if (previous != null || active) {
            activityChanged.accept(id);
        }
    }

    void stop(Player player) {
        Typing current = typing.remove(player.getUniqueId());
        if (current != null) activityChanged.accept(current.conversation);
    }

    void expireActivity() {
        long now = System.currentTimeMillis();
        Set<String> conversations = new java.util.HashSet<>();
        typing.entrySet().removeIf(entry -> {
            conversations.add(entry.getValue().conversation);
            return entry.getValue().until <= now;
        });
        conversations.forEach(activityChanged);
    }

    @Override public String activityLabel(Player viewer, String id) {
        if (!chat.canReadDestination(viewer, id) || !chat.preferences(viewer).on("showtyping", true)) {
            return "";
        }
        List<String> people = new ArrayList<>();
        long now = System.currentTimeMillis();
        typing.forEach((player, active) -> {
            Player author = Bukkit.getPlayer(player);
            if (author != null && author != viewer && !chat.ignores(author, viewer.getUniqueId())
                    && active.until > now && active.conversation.equals(id)
                    && chat.activityViewers(author, id).contains(viewer.getUniqueId())) {
                people.add(author.getName());
            }
        });
        if (people.isEmpty()) return "";
        people.sort(String.CASE_INSENSITIVE_ORDER);
        return people.size() == 1 ? people.getFirst() + " печатает…" : people.getFirst() + " и ещё " + (people.size() - 1) + " печатают…";
    }

    @Override public String preference(Player player, String key, String fallback) {
        return chat.preferences(player).get(key, fallback);
    }

    @Override public CompletionStage<Boolean> setPreference(Player player, String key, String value) {
        if (key.equals("theme") && Set.of("dark", "light").contains(value)
                || key.equals("quality") && Set.of("low", "balanced", "high").contains(value)
                || key.equals("accent") && value.matches("#[0-9a-fA-F]{6}")
                || BOOLEANS.contains(key) && Set.of("true", "false").contains(value)) {
            return chat.savePreference(player, key, value);
        }
        return CompletableFuture.completedFuture(false);
    }

    @Override public CompletionStage<Boolean> mutate(Player player, String destination, UUID id, String operation, String value) {
        if (!chat.canReadDestination(player, destination)) {
            return CompletableFuture.completedFuture(false);
        }
        return chat.visibleRecord(player, id, false).thenCompose(record -> {
            if (record == null || !record.destination().equals(destination)) {
                return CompletableFuture.completedFuture(false);
            }
            UUID owner = player.getUniqueId();
            CompletableFuture<Integer> change = switch (operation) {
                case "edit" -> chat.edit(player, record, value);
                case "delete" -> (owner.equals(record.author()) || player.hasPermission("expertchat.moderate"))
                        ? chat.storage.delete(id) : CompletableFuture.completedFuture(0);
                case "reaction" -> REACTIONS.contains(value) && chat.allowReaction(player, record)
                        ? chat.storage.react(id, owner, value).thenApply(ignored -> 1) : CompletableFuture.completedFuture(0);
                case "pin" -> !record.direct() && Set.of("true", "false").contains(value) && player.hasPermission("expertchat.pin")
                        ? chat.storage.pin(id, Boolean.parseBoolean(value)) : CompletableFuture.completedFuture(0);
                case "report" -> player.hasPermission("expertchat.report")
                        ? chat.storage.report(new Report(UUID.randomUUID(), id, owner, "Сообщение из истории ExpertChat",
                                System.currentTimeMillis(), null))
                        : CompletableFuture.completedFuture(0);
                default -> CompletableFuture.completedFuture(0);
            };
            return change.thenCompose(updated -> chat.main(() -> {
                if (updated == 0) return false;
                if (operation.equals("delete")) {
                    chat.storage.audit(player.getName(), "delete", id.toString());
                    if (record.attachment() != null && record.kind() != Content.CARD) media.removeMessage(id);
                    chat.removed(destination, id);
                } else if (!operation.equals("report")) {
                    chat.changed(destination, id);
                }
                return true;
            }));
        });
    }

    @Override public CompletionStage<List<String>> card(Player player, String destination, UUID id) {
        return chat.visibleRecord(player, id, false).thenCompose(record -> {
            if (record == null || record.kind() != Content.CARD || record.attachment() == null || !record.destination().equals(destination)) {
                return CompletableFuture.completedFuture(List.of());
            }
            return chat.storage.card(record.attachment()).thenCompose(snapshot -> chat.main(() -> {
                if (snapshot == null || !snapshot.message().equals(id) || snapshot.expires() <= System.currentTimeMillis()
                        || !player.isOnline() || !chat.canReadNow(player, record, true)
                        || snapshot.type().equals("ENDER") && !chat.config().settings().getBoolean("cards.ender-enabled")) {
                    return List.of();
                }
                List<String> slots = new ArrayList<>();
                for (ItemStack stack : ItemStack.deserializeItemsFromBytes(snapshot.items())) {
                    if (stack == null || stack.isEmpty()) {
                        slots.add("");
                    } else {
                        JsonObject item = new JsonObject();
                        item.addProperty("id", stack.getType().getKey().asString());
                        item.addProperty("count", Math.min(stack.getAmount(), stack.getMaxStackSize()));
                        slots.add(item.toString());
                    }
                }
                return List.copyOf(slots);
            }));
        });
    }
}
