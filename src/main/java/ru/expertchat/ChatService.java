package ru.expertchat;

import io.papermc.paper.event.player.ChatEvent;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextReplacementConfig;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Sound;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import ru.expertchat.ChatModel.Card;
import ru.expertchat.ChatModel.Message;
import ru.expertchat.ChatModel.Mode;
import ru.expertchat.ChatModel.Penalty;
import ru.expertchat.ChatModel.Preferences;
import ru.expertchat.api.ChatDeliveryEvent;
import ru.expertchat.api.ExpertChatApi;
import ru.expertchat.media.MediaAttachment;
import ru.expertchat.media.MediaService;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.regex.Pattern;

final class ChatService implements ExpertChatApi, Listener {
    private static final PlainTextComponentSerializer PLAIN = PlainTextComponentSerializer.plainText();
    private static final Pattern LINK = Pattern.compile("(?iu)(?:https?://|www\\.|discord\\.gg/)");
    private static final Pattern PRIVATE_CHANNEL_ID = Pattern.compile("(?:space|group)_[a-f0-9]{24}");
    final ChatStorage storage;
    private final JavaPlugin plugin;
    private final ChatFormatting formatting;
    private final Map<UUID, Session> sessions = new HashMap<>();
    private final Map<String, RegisteredChannel> customChannels = new LinkedHashMap<>();
    private final Map<String, UserSpace> spaces = new LinkedHashMap<>();
    private int spacesCreating;
    private boolean spacesLoaded;
    private boolean spacesLoading;
    private final List<FormatProvider> formatProviders = new ArrayList<>();
    private final List<RestrictionProvider> restrictions = new ArrayList<>();
    private final List<VisibilityProvider> visibility = new ArrayList<>();
    private final Map<ChatStorage.DraftKey, CompletableFuture<UUID>> draftWrites = new HashMap<>();
    private ChatConfig config;
    private ChatPresentation presentation = ChatPresentation.VANILLA;
    private Runnable groupMembershipChanged = () -> {};

    record Query(List<Component> lines, ChatStorage.Cursor next) {}
    record Route(Channel channel, String destination, Player peer) {}
    private record RegisteredChannel(Channel channel, RecipientProvider provider) {}
    private static final class UserSpace {
        final Channel channel;
        final UUID owner;
        final Set<UUID> members;
        final Set<UUID> moderators;
        final String description;
        final UUID avatar;

        UserSpace(Channel channel, UUID owner, Set<UUID> members, String description, UUID avatar, Set<UUID> moderators) {
            this.channel = channel;
            this.owner = owner;
            this.members = new HashSet<>(members);
            this.moderators = Set.copyOf(moderators);
            this.description = description;
            this.avatar = avatar;
        }
    }
    private record Draft(String text, CardType cardType, ItemStack[] items) {}
    private record Selection(Channel channel, String text) {}
    private record Mark(long time, String normalized) {}
    private record Plan(Message message, Card card, Set<UUID> viewers, Component rendered, Player author, Route route) {}

    private static final class Session {
        Preferences preferences;
        List<Penalty> penalties = new ArrayList<>();
        final Map<String, Long> lastChannel = new HashMap<>();
        Mark latest;
        long cardTime;
        UUID reply;
        UUID composerPeer;
        List<ChatStorage.DirectPeer> directPeers = List.of();
    }

    ChatService(JavaPlugin plugin, ChatConfig config, ChatStorage storage) {
        this.plugin = plugin;
        this.config = config;
        this.storage = storage;
        this.formatting = new ChatFormatting(plugin.getLogger());
    }

    static void mainRequired() {
        if (!Bukkit.isPrimaryThread()) {
            throw new IllegalStateException("ExpertChat requires the server thread");
        }
    }

    <T> CompletableFuture<T> main(Supplier<T> operation) {
        if (Bukkit.isPrimaryThread()) {
            try {
                return CompletableFuture.completedFuture(operation.get());
            } catch (RuntimeException failure) {
                return CompletableFuture.failedFuture(failure);
            }
        }
        CompletableFuture<T> result = new CompletableFuture<>();
        try {
            Bukkit.getScheduler().runTask(plugin, () -> {
                try {
                    result.complete(operation.get());
                } catch (RuntimeException failure) {
                    result.completeExceptionally(failure);
                }
            });
        } catch (RuntimeException failure) {
            result.completeExceptionally(failure);
        }
        return result;
    }

    <T> void finish(CompletionStage<T> operation, Consumer<T> success, Runnable fail) {
        operation.whenComplete((value, error) -> main(() -> {
            if (error == null) {
                success.accept(value);
            } else {
                plugin.getLogger().log(Level.WARNING, "ExpertChat operation failed", error);
                fail.run();
            }
            return null;
        }));
    }

    ChatConfig config() { return config; }
    void presentation(ChatPresentation next) { presentation = next; }

    CompletableFuture<List<ru.expertchat.voice.CallHistoryEntry>> callHistory(UUID viewer) { return storage.callHistory(viewer); }
    void groupMembershipChanged(Runnable listener) { groupMembershipChanged = listener; }
    void config(ChatConfig next) {
        for (Channel configured : next.channels().values()) {
            RegisteredChannel runtime = customChannels.get(configured.id());
            if (runtime != null && (configured.scope() != Scope.CUSTOM || runtime.channel.scope() != Scope.CUSTOM)) {
                throw new IllegalArgumentException("The configuration collides with API channel " + configured.id());
            }
        }
        config = next;
    }

    @EventHandler public void join(PlayerJoinEvent event) {
        load(event.getPlayer());
        notification(event.getPlayer(), "join").ifPresent(event::joinMessage);
    }

    @EventHandler public void quit(PlayerQuitEvent event) {
        notification(event.getPlayer(), "quit").ifPresent(event::quitMessage);
        sessions.remove(event.getPlayer().getUniqueId());
    }

    private java.util.Optional<Component> notification(Player player, String kind) {
        String template = config.settings().getString("notifications." + kind, "");
        if (template.isBlank() || (config.settings().getBoolean("integrations.vanish") && player.hasMetadata("vanished")
                && player.getMetadata("vanished").stream().anyMatch(value -> value.asBoolean()))) {
            return java.util.Optional.empty();
        }
        return java.util.Optional.of(net.kyori.adventure.text.minimessage.MiniMessage.miniMessage().deserialize(template.replace("{player}", "<player>"),
                net.kyori.adventure.text.minimessage.tag.resolver.Placeholder.unparsed("player", player.getName())));
    }

    void load(Player player) {
        UUID id = player.getUniqueId();
        Session session = new Session();
        sessions.put(id, session);
        finish(storage.user(id, player.getName()), data -> {
            if (sessions.get(id) == session) {
                session.preferences = data.preferences();
                session.penalties.addAll(data.penalties());
                refreshDirectPeers(player);
                presentation.selected(player);
            }
        }, () -> {
            if (player.isOnline()) {
                config.tell(player, "unavailable");
            }
        });
        if (!spacesLoaded && !spacesLoading) {
            spacesLoading = true;
            finish(storage.spaces(), loaded -> {
                loaded.forEach(this::addSpace);
                spacesLoaded = true;
                presentation.channelsChanged();
                spacesLoading = false;
            }, () -> spacesLoading = false);
        }
    }

    private Session session(Player player) { return sessions.get(player.getUniqueId()); }
    boolean loaded(Player player) { return session(player) != null && session(player).preferences != null && storage.ready(); }
    Preferences preferences(Player player) { return loaded(player) ? session(player).preferences : Preferences.DEFAULT; }

    boolean ready(Player player) {
        if (!player.hasPermission("expertchat.use")) {
            config.tell(player, "denied");
            return false;
        }
        if (!loaded(player)) {
            config.tell(player, "loading");
            return false;
        }
        return true;
    }

    boolean ignores(Player viewer, UUID other) { return preferences(viewer).ignored().contains(other); }

    boolean conversationMuted(Player viewer, String destination) {
        return preferences(viewer).on(conversationMuteKey(destination), false);
    }

    static String conversationMuteKey(String destination) { return "mute:" + destination; }

    UUID spaceOwner(Player viewer, String id) {
        UserSpace space = spaces.get(id);
        return space != null && space.members.contains(viewer.getUniqueId()) ? space.owner : null;
    }

    Set<UUID> spaceModerators(Player viewer, String id) {
        return spaceOwner(viewer, id) == null ? Set.of() : spaces.get(id).moderators;
    }

    List<UUID> spaceMembers(Player viewer, String id) {
        UserSpace space = spaces.get(id);
        return space == null || !space.members.contains(viewer.getUniqueId()) ? List.of()
                : space.members.stream().filter(member -> {
                    Player online = Bukkit.getPlayer(member);
                    return online == null || visible(viewer, online);
                }).toList();
    }

    String spaceDescription(Player viewer, String id) { return spaceOwner(viewer, id) == null ? "" : spaces.get(id).description; }

    UUID spaceAvatar(Player viewer, String id) {
        UUID owner = spaceOwner(viewer, id);
        if (owner == null) return null;
        UUID avatar = spaces.get(id).avatar;
        return avatar == null ? owner : avatar;
    }
    List<ChatStorage.DirectPeer> directPeers(Player player) { return loaded(player) ? session(player).directPeers : List.of(); }

    void refreshDirectPeers(Player player) {
        Session session = session(player);
        if (session == null) {
            return;
        }
        finish(storage.directPeers(player.getUniqueId()), peers -> {
            if (session(player) == session) {
                session.directPeers = peers;
            }
        }, () -> {});
    }

    void rememberDirect(Player player, Player peer) {
        Session session = session(player);
        if (session == null) {
            return;
        }
        List<ChatStorage.DirectPeer> values = new ArrayList<>();
        values.add(new ChatStorage.DirectPeer(peer.getUniqueId(), peer.getName()));
        session.directPeers.stream().filter(entry -> !entry.player().equals(peer.getUniqueId())).limit(71).forEach(values::add);
        session.directPeers = List.copyOf(values);
    }

    boolean visible(Player observer, Player target) {
        if (config.settings().getBoolean("integrations.vanish") && !observer.canSee(target)) {
            return false;
        }
        for (VisibilityProvider provider : List.copyOf(visibility)) {
            try {
                if (!provider.visible(observer, target)) {
                    return false;
                }
            } catch (RuntimeException failure) {
                plugin.getLogger().warning("ExpertChat visibility provider failed: " + failure.getClass().getSimpleName());
                return false;
            }
        }
        return true;
    }

    void putPreference(Player player, String key, String value, Runnable done) {
        if (!ready(player)) {
            return;
        }
        finish(savePreference(player, key, value), saved -> {
            if (saved) done.run();
        }, () -> config.tell(player, "unavailable"));
    }

    CompletableFuture<Boolean> savePreference(Player player, String key, String value) {
        if (!loaded(player) || !player.hasPermission("expertchat.use")) {
            return CompletableFuture.completedFuture(false);
        }
        Session session = session(player);
        return storage.preference(player.getUniqueId(), key, value).thenCompose(result -> main(() -> {
            if (session(player) == session) {
                session.preferences = session.preferences.set(key, value);
                return true;
            }
            return false;
        }));
    }

    void toggleIgnore(Player player, UUID other, String name) {
        if (!ready(player) || player.getUniqueId().equals(other)) {
            return;
        }
        Session session = session(player);
        session.preferences = session.preferences.toggleIgnore(other);
        boolean ignoring = session.preferences.ignored().contains(other);
        if (plugin instanceof ExpertChatPlugin chatPlugin) chatPlugin.recheckCalls();
        finish(storage.ignore(player.getUniqueId(), other, ignoring), result -> config.tell(player, ignoring ? "ignored" : "unignored", name), () -> {
            if (session(player) == session && session.preferences.ignored().contains(other) == ignoring) {
                session.preferences = session.preferences.toggleIgnore(other);
                if (plugin instanceof ExpertChatPlugin chatPlugin) chatPlugin.recheckCalls();
            }
            config.tell(player, "unavailable");
        });
    }

    Channel channel(String id) {
        if (id == null) return null;
        UserSpace space = spaces.get(id);
        if (PRIVATE_CHANNEL_ID.matcher(id).matches()) return space == null ? null : space.channel;
        Channel configured = config.channels().get(id);
        RegisteredChannel custom = customChannels.get(id);
        return configured != null ? configured : custom == null ? null : custom.channel;
    }

    private Collection<Channel> allChannels() {
        List<Channel> all = new ArrayList<>();
        config.channels().values().stream().filter(channel -> !PRIVATE_CHANNEL_ID.matcher(channel.id()).matches()).forEach(all::add);
        customChannels.values().stream().map(RegisteredChannel::channel)
                .filter(channel -> !config.channels().containsKey(channel.id())).forEach(all::add);
        spaces.values().stream().map(space -> space.channel).forEach(all::add);
        return all;
    }

    private void addSpace(ChatStorage.Space saved) {
        if (PRIVATE_CHANNEL_ID.matcher(saved.id()).matches()) {
            Channel channel = new Channel(saved.id(), saved.label(), "#", Scope.CUSTOM, "global", 0,
                    Map.of(), Set.of(), "", "", "", java.util.EnumSet.allOf(Content.class), 0, 0, true);
            spaces.put(saved.id(), new UserSpace(channel, saved.owner(), saved.members(), saved.description(), saved.avatar(), saved.moderators()));
        }
    }

    CompletableFuture<String> createSpace(Player owner, String label) {
        return createSpace(owner, label, Set.of(), false);
    }

    CompletableFuture<String> createSpace(Player owner, String label, Set<UUID> invitees, boolean group) {
        mainRequired();
        if (!readyToCreateSpace(owner, label) || invitees.size() > 15 || group && invitees.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }
        for (UUID id : invitees) {
            Player peer = Bukkit.getPlayer(id);
            if (peer == null || !directAllowed(owner, peer)) return CompletableFuture.completedFuture(null);
        }
        String id = (group ? "group_" : "space_") + UUID.randomUUID().toString().replace("-", "").substring(0, 24);
        spacesCreating++;
        return storage.createSpace(id, label.strip(), owner.getUniqueId(), Set.copyOf(invitees)).whenComplete((saved, error) ->
                main(() -> --spacesCreating)).thenCompose(saved -> main(() -> {
            addSpace(saved);
            presentation.selected(owner);
            for (UUID target : invitees) {
                Player peer = Bukkit.getPlayer(target);
                if (peer != null) notifySpaceInvite(peer, id, saved.label());
            }
            return saved.id();
        }));
    }

    private boolean readyToCreateSpace(Player owner, String label) {
        return owner.hasPermission("expertchat.use") && loaded(owner) && spacesLoaded && validSpaceLabel(label)
                && spaces.size() + spacesCreating < 128;
    }

    CompletableFuture<Boolean> inviteSpace(Player inviter, String id, Player target) {
        UserSpace space = spaces.get(id);
        if (space == null || !space.members.contains(inviter.getUniqueId()) || target == null
                || space.members.contains(target.getUniqueId()) || !visible(inviter, target)) {
            return CompletableFuture.completedFuture(false);
        }
        return storage.inviteSpace(id, inviter.getUniqueId(), target.getUniqueId()).thenCompose(ok -> main(() -> {
            if (ok && target.isOnline()) {
                notifySpaceInvite(target, id, space.channel.label());
            }
            return ok;
        }));
    }

    private void notifySpaceInvite(Player target, String id, String label) {
        boolean ru = target.locale().getLanguage().equals("ru");
        target.sendMessage(Component.text((ru ? "Приглашение в «" : "Invitation to «") + label + "». ", NamedTextColor.AQUA)
                .append(Component.text(ru ? "[Войти]" : "[Join]", NamedTextColor.GREEN)
                        .clickEvent(ClickEvent.runCommand("/chat space accept " + id)))
                .append(Component.text(ru ? " [Отклонить]" : " [Decline]", NamedTextColor.GRAY)
                        .clickEvent(ClickEvent.runCommand("/chat space decline " + id))));
    }

    CompletableFuture<Boolean> acceptSpace(Player player, String id) {
        UserSpace space = spaces.get(id);
        if (space == null) return CompletableFuture.completedFuture(false);
        return refreshSpaces(storage.acceptSpace(id, player.getUniqueId()));
    }

    CompletableFuture<Boolean> leaveSpace(Player player, String id) {
        UserSpace space = spaces.get(id);
        if (space == null || space.owner.equals(player.getUniqueId())) return CompletableFuture.completedFuture(false);
        return refreshSpaces(storage.leaveSpace(id, player.getUniqueId()));
    }

    CompletableFuture<Boolean> declineSpace(Player player, String id) {
        return storage.declineSpace(id, player.getUniqueId());
    }

    CompletableFuture<Boolean> renameSpace(Player player, String id, String label) {
        if (!validSpaceLabel(label)) return CompletableFuture.completedFuture(false);
        return refreshSpaces(storage.renameSpace(id, player.getUniqueId(), label.strip()));
    }

    CompletableFuture<Boolean> updateSpaceProfile(Player player, String id, String label, String description, UUID avatar) {
        if (!player.getUniqueId().equals(spaceOwner(player, id)) || !validSpaceLabel(label)
                || description.length() > 140 || description.codePoints().anyMatch(Character::isISOControl))
            return CompletableFuture.completedFuture(false);
        return refreshSpaces(storage.updateSpaceProfile(id, player.getUniqueId(), label.strip(), description.strip(), avatar));
    }

    CompletableFuture<Boolean> deleteSpace(Player player, String id) {
        return refreshSpaces(storage.deleteSpace(id, player.getUniqueId()));
    }

    CompletableFuture<Boolean> transferSpace(Player player, String id, UUID target) {
        return refreshSpaces(storage.transferSpace(id, player.getUniqueId(), target));
    }

    CompletableFuture<Boolean> kickSpace(Player player, String id, UUID target) {
        return refreshSpaces(storage.removeSpaceMember(id, player.getUniqueId(), target));
    }

    CompletableFuture<Boolean> moderateSpace(Player player, String id, UUID target, boolean enabled) {
        return refreshSpaces(storage.moderateSpace(id, player.getUniqueId(), target, enabled));
    }

    private static boolean validSpaceLabel(String label) {
        return label != null && !label.isBlank() && label.strip().length() <= 48
                && label.codePoints().noneMatch(Character::isISOControl);
    }

    private CompletableFuture<Boolean> refreshSpaces(CompletableFuture<Boolean> change) {
        return change.thenCompose(applied -> applied ? storage.spaces().thenCompose(current -> main(() -> {
            spaces.clear();
            current.forEach(this::addSpace);
            groupMembershipChanged.run();
            presentation.channelsChanged();
            return true;
        })) : CompletableFuture.completedFuture(false));
    }

    boolean isSpaceMember(String id, UUID player) {
        UserSpace space = spaces.get(id);
        return space != null && space.members.contains(player);
    }

    boolean canJoinGroupChat(String id, Player player) {
        return id != null && id.startsWith("group_") && loaded(player)
                && player.hasPermission("expertchat.use") && isSpaceMember(id, player.getUniqueId());
    }

    Channel selected(Player player) {
        var preferences = preferences(player);
        Channel preferred = channel(preferences.mode() == Mode.PREFIX ? config.defaultChannel()
                : preferences.get("channel", config.defaultChannel()));
        if (preferred != null && mayUseChannel(player, preferred)) {
            return preferred;
        }
        Channel primary = channel(config.defaultChannel());
        return mayUseChannel(player, primary) ? primary : allChannels().stream().filter(entry -> mayUseChannel(player, entry)).findFirst().orElse(primary);
    }

    void select(Player player, String id) {
        Channel value = channel(id);
        if (value == null || !mayUseChannel(player, value)) {
            config.tell(player, "denied");
            return;
        }
        if (!ready(player)) return;
        Session session = session(player);
        finish(storage.channelSelection(player.getUniqueId(), id), ignored -> {
            if (session(player) == session) {
                session.composerPeer = null;
                session.preferences = session.preferences.set("channel", id).set("mode", Mode.TOGGLE.name());
                config.tell(player, "channel", value.label());
                presentation.selected(player);
            }
        }, () -> config.tell(player, "unavailable"));
    }

    void setMode(Player player, Mode mode) {
        putPreference(player, "mode", mode.name(), () -> {
            session(player).composerPeer = null;
            config.tell(player, "setting", "mode", mode.name());
            presentation.selected(player);
        });
    }

    UUID composerPeer(Player player) {
        return loaded(player) ? session(player).composerPeer : null;
    }

    void selectDirect(Player player, UUID recipient) {
        if (!ready(player)) return;
        Player peer = Bukkit.getPlayer(recipient);
        if (peer == null || !directAllowed(player, peer)) {
            config.tell(player, "not-found");
            return;
        }
        session(player).composerPeer = recipient;
        rememberDirect(player, peer);
        config.tell(player, "channel", "@" + peer.getName());
        presentation.selected(player);
    }

    private Selection routeInput(Player author, String raw) {
        Channel channel = selected(author);
        if (preferences(author).mode() == Mode.PREFIX) {
            Channel global = config.channels().get(config.globalChannel());
            if (raw.startsWith("\\" + global.symbol())) {
                return new Selection(channel, raw.substring(1));
            }
            if (raw.startsWith(global.symbol())) {
                return new Selection(global, raw.substring(global.symbol().length()).stripLeading());
            }
        }
        return new Selection(channel, raw);
    }

    private boolean mayUseChannel(Player player, Channel channel) {
        return player.hasPermission("expertchat.use") && permission(player, channel.sendPermission())
                && permission(player, channel.readPermission()) && allowedWorld(player, channel)
                && (channel.scope() != Scope.CUSTOM || customChannels.containsKey(channel.id())
                    || isSpaceMember(channel.id(), player.getUniqueId()));
    }

    private boolean canReceive(Player player, Channel channel) {
        return player.hasPermission("expertchat.use") && permission(player, channel.readPermission()) && allowedWorld(player, channel)
                && (channel.scope() != Scope.CUSTOM || customChannels.containsKey(channel.id())
                    || isSpaceMember(channel.id(), player.getUniqueId()));
    }

    boolean canHistory(Player player, Channel channel) {
        return loaded(player) && channel != null && canReceive(player, channel) && permission(player, channel.historyPermission());
    }

    private static boolean permission(Player player, String permission) {
        return permission.isEmpty() || player.hasPermission(permission);
    }

    private static boolean allowedWorld(Player player, Channel channel) {
        return channel.worlds().isEmpty() || channel.worlds().contains(player.getWorld().getName());
    }

    boolean restricted(Player player, Restriction type) {
        if (player == null) {
            return false;
        }
        Session session = session(player);
        if (session == null || session.preferences == null) {
            return true;
        }
        long now = System.currentTimeMillis();
        if (session.penalties.stream().anyMatch(penalty -> penalty.kind() == type && penalty.active(now))) {
            return true;
        }
        if (type == Restriction.MUTE && config.settings().getBoolean("integrations.essentials-mutes", true) && essentialsMuted(player)) {
            return true;
        }
        for (RestrictionProvider provider : List.copyOf(restrictions)) {
            try {
                if (provider.blocked(player, type)) {
                    return true;
                }
            } catch (RuntimeException failure) {
                plugin.getLogger().warning("ExpertChat restriction provider failed: " + failure.getClass().getSimpleName());
                return true;
            }
        }
        return false;
    }

    private boolean essentialsMuted(Player player) {
        var essentials = Bukkit.getPluginManager().getPlugin("Essentials");
        if (essentials == null || !essentials.isEnabled()) {
            return false;
        }
        try {
            Object user = essentials.getClass().getMethod("getUser", Player.class).invoke(essentials, player);
            return user != null && Boolean.TRUE.equals(user.getClass().getMethod("isMuted").invoke(user));
        } catch (ReflectiveOperationException | LinkageError failure) {
            plugin.getLogger().fine("ExpertChat could not query Essentials mute state: " + failure.getClass().getSimpleName());
            return true;
        }
    }

    boolean allowedKind(Player player, Content kind, boolean direct) {
        if (restricted(player, Restriction.MUTE) || direct && restricted(player, Restriction.DM_MUTE)) {
            return false;
        }
        return switch (kind) {
            case TEXT -> true;
            case CARD -> !restricted(player, Restriction.CARD_MUTE);
            case FILE -> !restricted(player, Restriction.MEDIA_MUTE);
            case IMAGE -> !restricted(player, Restriction.MEDIA_MUTE) && !restricted(player, Restriction.IMAGE_MUTE);
            case GIF -> !restricted(player, Restriction.MEDIA_MUTE) && !restricted(player, Restriction.GIF_MUTE);
            case VOICE -> !restricted(player, Restriction.MEDIA_MUTE) && !restricted(player, Restriction.VOICE_MUTE);
            case STICKER -> !restricted(player, Restriction.MEDIA_MUTE) && !restricted(player, Restriction.STICKER_MUTE);
        };
    }

    private static Route route(Channel channel) { return new Route(channel, channel.id(), null); }
    private static Route route(Player author, Player peer) { return new Route(null, ChatModel.direct(author.getUniqueId(), peer.getUniqueId()), peer); }
    UUID directPeer(Player player, String destination) {
        if (!destination.startsWith("dm:") || destination.length() != 76) {
            return null;
        }
        try {
            String[] pair = destination.substring(3).split(":", -1);
            if (pair.length != 2) {
                return null;
            }
            UUID first = UUID.fromString(pair[0]);
            UUID second = UUID.fromString(pair[1]);
            UUID id = player.getUniqueId();
            if (first.equals(second) || !destination.equals(ChatModel.direct(first, second))) {
                return null;
            }
            return id.equals(first) ? second : id.equals(second) ? first : null;
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    Route bridgeRoute(Player player, String destination) {
        Channel channel = channel(destination);
        if (channel != null) {
            return mayUseChannel(player, channel) ? route(channel) : null;
        }
        UUID peerId = directPeer(player, destination);
        Player peer = peerId == null ? null : Bukkit.getPlayer(peerId);
        return peer == null || !directAllowed(player, peer) ? null : route(player, peer);
    }

    boolean canReadDestination(Player player, String destination) {
        Channel channel = channel(destination);
        if (channel != null) {
            return canHistory(player, channel);
        }
        UUID peer = directPeer(player, destination);
        Player online = peer == null ? null : Bukkit.getPlayer(peer);
        return loaded(player) && player.hasPermission("expertchat.use") && player.hasPermission("expertchat.dm")
                && peer != null && !ignores(player, peer)
                && (online == null || visible(player, online) && visible(online, player) && !ignores(online, player.getUniqueId()));
    }

    Set<UUID> activityViewers(Player player, String destination) {
        Route route = bridgeRoute(player, destination);
        return route == null || !allowedKind(player, Content.TEXT, route.peer != null)
                || !preferences(player).on("typing", true) ? Set.of() : receivers(player, route);
    }

    boolean directAllowed(Player author, Player peer) {
        return author != peer && loaded(peer) && author.hasPermission("expertchat.dm") && peer.hasPermission("expertchat.dm")
                && preferences(peer).on("privatemessages", true)
                && visible(author, peer) && visible(peer, author) && !ignores(peer, author.getUniqueId()) && !ignores(author, peer.getUniqueId());
    }

    private Set<UUID> receivers(Player author, Route route) {
        if (route.peer != null) {
            return Set.of(author.getUniqueId(), route.peer.getUniqueId());
        }
        Channel channel = route.channel;
        Set<UUID> result = new HashSet<>();
        Collection<UUID> custom = List.of();
        if (channel.scope() == Scope.CUSTOM) {
            RegisteredChannel registration = customChannels.get(channel.id());
            if (registration != null) {
                try {
                    custom = Set.copyOf(registration.provider.resolve(author));
                } catch (RuntimeException failure) {
                    plugin.getLogger().warning("ExpertChat channel recipient provider failed: " + failure.getClass().getSimpleName());
                    return result;
                }
            } else {
                UserSpace space = spaces.get(channel.id());
                if (space == null) return result;
                custom = Set.copyOf(space.members);
            }
        }
        Location origin = author != null && channel.scope() == Scope.RADIUS ? author.getLocation() : null;
        for (Player viewer : Bukkit.getOnlinePlayers()) {
            if (!canReceive(viewer, channel) || author != null && (!visible(viewer, author) || !loaded(viewer) || ignores(viewer, author.getUniqueId()))) {
                continue;
            }
            boolean inScope = switch (channel.scope()) {
                case SERVER, PERMISSION -> true;
                case WORLD -> author == null ? !channel.worlds().isEmpty()
                        : channel.worlds().isEmpty() ? viewer.getWorld() == author.getWorld() : true;
                case RADIUS -> {
                    double radius = author == null ? -1 : channel.worldRadius().getOrDefault(author.getWorld().getName(), channel.radius());
                    yield origin != null && viewer.getWorld() == origin.getWorld() && viewer.getLocation().distanceSquared(origin) <= radius * radius;
                }
                case CUSTOM -> custom.contains(viewer.getUniqueId());
            };
            if (inScope || author == viewer) {
                result.add(viewer.getUniqueId());
            }
        }
        return result;
    }

    private Draft draft(Player author, String text) {
        for (CardType type : CardType.values()) {
            String marker = config.settings().getString("cards.markers." + type.name().toLowerCase(Locale.ROOT), "");
            if (!marker.isEmpty() && text.contains(marker)) {
                return new Draft(text.replace(marker, "").strip(), type, itemContents(author, type));
            }
        }
        return new Draft(text, null, null);
    }

    static ItemStack[] itemContents(Player author, CardType type) {
        return switch (type) {
            case ITEM -> new ItemStack[] {author.getInventory().getItemInMainHand()};
            case INVENTORY -> author.getInventory().getContents();
            case ENDER -> author.getEnderChest().getContents();
        };
    }

    private boolean mayCard(Player player, CardType type) {
        return player.hasPermission("expertchat.card." + type.name().toLowerCase(Locale.ROOT))
                && (type != CardType.ENDER || config.settings().getBoolean("cards.ender-enabled"));
    }

    private Plan prepare(Player author, Route route, Draft draft, Component nativeBody, UUID reply, UUID messageId,
                         Content kind, UUID attachment) {
        return prepare(author, route, draft, nativeBody, reply, messageId, kind, attachment, viewer -> true);
    }

    private Plan prepare(Player author, Route route, Draft draft, Component nativeBody, UUID reply, UUID messageId,
                         Content kind, UUID attachment, Predicate<UUID> receivesInput) {
        if (!ready(author)) {
            return null;
        }
        String text = draft.text;
        if (route.peer != null ? !directAllowed(author, route.peer)
                || kind != Content.TEXT && !config.directAttachments().contains(kind)
                : !mayUseChannel(author, route.channel) || kind != Content.TEXT && !route.channel.attachments().contains(kind)) {
            config.tell(author, "denied");
            return null;
        }
        if (!allowedKind(author, kind, route.peer != null)) {
            config.tell(author, "muted");
            return null;
        }
        if (draft.cardType != null && !mayCard(author, draft.cardType)) {
            config.tell(author, "denied");
            return null;
        }
        if (kind == Content.TEXT && text.isBlank()) {
            config.tell(author, "empty");
            return null;
        }
        Component textBody = nativeBody == null ? formatting.playerInput(author, text) : nativeBody;
        if (!filter(author, text, PLAIN.serialize(textBody))) {
            config.tell(author, "filtered");
            return null;
        }
        long now = System.currentTimeMillis();
        Session session = session(author);
        if (!author.hasPermission("expertchat.moderation.bypass") && !rateAllowed(session, route, kind, text, now)) {
            config.tell(author, "slow");
            return null;
        }
        ChatCards.Preview preview = draft.cardType == null ? null : ChatCards.capture(config, author, draft.cardType, draft.items, messageId);
        if (draft.cardType != null && preview == null) {
            config.tell(author, "card-empty");
            return null;
        }
        if (preview != null) {
            textBody = append(textBody, preview.component());
            attachment = preview.card().id();
        } else if (kind != Content.TEXT) {
            textBody = append(textBody, config.text("media-" + kind.name().toLowerCase(Locale.ROOT)));
        }
        if (reply != null) {
            textBody = Component.text("↪ ", NamedTextColor.GRAY).append(textBody);
        }
        textBody = textBody.replaceText(TextReplacementConfig.builder().match(Pattern.compile("(?<![a-zA-Z0-9_])@[a-zA-Z0-9_]{1,16}"))
                .replacement(builder -> builder.colorIfAbsent(NamedTextColor.AQUA)).build());
        Set<UUID> viewers = new HashSet<>(receivers(author, route));
        viewers.removeIf(receivesInput.negate());
        if (viewers.isEmpty() || !deliveryEvent(messageId, author, route.destination, kind, textBody, viewers)) {
            return null;
        }
        session.lastChannel.put(route.destination, now);
        session.latest = new Mark(now, normalize(text));
        if (kind == Content.CARD) {
            session.cardTime = now;
        }
        UUID peer = route.peer == null ? null : route.peer.getUniqueId();
        Message message = new Message(messageId, route.destination, author.getUniqueId(), author.getName(), peer,
                author.getWorld().getName(), kind, text, textBody, now, reply, attachment, 0, false, false);
        return new Plan(message, preview == null ? null : preview.card(), Set.copyOf(viewers),
                formatting.template(config, route.channel, author, route.peer, formatProviders, textBody), author, route);
    }

    private static Component append(Component left, Component right) {
        return PLAIN.serialize(left).isBlank() ? right : left.append(Component.space()).append(right);
    }

    private boolean deliveryEvent(UUID id, Player author, String dest, Content kind, Component body, Set<UUID> recipients) {
        ChatDeliveryEvent event = new ChatDeliveryEvent(id, author, dest, kind, body, recipients);
        Bukkit.getPluginManager().callEvent(event);
        return !event.isCancelled();
    }

    private boolean rateAllowed(Session session, Route route, Content kind, String text, long now) {
        var settings = config.settings();
        long previous = session.lastChannel.getOrDefault(route.destination, 0L);
        long cooldown = route.channel == null ? 0 : Math.max(route.channel.cooldownSeconds(), route.channel.slowmodeSeconds()) * 1000L;
        if (now - previous < cooldown || kind == Content.CARD && now - session.cardTime < settings.getInt("cards.cooldown-seconds") * 1000L) {
            return false;
        }
        Mark mark = session.latest;
        if (mark == null) {
            return true;
        }
        long elapsed = now - mark.time;
        return elapsed >= settings.getInt("moderation.spam-seconds") * 1000L
                && (text.isBlank() || !mark.normalized.equals(normalize(text)) || elapsed >= settings.getInt("moderation.repeated-seconds") * 1000L);
    }

    private static String normalize(String text) {
        return Normalizer.normalize(text.strip(), Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
    }

    private boolean filter(Player author, String raw, String visible) {
        var settings = config.settings();
        int length = raw.codePointCount(0, raw.length());
        if (length > settings.getInt("chat.max-length") || raw.codePoints().anyMatch(
                character -> Character.isISOControl(character) || character == '§'
                        || character >= 0x202A && character <= 0x202E || character >= 0x2066 && character <= 0x2069)) {
            return false;
        }
        if (author.hasPermission("expertchat.moderation.bypass")) return true;
        String lower = normalize(visible);
        if (!settings.getBoolean("moderation.allow-links") && (LINK.matcher(lower).find() || LINK.matcher(normalize(raw)).find())) {
            return false;
        }
        for (String word : settings.getStringList("moderation.blocked-words")) {
            String blocked = normalize(word);
            if (!blocked.isBlank() && (lower.contains(blocked) || normalize(raw).contains(blocked))) {
                return false;
            }
        }
        long letters = visible.codePoints().filter(Character::isLetter).count();
        long upper = visible.codePoints().filter(Character::isUpperCase).count();
        return letters == 0 || letters < settings.getInt("moderation.caps-min-letters")
                || upper * 100 <= letters * settings.getInt("moderation.caps-max-percent");
    }

    // ChatEvent carries the cancellation and audience from Bukkit and Paper's asynchronous listeners.
    @SuppressWarnings("deprecation")
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onChat(ChatEvent event) {
        event.setCancelled(true);
        Player author = event.getPlayer();
        if (!ready(author)) {
            return;
        }
        Set<UUID> viewers = new HashSet<>();
        boolean echoConsole = false;
        for (Audience audience : event.viewers()) {
            if (audience instanceof Player player) {
                viewers.add(player.getUniqueId());
            } else if (audience instanceof ConsoleCommandSender) {
                echoConsole = true;
            }
        }

        String original = PLAIN.serialize(event.message());
        UUID recipient = composerPeer(author);
        Player peer = recipient == null ? null : Bukkit.getPlayer(recipient);
        if (recipient != null && peer == null) {
            config.tell(author, "not-found");
            return;
        }
        Selection selection = recipient == null ? routeInput(author, original) : null;
        Draft draft = draft(author, selection == null ? original : selection.text);
        Route route = selection == null ? route(author, peer) : route(selection.channel);
        Component originalBody = draft.text.equals(original) && !author.hasPermission("expertchat.format") ? event.message() : null;
        Plan plan = prepare(author, route, draft, originalBody, null, UUID.randomUUID(),
                draft.cardType == null ? Content.TEXT : Content.CARD, null, viewers::contains);
        boolean sendToConsole = recipient == null && echoConsole;
        finish(publish(plan, pending -> deliver(pending, false, sendToConsole)), ignored -> {}, () -> {
            if (author.isOnline()) config.tell(author, "unavailable");
        });
    }

    CompletableFuture<UUID> text(Player author, Player peer, String input, UUID reply) {
        Selection selection = routeInput(author, input);
        Draft draft = draft(author, peer == null && reply == null ? selection.text : input);
        Route route = peer == null ? route(selection.channel) : route(author, peer);
        Plan plan = prepare(author, route, draft, null, reply, UUID.randomUUID(), draft.cardType == null ? Content.TEXT : Content.CARD, null);
        return publish(plan);
    }

    CompletableFuture<UUID> answer(Player author, Message parent, String input) {
        Player peer = parent.direct() ? Bukkit.getPlayer(author.getUniqueId().equals(parent.author()) ? parent.peer() : parent.author()) : null;
        Channel channel = parent.direct() ? null : channel(parent.destination());
        if (parent.direct() ? peer == null : channel == null) {
            config.tell(author, "not-found");
            return CompletableFuture.completedFuture(null);
        }
        Route route = parent.direct() ? route(author, peer) : route(channel);
        Draft draft = draft(author, input);
        return publish(prepare(author, route, draft, null, parent.id(), UUID.randomUUID(), draft.cardType == null ? Content.TEXT : Content.CARD, null));
    }

    CompletableFuture<UUID> media(Player author, Player peer, UUID id, Content kind, String caption, UUID attachment,
                                 java.util.function.Function<UUID, CompletableFuture<Boolean>> activate) {
        Selection selection = routeInput(author, caption);
        Route route = peer == null ? route(selection.channel) : route(author, peer);
        Plan plan = prepare(author, route, new Draft(peer == null ? selection.text : caption, null, null), null,
                null, id, kind, attachment);
        if (plan == null) {
            return CompletableFuture.completedFuture(null);
        }
        return activate.apply(id).thenCompose(active -> active ? publish(plan) : CompletableFuture.completedFuture(null));
    }

    CompletableFuture<UUID> bridgeDraft(Player author, UUID sessionId, long requestId, String wireScope, String destination,
                                        String text, UUID reply, List<UUID> attachments, MediaService media) {
        var requested = List.copyOf(attachments);
        if (!ready(author) || requestId < 0 || requested.size() > 8 || Set.copyOf(requested).size() != requested.size()) {
            return CompletableFuture.completedFuture(null);
        }
        ChatStorage.DraftKey key = new ChatStorage.DraftKey(author.getUniqueId(), sessionId, requestId);
        CompletableFuture<UUID> current = draftWrites.get(key);
        if (current != null) {
            return current;
        }
        if (draftWrites.size() >= 256) {
            return CompletableFuture.completedFuture(null);
        }
        CompletableFuture<UUID> result = new CompletableFuture<>();
        draftWrites.put(key, result);
        MediaService.UiScope scope = new MediaService.UiScope(sessionId, wireScope);
        storage.draft(key).thenCompose(existing -> {
            if (existing != null) {
                return existing.pending() ? resumeDraft(author, existing) : CompletableFuture.completedFuture(existing.message().id());
            }
            return main(() -> submitNewDraft(author, destination, text, reply, requested, scope, key, media)).thenCompose(stage -> stage);
        }).whenComplete((id, error) -> {
            if (error == null) {
                result.complete(id);
            } else {
                result.completeExceptionally(error);
            }
            main(() -> {
                draftWrites.remove(key, result);
                return null;
            });
        });
        return result;
    }

    private CompletableFuture<UUID> submitNewDraft(Player author, String destination, String text, UUID reply, List<UUID> attachments,
                                                   MediaService.UiScope scope, ChatStorage.DraftKey key, MediaService media) {
        UUID message = UUID.randomUUID();
        CompletableFuture<Boolean> replyAllowed = reply == null ? CompletableFuture.completedFuture(true)
                : visibleRecord(author, reply, false).thenApply(parent -> parent != null && parent.destination().equals(destination));
        return replyAllowed.thenCompose(allowed -> {
            if (!allowed) {
                return CompletableFuture.completedFuture(null);
            }
            if (attachments.isEmpty()) {
                return main(() -> bridgePlan(author, destination, text, reply, message, List.of()))
                        .thenCompose(plan -> publishDraft(key, plan));
            }
            var reserved = new ArrayList<MediaAttachment>(attachments.size());
            CompletableFuture<Boolean> staged = CompletableFuture.completedFuture(true);
            for (UUID attachment : attachments) {
                staged = staged.thenCompose(ok -> !ok ? CompletableFuture.completedFuture(false)
                        : media.reserveUiAttachment(author.getUniqueId(), scope, attachment, message).thenApply(item -> {
                            item.ifPresent(reserved::add);
                            return item.isPresent();
                        }));
            }
            return staged.thenCompose(ok -> {
                if (!ok) return CompletableFuture.<UUID>completedFuture(null);
                return main(() -> bridgePlan(author, destination, text, reply, message, reserved)).thenCompose(plan -> {
                    if (plan == null) return CompletableFuture.completedFuture(null);
                    CompletableFuture<Boolean> active = CompletableFuture.completedFuture(true);
                    for (UUID attachment : attachments) active = active.thenCompose(success -> success
                            ? media.activateAttachment(attachment, message) : CompletableFuture.completedFuture(false));
                    return active.thenCompose(success -> success ? publishDraft(key, plan) : CompletableFuture.completedFuture(null));
                });
            }).handle(DraftResult::new).thenCompose(outcome -> {
                if (message.equals(outcome.id())) return CompletableFuture.completedFuture(message);
                return storage.draftReceipt(key).thenCompose(receipt -> message.equals(receipt)
                        ? CompletableFuture.completedFuture(null) : media.restoreUiDraft(attachments, message))
                        .thenCompose(done -> outcome.error() == null ? CompletableFuture.completedFuture(outcome.id())
                                : CompletableFuture.failedFuture(outcome.error()));
            });
        });
    }

    private record DraftResult(UUID id, Throwable error) {}

    private Plan bridgePlan(Player author, String destination, String input, UUID reply, UUID id, List<MediaAttachment> media) {
        Route route = bridgeRoute(author, destination);
        if (!author.isOnline() || route == null || !canReadDestination(author, destination)
                || !media.isEmpty() && !author.hasPermission("expertchat.media.upload")) {
            return null;
        }
        Draft draft = media.isEmpty() ? draft(author, input) : new Draft(input, null, null);
        var descriptors = media.stream().map(item -> new ChatModel.Media(item.id(), Content.valueOf(item.kind().name()))).toList();
        var permitted = route.peer == null ? route.channel.attachments() : config.directAttachments();
        if (descriptors.stream().anyMatch(item -> !permitted.contains(item.kind()) || !allowedKind(author, item.kind(), route.peer != null))) return null;
        var primary = descriptors.isEmpty() ? null : descriptors.getFirst();
        Content kind = primary != null ? primary.kind() : draft.cardType == null ? Content.TEXT : Content.CARD;
        var plan = prepare(author, route, draft, null, reply, id, kind, primary == null ? null : primary.id());
        if (plan == null || descriptors.size() < 2) return plan;
        var message = plan.message();
        var withExtras = new Message(message.id(), message.destination(), message.author(), message.authorName(), message.peer(),
                message.world(), message.kind(), message.text(), message.body(), message.created(), message.reply(), message.attachment(),
                message.edited(), message.deleted(), message.pinned(), descriptors.subList(1, descriptors.size()));
        return new Plan(withExtras, plan.card(), plan.viewers(), plan.rendered(), plan.author(), plan.route());
    }

    private CompletableFuture<UUID> publishDraft(ChatStorage.DraftKey key, Plan plan) {
        if (plan == null) {
            return CompletableFuture.completedFuture(null);
        }
        return storage.saveDraft(key, plan.message, plan.card).thenCompose(saved -> {
            if (!saved.created()) {
                return resumeDraft(plan.author, key);
            }
            return main(() -> deliver(plan)).thenCompose(viewers -> completeDelivery(plan, viewers));
        });
    }

    private CompletableFuture<UUID> publish(Plan plan) {
        return publish(plan, this::deliver);
    }

    private CompletableFuture<UUID> publish(Plan plan, Function<Plan, Set<UUID>> delivery) {
        return plan == null ? CompletableFuture.completedFuture(null)
                : storage.savePending(plan.message, plan.card).thenCompose(id -> main(() -> delivery.apply(plan)))
                        .thenCompose(viewers -> completeDelivery(plan, viewers));
    }

    private CompletableFuture<UUID> resumeDraft(Player author, ChatStorage.DraftKey key) {
        return storage.draft(key).thenCompose(existing -> existing == null ? CompletableFuture.completedFuture(null)
                : existing.pending() ? resumeDraft(author, existing) : CompletableFuture.completedFuture(existing.message().id()));
    }

    private CompletableFuture<UUID> resumeDraft(Player author, ChatStorage.DraftState existing) {
        return main(() -> resumePlan(author, existing.message())).thenCompose(plan -> plan == null
                ? CompletableFuture.completedFuture(null)
                : main(() -> deliver(plan)).thenCompose(viewers -> completeDelivery(plan, viewers)));
    }

    private Plan resumePlan(Player author, Message message) {
        if (!author.isOnline() || !author.getUniqueId().equals(message.author())) {
            return null;
        }
        Route route = bridgeRoute(author, message.destination());
        if (route == null || !canReadDestination(author, message.destination())) {
            return null;
        }
        return new Plan(message, null, receivers(author, route),
                formatting.template(config, route.channel, author, route.peer, formatProviders, message.body()), author, route);
    }

    private CompletableFuture<UUID> completeDelivery(Plan plan, Set<UUID> viewers) {
        return storage.recordAudience(plan.message.id(), viewers).thenCompose(id -> main(() -> {
            presentation.changed(plan.message.destination(), id);
            if (plan.message.attachment() != null && plan.message.kind() != Content.CARD) {
                for (UUID viewerId : viewers) {
                    Player viewer = Bukkit.getPlayer(viewerId);
                    if (viewer != null && canReadNow(viewer, plan.message, false)) {
                        presentation.attachment(viewer, id, plan.message.attachment());
                    }
                }
            }
            return id;
        }));
    }

    private Set<UUID> deliver(Plan plan) {
        return deliver(plan, true, true);
    }

    private Set<UUID> deliver(Plan plan, boolean useBridgeNotice, boolean echoConsole) {
        Set<UUID> delivered = new HashSet<>();
        Route currentRoute = plan.author == null ? null : bridgeRoute(plan.author, plan.route.destination);
        Channel systemChannel = plan.author == null ? channel(plan.route.destination) : null;
        Set<UUID> current = plan.author == null
                ? systemChannel == null ? Set.of() : receivers(null, route(systemChannel))
                : currentRoute == null || !plan.author.isOnline() ? Set.of() : receivers(plan.author, currentRoute);
        String item = plan.message.kind() == Content.CARD ? ChatCards.inlineItem(plan.card) : "";
        for (UUID id : plan.viewers) {
            Player viewer = Bukkit.getPlayer(id);
            if (viewer != null && current.contains(id) && canReadNow(viewer, plan.message, false)) {
                boolean presented = useBridgeNotice && (plan.message.kind() == Content.CARD
                        ? !item.isEmpty() && presentation.item(viewer, plan.message.id(), plan.rendered, item)
                        : presentation.system(viewer, plan.message.id(), plan.rendered));
                if (!presented) {
                    viewer.sendMessage(plan.rendered);
                }
                presentation.delivered(viewer, plan.message);
                delivered.add(id);
            }
        }
        if (echoConsole && !plan.message.direct() && !PRIVATE_CHANNEL_ID.matcher(plan.message.destination()).matches()) {
            Bukkit.getConsoleSender().sendMessage(plan.rendered);
        }
        afterDelivery(plan, delivered);
        return Set.copyOf(delivered);
    }

    private void afterDelivery(Plan plan, Set<UUID> delivered) {
        Player author = plan.author;
        if (author == null) {
            return;
        }
        if (plan.route.peer != null && loaded(author) && loaded(plan.route.peer)) {
            session(author).reply = plan.route.peer.getUniqueId();
            session(plan.route.peer).reply = author.getUniqueId();
            rememberDirect(author, plan.route.peer);
            rememberDirect(plan.route.peer, author);
        }
        for (Player viewer : Bukkit.getOnlinePlayers()) {
            if (!loaded(viewer) || viewer == author) {
                continue;
            }
            if (delivered.contains(viewer.getUniqueId())) {
                if (conversationMuted(viewer, plan.message.destination())) continue;
                boolean mention = preferences(viewer).on("mentions", true) && Pattern.compile("(?i)(?<![a-z0-9_])@" + Pattern.quote(viewer.getName()) + "(?![a-z0-9_])")
                        .matcher(plan.message.text()).find();
                boolean channelNotice = plan.route.channel != null && plan.route.channel.notifications() && preferences(viewer).on("notifications", true);
                boolean shown = (mention || plan.message.direct()) && presentation.messageNotice(viewer, plan.message, mention);
                if (mention && !shown && !preferences(viewer).on("donotdisturb", false)) {
                    viewer.sendActionBar(config.text("mention", author.getName()));
                }
                if (!preferences(viewer).on("donotdisturb", false)
                        && (channelNotice || mention && config.settings().getBoolean("chat.mention-sound"))) {
                    float volume = switch (preferences(viewer).get("noticevolume", "60")) {
                        case "0" -> 0;
                        case "30" -> .3f;
                        case "100" -> 1;
                        default -> .6f;
                    };
                    if (volume > 0) viewer.playSound(viewer.getLocation(), Sound.BLOCK_NOTE_BLOCK_PLING, volume, 1.4F);
                }
                continue;
            }
            boolean spy = plan.message.direct() ? viewer.hasPermission("expertchat.spy.social") && preferences(viewer).on("socialspy", false)
                    : plan.route.channel.scope() == Scope.RADIUS && viewer.hasPermission("expertchat.spy.local") && preferences(viewer).on("localspy", false);
            if (spy) {
                UUID viewerId = viewer.getUniqueId();
                finish(storage.audit(viewer.getName(), "spy", plan.message.id().toString()), ignored -> {
                    Player current = Bukkit.getPlayer(viewerId);
                    if (current == viewer && (plan.message.direct() ? viewer.hasPermission("expertchat.spy.social") && preferences(viewer).on("socialspy", false)
                            : viewer.hasPermission("expertchat.spy.local") && preferences(viewer).on("localspy", false))) {
                        viewer.sendMessage(Component.text("[Spy] ", NamedTextColor.DARK_GRAY).append(plan.rendered));
                    }
                }, () -> {});
            }
        }
    }

    UUID reply(Player player) { return loaded(player) ? session(player).reply : null; }

    boolean canReadNow(Player viewer, Message message, boolean history) {
        if (!viewer.hasPermission("expertchat.use") || !loaded(viewer) || message.deleted()
                || message.author() != null && ignores(viewer, message.author())) {
            return false;
        }
        Player onlineAuthor = message.author() == null ? null : Bukkit.getPlayer(message.author());
        if (onlineAuthor != null && !visible(viewer, onlineAuthor)) {
            return false;
        }
        if (message.direct()) {
            UUID id = viewer.getUniqueId();
            if (!viewer.hasPermission("expertchat.dm") || !id.equals(message.author()) && !id.equals(message.peer())) {
                return false;
            }
            UUID other = id.equals(message.author()) ? message.peer() : message.author();
            Player online = Bukkit.getPlayer(other);
            return !ignores(viewer, other) && (online == null || visible(viewer, online) && !ignores(online, id));
        }
        Channel channel = channel(message.destination());
        if (channel == null || !canReceive(viewer, channel) || history && !canHistory(viewer, channel)) {
            return false;
        }
        return channel.scope() != Scope.WORLD || !channel.worlds().isEmpty()
                || message.world() == null || message.world().equals(viewer.getWorld().getName());
    }

    void changed(String destination, UUID message) { presentation.changed(destination, message); }

    void removed(String destination, UUID message) {
        finish(storage.audience(message), viewers -> presentation.removed(destination, message, viewers),
                () -> presentation.changed(destination, message));
    }

    CompletableFuture<Message> visibleRecord(Player viewer, UUID id, boolean moderator) {
        return storage.visible(viewer.getUniqueId(), id, moderator).thenCompose(message -> main(
                () -> message != null && viewer.isOnline() && (moderator && !PRIVATE_CHANNEL_ID.matcher(message.destination()).matches()
                        ? viewer.hasPermission("expertchat.moderate") : canReadNow(viewer, message, true))
                        ? message : null));
    }

    CompletableFuture<Boolean> canReadAttachment(UUID viewer, UUID messageId, UUID attachment, Content kind) {
        return canReadAttachment(viewer, messageId, attachment, kind, false);
    }

    CompletableFuture<Boolean> canReadAttachment(UUID viewer, UUID messageId, UUID attachment, Content kind, boolean history) {
        return storage.visible(viewer, messageId, false).thenCompose(message -> main(() -> {
            Player player = Bukkit.getPlayer(viewer);
            return player != null && message != null && message.media().contains(new ChatModel.Media(attachment, kind))
                    && canReadNow(player, message, history);
        }));
    }

    CompletableFuture<Query> history(Player player, String destination, ChatStorage.Cursor cursor, String search) {
        return history(player, destination, cursor, search, true);
    }

    CompletableFuture<Message> adjacentGalleryMessage(Player player, Message from, boolean older) {
        return adjacentGalleryMessage(player, from.destination(), new ChatStorage.Cursor(from.created(), from.id()), older);
    }

    CompletableFuture<Message> latestGalleryMessage(Player player, String destination) {
        return adjacentGalleryMessage(player, destination, null, true);
    }

    private CompletableFuture<Message> adjacentGalleryMessage(Player player, String destination, ChatStorage.Cursor cursor, boolean older) {
        int pageSize = 24;
        return storage.gallery(player.getUniqueId(), destination, cursor, older, pageSize).thenCompose(messages ->
                main(() -> {
                    if (!player.isOnline() || !canReadDestination(player, destination)) return CompletableFuture.<Message>completedFuture(null);
                    Message visible = messages.stream().filter(message -> canReadNow(player, message, true)).findFirst().orElse(null);
                    if (visible != null || messages.size() < pageSize) return CompletableFuture.completedFuture(visible);
                    Message last = messages.getLast();
                    return adjacentGalleryMessage(player, destination, new ChatStorage.Cursor(last.created(), last.id()), older);
                }).thenCompose(next -> next));
    }

    CompletableFuture<Query> history(Player player, String destination, ChatStorage.Cursor cursor, String search, boolean includeReplyAction) {
        Channel channel = channel(destination);
        if (!destination.startsWith("dm:") && !canHistory(player, channel)) {
            return CompletableFuture.completedFuture(new Query(List.of(), null));
        }
        int limit = config.settings().getInt("chat.history-page-size");
        return storage.history(player.getUniqueId(), destination, cursor, search, limit).thenCompose(values ->
                storage.reactions(values.stream().map(Message::id).toList()).thenCompose(reactions -> main(() -> {
                    if (!player.isOnline()) {
                        return new Query(List.of(), null);
                    }
                    List<Component> lines = new ArrayList<>();
                    for (int i = values.size() - 1; i >= 0; i--) {
                        Message record = values.get(i);
                        if (canReadNow(player, record, true)) {
                            lines.add(historyLine(record, reactions.getOrDefault(record.id(), ""), includeReplyAction));
                        }
                    }
                    Message last = values.size() == limit ? values.getLast() : null;
                    return new Query(lines, last == null ? null : new ChatStorage.Cursor(last.created(), last.id()));
                })));
    }

    private Component historyLine(Message record, String reactions, boolean includeReplyAction) {
        Component body = record.kind() == Content.CARD ? cardHistoryBody(record.body()) : record.body();
        if (record.edited() != 0) {
            body = body.append(config.text("edited"));
        }
        if (record.pinned()) {
            body = config.text("pinned").append(body);
        }
        Component id = Component.text(" [·]", NamedTextColor.DARK_GRAY)
                .clickEvent(ClickEvent.suggestCommand("/chat answer " + record.id() + " "))
                .hoverEvent(Component.text(record.id().toString()));
        Component line = Component.text(record.authorName(), NamedTextColor.LIGHT_PURPLE).append(Component.text(": ", NamedTextColor.GRAY))
                .append(body);
        if (includeReplyAction) {
            line = line.append(id);
        }
        return reactions.isEmpty() ? line : line.append(Component.text("  " + reactions, NamedTextColor.GRAY));
    }

    private static Component cardHistoryBody(Component body) {
        // A live item hover is already sent to its recipients. History only offers the
        // server-side snapshot, whose click handler rechecks its audience and expiry.
        if (body.hoverEvent() != null && body.hoverEvent().action() == HoverEvent.Action.SHOW_ITEM) {
            body = body.hoverEvent(null);
        }
        return body.children().isEmpty() ? body : body.children(body.children().stream().map(ChatService::cardHistoryBody).toList());
    }

    CompletableFuture<Integer> edit(Player player, Message record, String text) {
        if (record.kind() != Content.TEXT || !player.getUniqueId().equals(record.author()) || !allowedKind(player, record.kind(), record.direct())) {
            config.tell(player, "denied");
            return CompletableFuture.completedFuture(0);
        }
        Component body = formatting.playerInput(player, text);
        if (text.isBlank() || !filter(player, text, PLAIN.serialize(body))) {
            config.tell(player, "filtered");
            return CompletableFuture.completedFuture(0);
        }
        Player peer = record.direct() ? Bukkit.getPlayer(player.getUniqueId().equals(record.author()) ? record.peer() : record.author()) : null;
        Route route = record.direct() ? peer == null ? null : route(player, peer) : route(channel(record.destination()));
        long now = System.currentTimeMillis();
        Session session = session(player);
        if (route == null || record.direct() && !directAllowed(player, peer) || !rateAllowed(session, route, Content.TEXT, text, now)) {
            config.tell(player, "slow");
            return CompletableFuture.completedFuture(0);
        }
        session.lastChannel.put(record.destination(), now);
        session.latest = new Mark(now, normalize(text));
        return storage.edit(record.id(), text, body);
    }

    boolean allowReaction(Player player, Message record) {
        if (!allowedKind(player, Content.TEXT, record.direct())) {
            config.tell(player, "muted");
            return false;
        }
        long now = System.currentTimeMillis();
        Session session = session(player);
        if (now - session.lastChannel.getOrDefault("reaction:" + record.destination(), 0L) < 750) {
            config.tell(player, "slow");
            return false;
        }
        session.lastChannel.put("reaction:" + record.destination(), now);
        return true;
    }

    void penaltyAdded(Penalty penalty) {
        Session session = sessions.get(penalty.player());
        if (session != null) {
            session.penalties.add(penalty);
        }
    }

    void penaltyRevoked(UUID target, Restriction kind) {
        Session session = sessions.get(target);
        if (session != null) {
            session.penalties.removeIf(entry -> entry.kind() == kind);
        }
    }

    @Override public Registration registerChannel(Channel channel, RecipientProvider provider) {
        mainRequired();
        ChatConfig.validateChannel(channel);
        Channel configured = config.channels().get(channel.id());
        if (customChannels.containsKey(channel.id()) || PRIVATE_CHANNEL_ID.matcher(channel.id()).matches()
                || configured != null && (configured.scope() != Scope.CUSTOM || channel.scope() != Scope.CUSTOM)
                || channel.scope() == Scope.CUSTOM && provider == null) {
            throw new IllegalArgumentException("Duplicate or incomplete channel " + channel.id());
        }
        RegisteredChannel entry = new RegisteredChannel(channel, provider);
        customChannels.put(channel.id(), entry);
        return () -> { mainRequired(); customChannels.remove(channel.id(), entry); };
    }

    private static <T> Registration register(List<T> list, T provider) {
        mainRequired();
        list.add(Objects.requireNonNull(provider));
        return () -> { mainRequired(); list.remove(provider); };
    }

    @Override public Registration registerFormatProvider(FormatProvider provider) { return register(formatProviders, provider); }
    @Override public Registration registerRestrictionProvider(RestrictionProvider provider) { return register(restrictions, provider); }
    @Override public Registration registerVisibilityProvider(VisibilityProvider provider) { return register(visibility, provider); }
    @Override public Collection<Channel> channels(Player viewer) {
        mainRequired();
        return allChannels().stream().filter(entry -> canReceive(viewer, entry)).toList();
    }

    @Override public boolean canSend(Player author, String id, Content kind) {
        mainRequired();
        Channel channel = channel(id);
        return channel != null && loaded(author) && mayUseChannel(author, channel)
                && (kind == Content.TEXT || channel.attachments().contains(kind)) && allowedKind(author, kind, false);
    }

    @Override public boolean notify(Player viewer, Component content) {
        mainRequired();
        if (!loaded(viewer) || !viewer.hasPermission("expertchat.use") || !preferences(viewer).on("notifications", true)) {
            return false;
        }
        viewer.sendActionBar(content);
        return true;
    }

    @Override public CompletableFuture<UUID> sendSystem(String id, Component content) {
        mainRequired();
        Channel channel = channel(id);
        if (!storage.ready() || channel == null || channel.scope() == Scope.RADIUS) {
            return CompletableFuture.completedFuture(null);
        }
        Route route = route(channel);
        Set<UUID> viewers = receivers(null, route);
        UUID message = UUID.randomUUID();
        if (!deliveryEvent(message, null, id, Content.TEXT, content, viewers)) {
            return CompletableFuture.completedFuture(null);
        }
        Message record = new Message(message, id, null, PLAIN.serialize(config.text("system-name")), null, null, Content.TEXT,
                PLAIN.serialize(content), content, System.currentTimeMillis(), null, null, 0, false, false);
        return publish(new Plan(record, null, viewers, formatting.template(config, channel, null, null, formatProviders, content), null, route));
    }

    @Override public CompletableFuture<UUID> showCard(Player author, CardType type, ItemStack[] contents) {
        mainRequired();
        return publish(prepare(author, route(selected(author)), new Draft("", type, contents), null, null,
                UUID.randomUUID(), Content.CARD, null));
    }
}
