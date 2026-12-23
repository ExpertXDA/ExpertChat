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
import ru.expertchat.bridge.AuroraHudLayout;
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
            "showtyping", "gifautoplay", "showimages", "reducedmotion", "blur", "glass", "motion",
            "compacthud", "callhud", "directnotices", "noticepreview", "donotdisturb", "privatemessages", "presence");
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
                result.add(new Dev38Messenger.Conversation(id, peer.name(), writable(player, id), true, -1, "", peer.player()));
            }
        }
        return List.copyOf(result);
    }

    private boolean writable(Player player, String conversation) {
        ChatService.Route route = chat.bridgeRoute(player, conversation);
        return route != null && chat.allowedKind(player, Content.TEXT, route.peer() != null);
    }

    @Override public String selectedConversation(Player player) { return chat.selected(player).id(); }

    @Override public List<String> pinnedConversations(Player player) {
        return chat.preferences(player).get("pinned-conversations", "").lines().filter(key -> !key.isBlank()).limit(32).toList();
    }

    @Override public CompletionStage<Boolean> pinConversation(Player player, String destination, boolean pinned) {
        if (!chat.canReadDestination(player, destination)) return CompletableFuture.completedFuture(false);
        var entries = new ArrayList<>(pinnedConversations(player));
        entries.remove(destination);
        if (pinned) {
            if (entries.size() >= 32) return CompletableFuture.completedFuture(false);
            entries.addFirst(destination);
        }
        return chat.savePreference(player, "pinned-conversations", String.join("\n", entries));
    }

    @Override public List<Dev38Messenger.DirectRecipient> directRecipients(Player player) {
        return Bukkit.getOnlinePlayers().stream().filter(peer -> chat.directAllowed(player, peer) && chat.preferences(peer).on("presence", true))
                .map(peer -> new Dev38Messenger.DirectRecipient(peer.getUniqueId(), peer.getName())).toList();
    }

    @Override public List<Dev38Messenger.DirectRecipient> blockedPlayers(Player player) {
        return chat.preferences(player).ignored().stream().map(ChatBridgeBackend::recipient)
                .sorted(java.util.Comparator.comparing(Dev38Messenger.DirectRecipient::name, String.CASE_INSENSITIVE_ORDER)
                        .thenComparing(Dev38Messenger.DirectRecipient::id)).toList();
    }

    @Override public void setBlocked(Player player, UUID target, boolean blocked) {
        if (chat.ignores(player, target) != blocked) chat.toggleIgnore(player, target, recipient(target).name());
    }

    @Override public Dev38Messenger.PeerProfile profile(Player player, UUID peer, String name) {
        if (player.getUniqueId().equals(peer) || chat.ignores(player, peer)) return null;
        var online = Bukkit.getPlayer(peer);
        if (online != null && !chat.visible(player, online)) return null;
        boolean present = online != null && chat.preferences(online).on("presence", true);
        String title = present ? PlainTextComponentSerializer.plainText().serialize(online.displayName()) : "";
        var recipient = new Dev38Messenger.DirectRecipient(peer, present ? online.getName() : name);
        return new Dev38Messenger.PeerProfile(recipient, present, present && online.isOp(), title.equals(recipient.name()) ? "" : title,
                present && chat.directAllowed(player, online), present && callsAvailable(player) && online.hasPermission("expertchat.call")
                        && chat.preferences(online).on("calls", true) && !chat.ignores(online, player.getUniqueId()),
                chat.conversationMuted(player, ChatModel.direct(player.getUniqueId(), peer)));
    }

    @Override public Dev38Messenger.GroupProfile groupProfile(Player player, String destination) {
        UUID owner = chat.spaceOwner(player, destination);
        var channel = chat.channel(destination);
        if (owner == null || channel == null || !chat.canReadDestination(player, destination)) return null;
        var members = chat.spaceMembers(player, destination).stream().map(ChatBridgeBackend::recipient)
                .sorted(java.util.Comparator.comparing(Dev38Messenger.DirectRecipient::name, String.CASE_INSENSITIVE_ORDER))
                .toList();
        return new Dev38Messenger.GroupProfile(channel.label(), chat.spaceDescription(player, destination), recipient(owner),
                recipient(chat.spaceAvatar(player, destination)), members, chat.spaceModerators(player, destination),
                player.getUniqueId().equals(owner), chat.conversationMuted(player, destination));
    }

    @Override public List<Dev38Messenger.DirectRecipient> groupInviteCandidates(Player player, String destination) {
        UUID owner = chat.spaceOwner(player, destination);
        if (owner == null || !owner.equals(player.getUniqueId()) && !chat.spaceModerators(player, destination).contains(player.getUniqueId()))
            return List.of();
        return Bukkit.getOnlinePlayers().stream().filter(candidate -> !chat.isSpaceMember(destination, candidate.getUniqueId())
                        && candidate.hasPermission("expertchat.use") && chat.visible(player, candidate))
                .sorted(java.util.Comparator.comparing(Player::getName, String.CASE_INSENSITIVE_ORDER)).limit(100)
                .map(candidate -> new Dev38Messenger.DirectRecipient(candidate.getUniqueId(), candidate.getName())).toList();
    }

    @Override public CompletionStage<Boolean> manageGroup(Player player, String destination, Dev38Messenger.GroupOperation operation, UUID target) {
        if (!chat.canReadDestination(player, destination) || chat.spaceOwner(player, destination) == null)
            return CompletableFuture.completedFuture(false);
        return switch (operation) {
            case INVITE -> target == null ? CompletableFuture.completedFuture(false)
                    : chat.inviteSpace(player, destination, Bukkit.getPlayer(target));
            case LEAVE -> chat.leaveSpace(player, destination);
            case DELETE -> chat.deleteSpace(player, destination);
            case KICK -> target == null ? CompletableFuture.completedFuture(false) : chat.kickSpace(player, destination, target);
            case TRANSFER -> target == null ? CompletableFuture.completedFuture(false) : chat.transferSpace(player, destination, target);
            case PROMOTE, DEMOTE -> target == null ? CompletableFuture.completedFuture(false)
                    : chat.moderateSpace(player, destination, target, operation == Dev38Messenger.GroupOperation.PROMOTE);
        };
    }

    @Override public CompletionStage<Boolean> saveGroupProfile(Player player, String destination, String label, String description, UUID avatar) {
        return chat.updateSpaceProfile(player, destination, label, description, avatar);
    }

    @Override public CompletionStage<Dev38Messenger.GalleryPoint> latestGallery(Player player, String destination) {
        return chat.canReadDestination(player, destination) ? chat.latestGalleryMessage(player, destination)
                .thenApply(message -> edgeImage(message, true)) : CompletableFuture.completedFuture(null);
    }

    @Override public CompletionStage<Dev38Messenger.Page> collection(Player player, String destination, String cursor, boolean files) {
        if (!chat.canReadDestination(player, destination)) return CompletableFuture.completedFuture(emptyPage());
        ChatStorage.Cursor key = decode(cursor);
        int limit = files ? 4 : 12;
        UUID viewer = player.getUniqueId();
        var request = files ? chat.storage.sharedFiles(viewer, destination, key, limit + 1)
                : chat.storage.pinnedMessages(viewer, destination, key, limit + 1);
        return request.thenCompose(messages -> chat.main(() -> {
            if (!player.isOnline() || !chat.canReadDestination(player, destination)) return emptyPage();
            List<Message> raw = messages.subList(0, Math.min(limit, messages.size()));
            String next = messages.size() > limit ? encode(raw.getLast()) : "";
            return new Dev38Messenger.Page(raw.stream().filter(message -> chat.canReadNow(player, message, true))
                    .map(message -> row(message, "")).toList(), next, "");
        }));
    }

    @Override public CompletionStage<List<Dev38Messenger.SearchHit>> searchMessages(Player player, String filter) {
        if (filter.length() < 3 || filter.length() > 96) return CompletableFuture.completedFuture(List.of());
        var byId = new HashMap<String, String>();
        for (var entry : conversations(player)) byId.put(entry.id(), entry.label());
        var destinations = byId.keySet().stream().sorted().limit(240).toList();
        return chat.storage.searchMessages(player.getUniqueId(), destinations, filter, 24).thenCompose(found -> chat.main(() -> {
            if (!player.isOnline()) return List.of();
            return found.stream().filter(message -> chat.canReadNow(player, message, true))
                    .map(message -> new Dev38Messenger.SearchHit(message.destination(), byId.get(message.destination()), row(message, "")))
                    .toList();
        }));
    }

    private static Dev38Messenger.DirectRecipient recipient(UUID id) {
        String name = Bukkit.getOfflinePlayer(id).getName();
        return new Dev38Messenger.DirectRecipient(id, name == null ? id.toString() : name);
    }

    @Override public boolean callPeer(Player player, UUID peer) {
        var online = Bukkit.getPlayer(peer);
        return online != null && callsAvailable(player) && online.getName().matches("[a-zA-Z0-9_]{1,16}")
                && player.performCommand("expertchat:call player " + online.getName());
    }

    @Override public CompletionStage<Boolean> muteConversation(Player player, String destination, boolean muted) {
        return chat.canReadDestination(player, destination) ? chat.savePreference(player, ChatService.conversationMuteKey(destination),
                Boolean.toString(muted)) : CompletableFuture.completedFuture(false);
    }

    @Override public String openDirect(Player player, UUID recipient) {
        Player peer = Bukkit.getPlayer(recipient);
        if (peer == null || !chat.directAllowed(player, peer)) return null;
        chat.rememberDirect(player, peer);
        return ChatModel.direct(player.getUniqueId(), peer.getUniqueId());
    }

    @Override public CompletionStage<Dev38Messenger.Page> history(Player player, String destination, String filter,
                                                                   Dev38Messenger.HistoryFilter historyFilter, String cursor,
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
        var bounds = new ChatStorage.HistoryBounds(historyFilter.author(), historyFilter.since(), historyFilter.until(), historyFilter.kind());
        return chat.storage.history(viewer, destination, key, older, filter.strip(), limit + 1, bounds)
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
                reactions, record.pinned(), record.media().stream().map(item -> new Dev38Messenger.Attachment(item.id(), item.kind().name())).toList());
    }

    @Override public CompletionStage<Dev38Messenger.GalleryFrame> gallery(Player player, String destination, Dev38Messenger.GalleryPoint point) {
        return chat.visibleRecord(player, point.message(), false).thenCompose(message -> {
            if (message == null || !message.destination().equals(destination)) return CompletableFuture.completedFuture(null);
            var images = galleryImages(message);
            int index = images.indexOf(point);
            if (index < 0) return CompletableFuture.completedFuture(null);
            var previous = index > 0 ? CompletableFuture.completedFuture(images.get(index - 1))
                    : chat.adjacentGalleryMessage(player, message, true).thenApply(candidate -> edgeImage(candidate, true));
            var next = index + 1 < images.size() ? CompletableFuture.completedFuture(images.get(index + 1))
                    : chat.adjacentGalleryMessage(player, message, false).thenApply(candidate -> edgeImage(candidate, false));
            return previous.thenCombine(next, (left, right) -> new Dev38Messenger.GalleryFrame(point, left, right, message.text()));
        });
    }

    private static Dev38Messenger.GalleryPoint edgeImage(Message message, boolean last) {
        if (message == null) return null;
        var images = galleryImages(message);
        return images.isEmpty() ? null : last ? images.getLast() : images.getFirst();
    }

    private static List<Dev38Messenger.GalleryPoint> galleryImages(Message message) {
        return message.media().stream().filter(item -> item.kind() == Content.IMAGE || item.kind() == Content.GIF || item.kind() == Content.STICKER)
                .map(item -> new Dev38Messenger.GalleryPoint(message.id(), item.id())).toList();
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
                || key.equals("hudanchor") && Set.of("TOP_LEFT", "TOP_RIGHT", "BOTTOM_RIGHT").contains(value)
                || key.equals("callhudanchor") && Set.of("TOP_LEFT", "TOP_RIGHT", "BOTTOM_RIGHT").contains(value)
                || key.equals("hudopacity") && Set.of("60", "80", "100").contains(value)
                || key.equals("noticetime") && Set.of("3000", "5000", "8000").contains(value)
                || key.equals("shadowstrength") && Set.of("20", "45", "70").contains(value)
                || key.equals("uiopacity") && Set.of("70", "91", "100").contains(value)
                || key.equals("uiscale") && Set.of("80", "90", "100", "110", "120").contains(value)
                || key.equals("density") && Set.of("compact", "standard", "comfortable").contains(value)
                || key.equals("textsize") && Set.of("small", "standard", "large").contains(value)
                || key.equals(AuroraHudLayout.PREFERENCE) && (value.isEmpty() || AuroraHudLayout.parse(value).isPresent())
                || key.equals("noticevolume") && Set.of("0", "30", "60", "100").contains(value)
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
