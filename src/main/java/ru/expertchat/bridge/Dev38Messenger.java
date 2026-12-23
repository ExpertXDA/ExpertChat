package ru.expertchat.bridge;

import dev.expertbridge.api.ActionId;
import dev.expertbridge.api.ActionDefinition;
import dev.expertbridge.api.ActionHandle;
import dev.expertbridge.api.AttachmentInput;
import dev.expertbridge.api.EventType;
import dev.expertbridge.api.ExpertBridgeApi;
import dev.expertbridge.api.MeasuredList;
import dev.expertbridge.api.MediaView;
import dev.expertbridge.api.Scope;
import dev.expertbridge.api.Subscription;
import dev.expertbridge.api.UiDocument;
import dev.expertbridge.api.UiGraphs;
import dev.expertbridge.api.UiPresentation;
import dev.expertbridge.api.Uis;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.IllegalPluginAccessException;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
import ru.expertchat.media.MediaService;
import ru.expertchat.media.MediaAttachment;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;
import java.util.logging.Level;

/** ExpertChat windows using the negotiated schema 33 communication controls. */
public final class Dev38Messenger implements AutoCloseable, Listener {
    public static final String NAMESPACE = "expertchatui";
    static final ActionId MESSENGER = action("messenger");
    static final ActionId SETTINGS = action("settings");
    static final ActionId PROFILE = action("profile");
    static final ActionId GLOBAL_SEARCH = action("global-search");
    static final ActionId CARD = action("card");
    static final ActionId GALLERY = action("gallery");
    static final int PAGE_SIZE = 24;
    private static final int ROW_LIMIT = 72;
    private static final int MEDIA_VISIBLE_LIMIT = 6;
    private static final int MEDIA_CACHE_LIMIT = 16;

    public record Conversation(String id, String label, boolean writable, boolean direct, double radius, String symbol, UUID peer) {
        public Conversation(String id, String label, boolean writable, boolean direct, double radius, String symbol) {
            this(id, label, writable, direct, radius, symbol, null);
        }
    }

    public record DirectRecipient(UUID id, String name) {}

    public record PeerProfile(DirectRecipient player, boolean online, boolean operator, String title,
                              boolean writable, boolean callable, boolean muted) {}

    public record GroupProfile(String name, String description, DirectRecipient owner, DirectRecipient avatar,
                               List<DirectRecipient> members, Set<UUID> moderators, boolean managed, boolean muted) {
        boolean canModerate(UUID actor) { return actor.equals(owner.id()) || moderators.contains(actor); }
    }
    public enum GroupOperation { INVITE, KICK, PROMOTE, DEMOTE, TRANSFER, LEAVE, DELETE }

    public record Attachment(UUID id, String kind) {
        boolean image() { return kind.equals("IMAGE") || kind.equals("GIF") || kind.equals("STICKER"); }
    }

    public record Row(UUID id, UUID authorId, String author, String text, Instant created, UUID attachmentId,
                      String kind, UUID replyId, long version, String reactions, boolean pinned, List<Attachment> attachments) {
        public Row { attachments = List.copyOf(attachments); }
        public Row(UUID id, UUID authorId, String author, String text, Instant created, UUID attachmentId, String kind,
                   UUID replyId, long version, String reactions, boolean pinned) {
            this(id, authorId, author, text, created, attachmentId, kind, replyId, version, reactions, pinned,
                    attachmentId == null || kind.equals("CARD") ? List.of() : List.of(new Attachment(attachmentId, kind)));
        }
    }

    public record Page(List<Row> rows, String before, String after) {
        public Page {
            rows = List.copyOf(rows);
            before = validCursor(before);
            after = validCursor(after);
        }
    }

    public record GalleryPoint(UUID message, UUID attachment) {}
    public record GalleryFrame(GalleryPoint current, GalleryPoint previous, GalleryPoint next, String caption) {}
    public record SearchHit(String destination, String conversation, Row message) {}
    public record HistoryFilter(String author, Long since, Long until, String kind) {
        static final HistoryFilter NONE = new HistoryFilter("", null, null, "");
        public boolean active() { return !equals(NONE); }
    }

    public interface Backend {
        default boolean callsAvailable(Player player) { return false; }
        default CompletableFuture<String> createChannel(Player player, String label) {
            return CompletableFuture.completedFuture(null);
        }
        default CompletableFuture<String> createGroup(Player player, String label, Set<UUID> members) {
            return CompletableFuture.completedFuture(null);
        }
        default String groupCallAction(Player player, String conversation) { return ""; }
        default boolean joinGroupCall(Player player, String conversation) { return false; }
        /** Compact status for the persistent call strip above the conversation. */
        default String callSummary(Player player) { return ""; }
        List<Conversation> conversations(Player player);

        String selectedConversation(Player player);

        CompletionStage<Page> history(Player player, String id, String search, HistoryFilter filter, String cursor, boolean before, int limit);

        default List<String> pinnedConversations(Player player) { return List.of(); }
        default CompletionStage<Boolean> pinConversation(Player player, String id, boolean pinned) {
            return CompletableFuture.completedFuture(false);
        }

        default CompletionStage<GalleryFrame> gallery(Player player, String id, GalleryPoint point) {
            return CompletableFuture.completedFuture(null);
        }

        CompletionStage<UUID> submit(Player player, UUID session, long requestId, String wireScope, String id,
                                     String text, UUID replyId, List<UUID> attachments);

        default void activity(Player player, String id, boolean active) {}

        default String activityLabel(Player player, String id) { return ""; }

        default String preference(Player player, String key, String fallback) { return fallback; }

        default CompletionStage<Boolean> setPreference(Player player, String key, String value) {
            return CompletableFuture.completedFuture(false);
        }

        default CompletionStage<Boolean> mutate(Player player, String id, UUID message, String operation, String value) {
            return CompletableFuture.completedFuture(false);
        }

        default CompletionStage<List<String>> card(Player player, String id, UUID message) {
            return CompletableFuture.completedFuture(List.of());
        }

        default CompletionStage<Row> row(Player player, String id, UUID message) {
            return CompletableFuture.completedFuture(null);
        }

        default boolean visible(Player player, String id, Row row) { return true; }

        default List<DirectRecipient> directRecipients(Player player) { return List.of(); }

        default String openDirect(Player player, UUID recipient) { return null; }

        default List<DirectRecipient> blockedPlayers(Player player) { return List.of(); }
        default void setBlocked(Player player, UUID target, boolean blocked) { }
        default PeerProfile profile(Player player, UUID peer, String name) { return null; }
        default GroupProfile groupProfile(Player player, String destination) { return null; }
        default List<DirectRecipient> groupInviteCandidates(Player player, String destination) { return List.of(); }
        default CompletionStage<Boolean> manageGroup(Player player, String destination, GroupOperation operation, UUID target) {
            return CompletableFuture.completedFuture(false);
        }
        default CompletionStage<Boolean> saveGroupProfile(Player player, String destination, String label, String description, UUID avatar) {
            return CompletableFuture.completedFuture(false);
        }
        default CompletionStage<GalleryPoint> latestGallery(Player player, String destination) {
            return CompletableFuture.completedFuture(null);
        }
        default CompletionStage<Page> collection(Player player, String destination, String cursor, boolean files) {
            return CompletableFuture.completedFuture(new Page(List.of(), "", ""));
        }
        default CompletionStage<List<SearchHit>> searchMessages(Player player, String filter) {
            return CompletableFuture.completedFuture(List.of());
        }
        default boolean callPeer(Player player, UUID peer) { return false; }
        default CompletionStage<Boolean> muteConversation(Player player, String destination, boolean muted) {
            return CompletableFuture.completedFuture(false);
        }

        default boolean allowsAttachment(Player player, String id, String kind) { return false; }

        default int maxDraftCodePoints(Player player) { return 512; }
    }

    private final JavaPlugin plugin;
    private final Uis service;
    private final Uis.Owner owner;
    private final Backend backend;
    private final Dev38Media media;
    private final Dev38MessengerLayout layout;
    private final ExpertBridgeApi bridgeApi;
    private final ActionHandle openBinding;
    private final BukkitTask accessCheck;
    private final Map<UUID, Window> windows = new LinkedHashMap<>();
    private final HistoryLoadGate historyLoads = new HistoryLoadGate();
    private final List<Subscription> subscriptions;

    public Dev38Messenger(JavaPlugin plugin, Uis service, Uis.Owner owner, Backend backend, Dev38Media media) {
        this.plugin = plugin;
        this.service = service;
        this.owner = owner;
        this.backend = backend;
        this.media = media;
        bridgeApi = Bukkit.getServicesManager().load(ExpertBridgeApi.class);
        var assets = new AuroraAssets(plugin, bridgeApi, service);
        this.layout = new Dev38MessengerLayout(backend, player -> service.capabilities(player.getUniqueId())
                .filter(peer -> peer.schema() >= 37).isPresent(), player -> service.capabilities(player.getUniqueId())
                .map(peer -> peer.components().getOrDefault(UiDocument.Surface.WINDOW, Set.of())
                        .contains(UiDocument.Kind.PLAYER_PORTRAIT)).orElse(false), assets::apply,
                player -> service.capabilities(player.getUniqueId()).filter(peer -> peer.schema() >= UiPresentation.SCALE_SCHEMA).isPresent());
        openBinding = bridgeApi == null ? null : bridgeApi.input().action(new ActionDefinition(action("open-messenger"),
                "ExpertChat", "Open messenger", "Open ExpertChat conversations", Set.of(EventType.PRESS), List.of(), Scope.BACKEND)
                .localized("ru_ru", "ExpertChat", "Открыть мессенджер", "Открыть переписки ExpertChat"));
        if (openBinding != null) {
            openBinding.onInput(event -> {
                Player player = Bukkit.getPlayer(event.player());
                if (player != null && !event.synthetic()) open(player);
            });
            Bukkit.getOnlinePlayers().forEach(this::grantBinding);
        }
        subscriptions = List.of(owner.onAction(this::onAction), owner.onReady(this::onReady),
                owner.onClose(this::onClose), owner.onDraftSubmitAsync(this::onSubmit),
                owner.onDraftActivity(this::onActivity));
        Bukkit.getPluginManager().registerEvents(this, plugin);
        accessCheck = Bukkit.getScheduler().runTaskTimer(plugin, this::checkOpenWindows, 10L, 10L);
    }

    public boolean open(Player player) {
        UUID id = player.getUniqueId();
        if (!player.hasPermission("expertchat.use")) return false;
        if (windows.containsKey(id)) return true;
        var client = service.capabilities(id);
        if (client.isEmpty() || client.get().schema() < 33) return false;
        List<Conversation> available = backend.conversations(player);
        if (available.isEmpty()) return false;
        String selected = backend.selectedConversation(player);
        var initial = available.stream().filter(entry -> entry.id().equals(selected)).findFirst().orElse(available.getFirst());
        var window = new Window(initial.id());
        window.schema = client.get().schema();
        window.mediaAvailable = media != null && media.httpAvailable(id);
        window.stickersAvailable = media != null && media.stickersAvailable();
        var document = layout.messenger(player, window, available, initial);
        if (!client.get().supports(document)) return false;
        try {
            window.session = owner.open(id, document);
        } catch (IllegalStateException unavailable) {
            return false;
        }
        windows.put(id, window);
        openMedia(player, window, initial);
        return true;
    }

    public dev.expertbridge.api.UiPresentation presentation(Player player) { return layout.style(player); }

    boolean isOpen(Player player) { return windows.containsKey(player.getUniqueId()); }

    Optional<UUID> openChild(Player player, UiDocument child) {
        UUID id = player.getUniqueId();
        Window window = windows.get(id);
        if (window == null || !MESSENGER.equals(window.template) || !canRead(player, window)) return Optional.empty();
        return navigate(player, window, window.revision, child) ? Optional.of(window.session) : Optional.empty();
    }

    public void close(Player player) {
        var window = windows.get(player.getUniqueId());
        if (window != null) closeWindow(player.getUniqueId(), window);
    }

    public void invalidate() {
        for (var entry : List.copyOf(windows.entrySet())) {
            closeWindow(entry.getKey(), entry.getValue());
        }
    }

    public void delivered(String conversationId) {
        delivered(conversationId, null);
    }

    public void delivered(String conversationId, UUID message) {
        for (var entry : List.copyOf(windows.entrySet())) {
            Window window = entry.getValue();
            if (!window.conversation.equals(conversationId) || !MESSENGER.equals(window.template)) continue;
            Player player = Bukkit.getPlayer(entry.getKey());
            if (player == null || !canRead(player, window)) continue;
            if (message != null && !window.searching() && window.rows.stream().anyMatch(row -> row.id().equals(message))) {
                refreshRow(player, window, message);
            } else if (window.tailFollow || message != null && window.searching()) {
                queueRefresh(entry.getKey(), window);
            }
        }
    }

    private void refreshRow(Player player, Window window, UUID id) {
        if (!window.rowPending.add(id)) {
            window.rowDirty.add(id);
            return;
        }
        long generation = window.generation;
        backend.row(player, window.conversation, id).whenComplete((row, failure) -> onServer(() -> {
            if (!current(player, window) || generation != window.generation) return;
            window.rowPending.remove(id);
            Row prior = window.rows.stream().filter(entry -> entry.id().equals(id)).findFirst().orElse(null);
            var conversation = conversation(player, window).orElse(null);
            if (prior == null || conversation == null || failure != null) return;
            if (row == null || !backend.visible(player, window.conversation, row)) {
                window.rows = window.rows.stream().filter(entry -> !entry.id().equals(id)).toList();
                prior.attachments().forEach(item -> window.mediaRefs.remove(item.id()));
                scheduleRender(player, window);
            } else if (row.version() > prior.version()) {
                window.rows = window.rows.stream().map(entry -> entry.id().equals(id) ? row : entry).toList();
                var displayed = layout.measuredRow(player, conversation, window, row);
                if (!owner.replaceMeasuredRow(player.getUniqueId(), window.session, window.revision, "history", displayed)) {
                    scheduleRender(player, window);
                }
            }
            if (window.rowDirty.remove(id)) refreshRow(player, window, id);
        }));
    }

    private void checkOpenWindows() {
        for (var entry : List.copyOf(windows.entrySet())) {
            UUID id = entry.getKey();
            Window window = entry.getValue();
            Player player = Bukkit.getPlayer(id);
            if (player == null || !canRead(player, window)) {
                closeWindow(id, window);
                continue;
            }
            var visible = window.rows.stream().filter(row -> backend.visible(player, window.conversation, row)).toList();
            if (visible.size() != window.rows.size()) {
                window.rows = visible;
                clearInvalidRefs(window);
                scheduleRender(player, window);
            }
            if (!MESSENGER.equals(window.template)) continue;
            if (window.renderRequested) scheduleRender(player, window);
            long now = System.currentTimeMillis();
            if (window.input != null && window.canStage() && window.input.expiresAtMillis() < now + 10_000) {
                conversation(player, window).ifPresent(current -> renewInput(player, window, current));
            }
            if (window.draftSelected != null && (window.draftPreview == null
                    || window.draftPreview.content().expiresAtMillis() <= now + 7_000)) requestDraftPreview(player, window);
            if (window.visible != null) visibleMedia(player, window, window.visible);
        }
    }

    public void activityChanged(String conversationId) {
        for (var entry : List.copyOf(windows.entrySet())) {
            Window window = entry.getValue();
            if (!window.conversation.equals(conversationId) || !MESSENGER.equals(window.template)) continue;
            Player player = Bukkit.getPlayer(entry.getKey());
            if (player != null && window.status.isEmpty()) scheduleRender(player, window);
        }
    }

    /** Re-renders the small call strip without interrupting the open conversation. */
    public void callChanged() {
        for (var entry : List.copyOf(windows.entrySet())) {
            Player player = Bukkit.getPlayer(entry.getKey());
            Window window = entry.getValue();
            if (player != null && MESSENGER.equals(window.template)) {
                String summary = backend.callSummary(player) + "\n" + backend.groupCallAction(player, window.conversation);
                if (!summary.equals(window.callSummary)) {
                    window.callSummary = summary;
                    scheduleRender(player, window);
                }
            }
        }
    }

    /** Re-renders open navigation after a persisted user channel changes. */
    public void channelsChanged() {
        for (var entry : List.copyOf(windows.entrySet())) {
            Player player = Bukkit.getPlayer(entry.getKey());
            Window window = entry.getValue();
            if (player != null) {
                if (!canRead(player, window)) closeWindow(entry.getKey(), window);
                else if (MESSENGER.equals(window.template)) scheduleRender(player, window);
            }
        }
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        grantBinding(event.getPlayer());
    }

    private void grantBinding(Player player) {
        if (openBinding == null) return;
        if (player.hasPermission("expertchat.use")) openBinding.grant(player.getUniqueId());
        else openBinding.revoke(player.getUniqueId());
    }

    @EventHandler
    public void onWorldChange(PlayerChangedWorldEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        Window view = windows.get(id);
        if (view != null) closeWindow(id, view);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        Window view = windows.get(id);
        if (view != null) closeWindow(id, view);
    }

    @Override public void close() {
        accessCheck.cancel();
        HandlerList.unregisterAll(this);
        invalidate();
        subscriptions.forEach(Subscription::close);
        if (openBinding != null) openBinding.close();
    }

    private void onReady(Uis.Ready ready) {
        Window window = window(ready.player(), ready.session());
        Player player = Bukkit.getPlayer(ready.player());
        if (window == null || player == null) return;
        if (SETTINGS.equals(window.template) && !SETTINGS.equals(ready.template())) window.hudDraft = null;
        window.template = ready.template();
        window.revision = ready.revision();
        if (MESSENGER.equals(window.template) && !window.loaded && !window.loading) {
            load(player, window, "", true, PAGE_SIZE);
        }
        if (MESSENGER.equals(window.template) && window.renderRequested) scheduleRender(player, window);
    }

    private void onClose(Uis.Closed closed) {
        Window window = window(closed.player(), closed.session());
        if (window != null && windows.remove(closed.player(), window)) dispose(closed.player(), window);
    }

    private void onAction(Uis.Action event) {
        Window window = window(event.player(), event.session());
        if (window == null || !event.template().equals(window.template)) return;
        Player player = Bukkit.getPlayer(event.player());
        if (player == null) return;
        if (!canRead(player, window)) {
            closeWindow(event.player(), window);
            return;
        }
        if (GALLERY.equals(event.template())) {
            if (window.gallery != null) {
                GalleryPoint selected = switch (event.key()) {
                    case "gallery-previous" -> window.gallery.previous();
                    case "gallery-next" -> window.gallery.next();
                    default -> null;
                };
                if (selected != null) openGallery(player, window, selected);
            }
        } else if (GLOBAL_SEARCH.equals(event.template())) {
            globalSearchAction(player, window, event);
        } else if (PROFILE.equals(event.template())) {
            profileAction(player, window, event);
        } else if (SETTINGS.equals(event.template())) {
            changePreference(player, window, event);
        } else if (MESSENGER.equals(event.template())) {
            if (window.creatingChannel) {
                createChannelAction(player, window, event);
                return;
            }
            if (window.pickingDirect) {
                direct(player, window, event);
                return;
            }
            switch (event.key()) {
                case "search" -> changeSearch(player, window, event.value());
                case "history-search" -> {
                    window.searchOpen = !window.searchOpen;
                    if (!window.searchOpen && window.searching()) {
                        window.clearHistoryFilter();
                        window.search = "";
                        reloadHistory(player, window);
                    }
                    else scheduleRender(player, window);
                }
                case "history-filters" -> {
                    window.filtersOpen = !window.filtersOpen;
                    scheduleRender(player, window);
                }
                case "history-author" -> {
                    window.filterAuthor = Dev38MessengerLayout.limit(event.value().strip(), 32);
                    previewHistoryFilter(player, window);
                }
                case "history-from" -> {
                    window.filterFrom = Dev38MessengerLayout.limit(event.value().strip(), 10);
                    previewHistoryFilter(player, window);
                }
                case "history-until" -> {
                    window.filterUntil = Dev38MessengerLayout.limit(event.value().strip(), 10);
                    previewHistoryFilter(player, window);
                }
                case "history-kind" -> {
                    if (Dev38MessengerLayout.HISTORY_KINDS.contains(event.value())) {
                        window.filterKind = event.value().equals("ANY") ? "" : event.value();
                        previewHistoryFilter(player, window);
                    }
                }
                case "history-apply" -> applyHistoryFilter(player, window);
                case "history-reset" -> {
                    window.clearHistoryFilter();
                    window.filtersOpen = true;
                    reloadHistory(player, window);
                }
                case "conversation-pin" -> toggleConversationPin(player, window);
                case "channel-search" -> {
                    window.navSearch = Dev38MessengerLayout.limit(event.value().strip(), 100);
                    scheduleRender(player, window);
                }
                case "history" -> historyAction(player, window, event);
                case "settings" -> navigate(player, window, event.revision(), layout.settings(player, window));
                case "global-search" -> {
                    window.globalQuery = "";
                    window.globalHits = List.of();
                    navigate(player, window, event.revision(), buildGlobalSearch(player, window));
                }
                case "conversation-profile" -> conversation(player, window).ifPresent(entry -> {
                    window.profilePeer = entry.peer();
                    window.profileName = entry.label();
                    window.profileMessage = null;
                    window.groupEditing = false;
                    window.groupManaging = false;
                    window.profileCollection = "";
                    profileDocument(player, window).ifPresent(document -> navigate(player, window, event.revision(), document));
                });
                case "conversation-pins" -> {
                    window.profilePeer = null;
                    window.groupEditing = false;
                    beginCollection(player, window, false);
                }
                case "calls" -> {
                    if (backend.callsAvailable(player)) player.performCommand("expertchat:call panel");
                }
                case "conversation-call" -> {
                    if (backend.joinGroupCall(player, window.conversation)) player.performCommand("expertchat:call panel");
                }
                case "direct" -> {
                    window.directName = "";
                    window.directStatus = "";
                    window.directPage = 0;
                    window.pickingGroup = false;
                    window.groupInvitees.clear();
                    window.pickingDirect = true;
                    stopActivity(player, window);
                    scheduleRender(player, window);
                }
                case "attach-photo" -> selectInput(player, window, UploadKind.PHOTO);
                case "attach-file" -> selectInput(player, window, UploadKind.FILE);
                case "attach-voice" -> selectInput(player, window, UploadKind.VOICE);
                case "attach-expressions" -> expressions(player, window);
                case "expression-emoji" -> selectExpressions(player, window);
                case "expression-gif" -> {
                    if (window.uploadKind != UploadKind.GIF) selectInput(player, window, UploadKind.GIF);
                }
                case "expression-sticker" -> {
                    if (window.uploadKind != UploadKind.STICKER) selectInput(player, window, UploadKind.STICKER);
                }
                case "attach-gif" -> selectInput(player, window, UploadKind.GIF);
                case "attach-sticker" -> selectInput(player, window, UploadKind.STICKER);
                case "sticker-prev" -> stickerPage(player, window, -1);
                case "sticker-next" -> stickerPage(player, window, 1);
                case "attach" -> attachment(player, window, event.value());
                case "clear-attachment" -> {
                    if (window.draftSelected != null) removeAttachment(player, window, window.draftSelected);
                }
                case "clear-reply" -> {
                    window.reply = null;
                    window.edit = null;
                    window.status = "";
                    scheduleRender(player, window);
                }
                case "refresh" -> load(player, window, "", true, PAGE_SIZE);
                default -> {
                    if (event.key().startsWith("channel-")) select(player, window, event.key().substring("channel-".length()));
                    else if (event.key().startsWith("sticker-entry-")) stageSticker(player, window, event.key(), event.sequence());
                    else if (event.key().startsWith("draft-media-")) {
                        UUID id = parseUuid(event.key().substring("draft-media-".length()));
                        if (id != null && window.draftMedia.containsKey(id)) selectDraftMedia(player, window, id);
                    }
                }
            }
        }
    }

    private void changeSearch(Player player, Window window, String value) {
        String search = Dev38MessengerLayout.limit(value.strip(), 100);
        if (search.equals(window.search)) return;
        window.search = search;
        reloadHistory(player, window);
    }

    private void reloadHistory(Player player, Window window) {
        resetPage(window);
        scheduleRender(player, window);
        load(player, window, "", true, PAGE_SIZE);
    }

    private void applyHistoryFilter(Player player, Window window) {
        try {
            var zone = java.time.ZoneId.systemDefault();
            var from = window.filterFrom.isEmpty() ? null : java.time.LocalDate.parse(window.filterFrom);
            var until = window.filterUntil.isEmpty() ? null : java.time.LocalDate.parse(window.filterUntil);
            if (from != null && until != null && from.isAfter(until)) throw new java.time.DateTimeException("Reversed interval");
            var filter = new HistoryFilter(window.filterAuthor,
                    from == null ? null : from.atStartOfDay(zone).toInstant().toEpochMilli(),
                    until == null ? null : until.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli(), window.filterKind);
            if (filter.equals(window.historyFilter)) {
                if (!window.status.isEmpty()) {
                    window.status = "";
                    scheduleRender(player, window);
                }
                return;
            }
            window.historyFilter = filter;
            window.status = "";
            reloadHistory(player, window);
        } catch (java.time.DateTimeException | ArithmeticException invalid) {
            status(player, window, "Проверь даты и их порядок. Формат ГГГГ-ММ-ДД.", "Check the dates and their order. Use YYYY-MM-DD.");
        }
    }

    private void previewHistoryFilter(Player player, Window window) {
        if ((window.filterFrom.isEmpty() || window.filterFrom.length() == 10)
                && (window.filterUntil.isEmpty() || window.filterUntil.length() == 10))
            applyHistoryFilter(player, window);
    }

    private void toggleConversationPin(Player player, Window window) {
        if (window.pinPending) return;
        String destination = window.conversation;
        boolean pinned = backend.pinnedConversations(player).contains(destination);
        window.pinPending = true;
        finish(backend.pinConversation(player, destination, !pinned), saved -> {
            window.pinPending = false;
            if (!current(player, window)) return;
            if (Boolean.TRUE.equals(saved)) scheduleRender(player, window);
            else status(player, window, "Не удалось изменить закрепление.", "Could not update the pinned conversation.");
        });
    }

    private void select(Player player, Window window, String option) {
        backend.conversations(player).stream().filter(c -> scopeKey(c.id()).equals(option)).findFirst()
                .filter(next -> !next.id().equals(window.conversation)).ifPresent(next -> changeConversation(player, window, next));
    }

    private void changeConversation(Player player, Window window, Conversation next) {
        stopActivity(player, window);
        closeMedia(player.getUniqueId(), window);
        window.scopeVersion++;
        window.conversation = next.id();
        window.search = "";
        window.searchOpen = false;
        window.clearHistoryFilter();
        window.reply = null;
        window.edit = null;
        window.clearDraftMedia();
        closePicker(window);
        window.status = "";
        window.mediaRefs.clear();
        window.mediaPending.clear();
        window.mediaRetry.clear();
        resetPage(window);
        openMedia(player, window, next);
        if (MESSENGER.equals(window.template)) {
            scheduleRender(player, window);
            load(player, window, "", true, PAGE_SIZE);
        }
    }

    private void historyAction(Player player, Window window, Uis.Action event) {
        MeasuredList.Request request;
        try {
            request = MeasuredList.Request.parse(event.value());
        } catch (IllegalArgumentException invalid) {
            return;
        }
        if (request.generation() != window.generation) return;
        switch (request) {
            case MeasuredList.Page page -> {
                String cursor = page.before() ? window.before : window.after;
                if (!cursor.isEmpty() && cursor.equals(page.cursor())) load(player, window, cursor, page.before(), page.limit());
            }
            case MeasuredList.Visible visible -> {
                window.visible = visible;
                window.tailFollow = visible.tailFollow();
                visibleMedia(player, window, visible);
            }
            case MeasuredList.Choose choice -> {
                Row row = window.rows.stream().filter(entry -> entry.id().toString().equals(choice.row())
                        && entry.version() == choice.version()).findFirst().orElse(null);
                if (row != null) rowAction(player, window, row, choice.item(), event.revision());
            }
            case MeasuredList.OpenMedia open -> {
                UUID id = parseUuid(open.media());
                for (Row row : window.rows) if (row.id().toString().equals(open.row()) && row.attachments().stream()
                        .anyMatch(item -> item.id().equals(id) && item.image())) {
                    openGallery(player, window, new GalleryPoint(row.id(), id));
                    break;
                }
            }
        }
    }

    private void rowAction(Player player, Window window, Row row, String item, long revision) {
        var current = conversation(player, window).orElse(null);
        if (current == null || !layout.hasRowAction(player, current, row, item)) return;
        switch (item) {
            case "profile" -> {
                window.profilePeer = row.authorId();
                window.profileName = row.author();
                window.profileMessage = row.id();
                window.groupEditing = false;
                window.profileCollection = "";
                profileDocument(player, window).ifPresent(document -> navigate(player, window, revision, document));
            }
            case "gallery" -> row.attachments().stream().filter(Attachment::image).findFirst()
                    .ifPresent(image -> openGallery(player, window, new GalleryPoint(row.id(), image.id())));
            case "reply", "edit" -> {
                if (item.equals("edit") && !window.draftMedia.isEmpty()) {
                    status(player, window, "Сначала отправь или убери вложения черновика.", "Send or remove the draft attachments first.");
                    return;
                }
                window.reply = item.equals("reply") ? row.id() : null;
                window.edit = item.equals("edit") ? row.id() : null;
                window.status = (item.equals("reply") ? word(player, "Ответ · ", "Reply · ")
                        : word(player, "Редактирование · ", "Editing · ")) + row.author();
                scheduleRender(player, window);
            }
            case "card" -> {
                String selected = window.conversation;
                finish(backend.card(player, selected, row.id()), slots -> {
                    if (current(player, window) && selected.equals(window.conversation) && slots != null && !slots.isEmpty()) {
                        navigate(player, window, revision, layout.card(player, slots, supportsNativeGrid(player)));
                    }
                });
            }
            default -> {
                String operation = item.equals("like") ? "reaction" : item;
                String value = switch (item) {
                    case "like" -> "👍";
                    case "pin" -> Boolean.toString(!row.pinned());
                    default -> "";
                };
                finish(backend.mutate(player, window.conversation, row.id(), operation, value), changed -> {
                    if (!current(player, window)) return;
                    if (Boolean.TRUE.equals(changed) && operation.equals("report")) {
                        status(player, window, "Жалоба отправлена.", "Report submitted.");
                    } else if (Boolean.TRUE.equals(changed)) load(player, window, "", true, PAGE_SIZE);
                    else status(player, window, "Действие отклонено.", "Action rejected.");
                });
            }
        }
    }

    private void openGallery(Player player, Window window, GalleryPoint point) {
        if (media == null || window.galleryLoading) return;
        var scope = mediaScope(window);
        var template = window.template;
        window.galleryLoading = true;
        finish(backend.gallery(player, window.conversation, point), selected -> {
            if (!current(player, window) || !scope.equals(mediaScope(window)) || !template.equals(window.template)) {
                window.galleryLoading = false;
                return;
            }
            if (selected == null) {
                window.galleryLoading = false;
                return;
            }
            finish(media.view(player.getUniqueId(), scope, point.attachment(), word(player, "Изображение", "Image"), true), result -> {
                window.galleryLoading = false;
                if (!current(player, window) || !scope.equals(mediaScope(window)) || !template.equals(window.template)) return;
                var document = layout.gallery(player, selected, result == null ? null : result.orElse(null));
                boolean opened = GALLERY.equals(template) ? owner.updateLive(player.getUniqueId(), window.session, document)
                        : navigate(player, window, window.revision, document);
                if (opened) window.gallery = selected;
            });
        });
    }

    private CompletionStage<Uis.DraftReply> onSubmit(Uis.DraftSubmit request) {
        Window window = window(request.player(), request.session());
        Player player = Bukkit.getPlayer(request.player());
        if (player == null) return CompletableFuture.completedFuture(Uis.DraftReply.rejected("Player disconnected"));
        var rejected = Uis.DraftReply.rejected(word(player, "Сообщение отклонено сервером.", "The server rejected this message."));
        if (window == null || !MESSENGER.equals(window.template) || !action("submit").equals(request.action())
                || !scopeKey(window.conversation).equals(request.scope()) || !canWrite(player, window)
                || !request.replyTo().equals(window.reply == null ? "" : window.reply.toString())
                || !request.stagedAttachments().equals(window.draftMedia.keySet().stream().map(UUID::toString).toList())) {
            return CompletableFuture.completedFuture(rejected);
        }
        String target = window.conversation;
        UUID edit = window.edit;
        window.submitting = true;
        CompletionStage<UUID> result = edit == null ? backend.submit(player, request.session(), request.requestId(), request.scope(),
                target, request.text(), window.reply, List.copyOf(window.draftMedia.keySet()))
                : backend.mutate(player, target, edit, "edit", request.text()).thenApply(ok -> Boolean.TRUE.equals(ok) ? edit : null);
        return result.handle((id, failure) -> {
            if (failure != null || id == null) {
                onServer(() -> window.submitting = false);
                return rejected;
            }
            onServer(() -> {
                window.submitting = false;
                if (!current(player, window) || !target.equals(window.conversation)) return;
                stopActivity(player, window);
                window.reply = null;
                window.edit = null;
                window.clearDraftMedia();
                window.status = "";
                resetInput(player, window);
                queueRefresh(player.getUniqueId(), window);
            });
            return Uis.DraftReply.accepted(id.toString());
        });
    }

    private void onActivity(Uis.DraftActivity activity) {
        Window window = window(activity.player(), activity.session());
        Player player = Bukkit.getPlayer(activity.player());
        if (window == null || player == null || !scopeKey(window.conversation).equals(activity.scope())) return;
        if (activity.state() == Uis.DraftActivityState.START && canWrite(player, window)) {
            if (!window.typing) {
                window.typing = true;
                backend.activity(player, window.conversation, true);
            }
        } else {
            stopActivity(player, window);
        }
    }

    private void stopActivity(Player player, Window window) {
        if (window.typing) {
            window.typing = false;
            backend.activity(player, window.conversation, false);
        }
    }

    private void load(Player player, Window window, String cursor, boolean before, int limit) {
        if (!canRead(player, window) || !window.startLoad()) return;
        UUID playerId = player.getUniqueId();
        if (!historyLoads.acquire(playerId, window)) {
            window.deferLoad();
            return;
        }
        window.loadRequested = false;
        long generation = window.generation;
        int bounded = Math.clamp(limit, 1, PAGE_SIZE);
        CompletionStage<Page> request;
        try {
            request = backend.history(player, window.conversation, window.search, window.historyFilter, cursor, before, bounded);
        } catch (RuntimeException | LinkageError failure) {
            historyLoads.release(playerId, window);
            window.finishLoad(generation);
            throw failure;
        }
        finish(request, page -> {
            historyLoads.release(playerId, window);
            boolean currentGeneration = window.finishLoad(generation);
            if (!current(player, window)) {
                Window latest = windows.get(playerId);
                Player latestPlayer = Bukkit.getPlayer(playerId);
                if (latest != null && latest.loadRequested && latestPlayer != null
                        && MESSENGER.equals(latest.template) && canRead(latestPlayer, latest)) {
                    load(latestPlayer, latest, "", true, PAGE_SIZE);
                }
                return;
            }
            if (!currentGeneration) {
                if (MESSENGER.equals(window.template) && canRead(player, window)) {
                    load(player, window, "", true, PAGE_SIZE);
                }
                return;
            }
            window.loaded = true;
            if (!canRead(player, window)) {
                closeWindow(player.getUniqueId(), window);
                return;
            }
            if (page == null) {
                status(player, window, "Не удалось загрузить историю.", "Could not load history.");
            } else {
                merge(window, page, cursor, before);
                scheduleRender(player, window);
            }
            if (window.refreshRequested) queueRefresh(player.getUniqueId(), window);
        });
    }

    private static void merge(Window window, Page page, String cursor, boolean before) {
        var deduplicated = new LinkedHashMap<UUID, Row>();
        if (cursor.isEmpty()) {
            page.rows().forEach(row -> deduplicated.put(row.id(), row));
            window.before = page.before();
            window.after = page.after();
        } else if (before) {
            page.rows().forEach(row -> deduplicated.put(row.id(), row));
            window.rows.forEach(row -> deduplicated.putIfAbsent(row.id(), row));
            window.before = page.before();
        } else {
            window.rows.forEach(row -> deduplicated.put(row.id(), row));
            page.rows().forEach(row -> deduplicated.put(row.id(), row));
            window.after = page.after();
        }
        var combined = new ArrayList<>(deduplicated.values());
        if (combined.size() > ROW_LIMIT) {
            if (before && !cursor.isEmpty()) {
                combined.subList(ROW_LIMIT, combined.size()).clear();
                window.after = cursorFor(combined.getLast());
            } else {
                combined.subList(0, combined.size() - ROW_LIMIT).clear();
                window.before = cursorFor(combined.getFirst());
            }
        }
        window.rows = List.copyOf(combined);
        clearInvalidRefs(window);
    }

    private static void clearInvalidRefs(Window window) {
        var attachmentIds = new java.util.HashSet<UUID>();
        for (Row row : window.rows) row.attachments().forEach(item -> attachmentIds.add(item.id()));
        window.mediaRefs.keySet().retainAll(attachmentIds);
        window.mediaRetry.keySet().retainAll(attachmentIds);
    }

    private void queueRefresh(UUID id, Window window) {
        window.refreshRequested = true;
        if (window.refreshScheduled) return;
        window.refreshScheduled = true;
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            window.refreshScheduled = false;
            if (windows.get(id) != window || !MESSENGER.equals(window.template) || window.loading) return;
            Player player = Bukkit.getPlayer(id);
            if (player == null || !canRead(player, window)) return;
            window.refreshRequested = false;
            load(player, window, "", true, PAGE_SIZE);
        }, 5L);
    }

    private boolean navigate(Player player, Window window, long revision, UiDocument child) {
        if (!owner.navigate(player.getUniqueId(), window.session, revision, child,
                () -> canRead(player, window) ? Optional.of(build(player, window)) : Optional.empty())) return false;
        stopActivity(player, window);
        return true;
    }

    private boolean supportsNativeGrid(Player player) {
        if (bridgeApi == null) return false;
        UUID id = player.getUniqueId();
        // dev.38 decodes ITEM_GRID, but the client omits the node from its drawable label list.
        return bridgeApi.clients().clientVersion(id).filter(version -> !version.equals("3.0.0-dev.38")).isPresent()
                && service.capabilities(id).map(peer -> peer.components().getOrDefault(UiDocument.Surface.WINDOW, Set.of())
                .contains(UiDocument.Kind.ITEM_GRID)).orElse(false);
    }

    private Optional<UiDocument> profileDocument(Player player, Window window) {
        if (window.profilePeer == null) {
            return Optional.ofNullable(backend.groupProfile(player, window.conversation)).map(group -> {
                if (window.groupManaging) return layout.manageGroup(player, window, group, backend.groupInviteCandidates(player, window.conversation));
                return window.groupEditing && group.managed() ? layout.editGroupProfile(player, window, group)
                        : layout.groupProfile(player, group, window.schema);
            });
        }
        return Optional.ofNullable(backend.profile(player, window.profilePeer, window.profileName))
                .map(profile -> layout.profile(player, profile, window.profileMessage != null));
    }

    private UiDocument buildGlobalSearch(Player player, Window window) {
        String term = window.globalQuery.toLowerCase(java.util.Locale.ROOT);
        var conversations = term.isBlank() ? List.<Conversation>of() : backend.conversations(player).stream()
                .filter(entry -> entry.label().toLowerCase(java.util.Locale.ROOT).contains(term)).limit(40).toList();
        var peers = term.isBlank() ? List.<DirectRecipient>of() : backend.directRecipients(player).stream()
                .filter(peer -> peer.name().toLowerCase(java.util.Locale.ROOT).contains(term)).limit(15).toList();
        return layout.globalSearch(player, window.globalQuery, conversations, peers, window.globalHits, window.globalLoading);
    }

    private void globalSearchAction(Player player, Window window, Uis.Action event) {
        String key = event.key();
        if (key.equals("global-query")) {
            String query = Dev38MessengerLayout.limit(event.value().strip(), 96);
            if (window.globalQuery.equals(query)) return;
            window.globalQuery = query;
            window.globalHits = List.of();
            if (window.globalLoading || query.length() < 3)
                owner.updateLive(player.getUniqueId(), window.session, buildGlobalSearch(player, window));
            else loadGlobalSearch(player, window);
            return;
        }
        String target;
        if (key.startsWith("global-chat-")) {
            target = backend.conversations(player).stream()
                    .filter(entry -> scopeKey(entry.id()).equals(key.substring("global-chat-".length())))
                    .map(Conversation::id).findFirst().orElse(null);
        } else if (key.startsWith("global-peer-")) {
            UUID peer = parseUuid(key.substring("global-peer-".length()));
            target = peer == null ? null : backend.openDirect(player, peer);
        } else if (key.startsWith("global-message-")) {
            UUID message = parseUuid(key.substring("global-message-".length()));
            window.globalHits.stream().filter(hit -> hit.message().id().equals(message)).findFirst().ifPresent(hit ->
                    finish(backend.row(player, hit.destination(), message), row -> {
                        if (row != null && current(player, window) && GLOBAL_SEARCH.equals(window.template))
                            jumpTo(player, window, hit.destination(), row);
                    }));
            return;
        } else return;
        if (target == null) return;
        backend.conversations(player).stream().filter(entry -> entry.id().equals(target)).findFirst().ifPresent(entry -> {
            if (!window.conversation.equals(target)) changeConversation(player, window, entry);
            navigate(player, window, window.revision, build(player, window));
        });
    }

    private void loadGlobalSearch(Player player, Window window) {
        String query = window.globalQuery;
        if (query.length() < 3) return;
        window.globalLoading = true;
        owner.updateLive(player.getUniqueId(), window.session, buildGlobalSearch(player, window));
        finish(backend.searchMessages(player, query), matches -> {
            window.globalLoading = false;
            if (!current(player, window) || !GLOBAL_SEARCH.equals(window.template)) return;
            if (!query.equals(window.globalQuery) && window.globalQuery.length() >= 3) {
                loadGlobalSearch(player, window);
                return;
            }
            window.globalHits = matches == null || !query.equals(window.globalQuery) ? List.of() : List.copyOf(matches);
            owner.updateLive(player.getUniqueId(), window.session, buildGlobalSearch(player, window));
        });
    }

    private void profileAction(Player player, Window window, Uis.Action event) {
        if (!window.profileCollection.isEmpty()) {
            handleCollection(player, window, event);
            return;
        }
        var group = window.profilePeer == null ? backend.groupProfile(player, window.conversation) : null;
        var peer = window.profilePeer != null ? backend.profile(player, window.profilePeer, window.profileName) : null;
        if (peer == null && group == null) return;
        if (group != null && (window.groupManaging || event.key().equals("group-manage"))) {
            manageGroup(player, window, group, event);
            return;
        }
        if (group != null && group.managed() && (event.key().equals("group-edit") || window.groupEditing)) {
            switch (event.key()) {
                case "group-edit" -> {
                    window.groupEditing = true;
                    window.groupLabel = group.name();
                    window.groupDescription = group.description();
                    window.groupAvatar = group.avatar().id();
                }
                case "group-edit-name" -> { window.groupLabel = event.value(); return; }
                case "group-edit-description" -> { window.groupDescription = event.value(); return; }
                case "group-edit-avatar" -> {
                    UUID avatar = parseUuid(event.value());
                    if (group.members().stream().anyMatch(member -> member.id().equals(avatar))) window.groupAvatar = avatar;
                    return;
                }
                case "group-edit-cancel" -> window.groupEditing = false;
                case "group-edit-save" -> {
                    if (window.groupSaving) return;
                    window.groupSaving = true;
                    finish(backend.saveGroupProfile(player, window.conversation, window.groupLabel, window.groupDescription, window.groupAvatar), saved -> {
                        window.groupSaving = false;
                        if (!current(player, window) || !PROFILE.equals(window.template)) return;
                        if (Boolean.TRUE.equals(saved)) {
                            window.groupEditing = false;
                            profileDocument(player, window).ifPresent(document -> owner.updateLive(player.getUniqueId(), window.session, document));
                        } else player.sendMessage(word(player, "Не удалось сохранить профиль группы.", "Could not save group profile."));
                    });
                    return;
                }
                default -> { return; }
            }
            profileDocument(player, window).ifPresent(document -> owner.updateLive(player.getUniqueId(), window.session, document));
            return;
        }
        switch (event.key()) {
            case "group-gallery" -> {
                if (group != null) finish(backend.latestGallery(player, window.conversation), first -> {
                    if (!current(player, window) || !PROFILE.equals(window.template) || window.profilePeer != null) return;
                    if (first == null) player.sendMessage(word(player, "В группе пока нет изображений.", "No images in this group yet."));
                    else openGallery(player, window, first);
                });
            }
            case "group-files" -> { if (group != null && window.schema >= MediaView.FILE_SCHEMA) beginCollection(player, window, true); }
            case "group-pins" -> { if (group != null) beginCollection(player, window, false); }
            case "profile-message" -> {
                if (peer == null || !peer.writable()) return;
                String target = backend.openDirect(player, peer.player().id());
                backend.conversations(player).stream().filter(entry -> entry.id().equals(target)).findFirst().ifPresent(entry -> {
                    if (!window.conversation.equals(target)) changeConversation(player, window, entry);
                    navigate(player, window, event.revision(), build(player, window));
                });
            }
            case "profile-call" -> {
                if (peer != null && peer.callable() && backend.callPeer(player, peer.player().id()))
                    player.performCommand("expertchat:call panel");
            }
            case "profile-block" -> {
                if (peer != null) {
                    backend.setBlocked(player, peer.player().id(), true);
                    if (!canRead(player, window)) closeWindow(player.getUniqueId(), window);
                    else navigate(player, window, event.revision(), build(player, window));
                }
            }
            case "profile-report" -> {
                if (peer == null || window.profileMessage == null || !player.hasPermission("expertchat.report")) return;
                finish(backend.mutate(player, window.conversation, window.profileMessage, "report", ""), applied -> {
                    if (Boolean.TRUE.equals(applied)) player.sendMessage(word(player, "Жалоба отправлена.", "Report sent."));
                });
            }
            case "profile-mute" -> {
                String target = group != null ? window.conversation : directId(player.getUniqueId(), peer.player().id());
                finish(backend.muteConversation(player, target, group != null ? !group.muted() : !peer.muted()), saved -> {
                    if (current(player, window) && PROFILE.equals(window.template) && Boolean.TRUE.equals(saved))
                        profileDocument(player, window).ifPresent(document -> owner.updateLive(player.getUniqueId(), window.session, document));
                });
            }
            default -> {
                if (group == null || !event.key().startsWith("group-peer-")) return;
                UUID target = parseUuid(event.key().substring("group-peer-".length()));
                group.members().stream().filter(member -> member.id().equals(target) && !target.equals(player.getUniqueId()))
                        .findFirst().ifPresent(member -> {
                            window.profilePeer = member.id();
                            window.profileName = member.name();
                            window.profileMessage = null;
                            profileDocument(player, window).ifPresent(document -> owner.updateLive(player.getUniqueId(), window.session, document));
                        });
            }
        }
    }

    private void manageGroup(Player player, Window window, GroupProfile group, Uis.Action event) {
        if (window.groupSaving) return;
        String key = event.key();
        UUID actor = player.getUniqueId();
        switch (key) {
            case "group-manage" -> {
                window.groupManaging = true;
                window.groupMember = null;
                window.groupInvite = null;
                window.groupConfirmation = null;
            }
            case "group-manage-back" -> {
                if (window.groupConfirmation != null) window.groupConfirmation = null;
                else window.groupManaging = false;
            }
            case "group-manage-member", "group-manage-invitee" -> {
                if (window.groupConfirmation != null) return;
                if (key.equals("group-manage-member")) window.groupMember = parseUuid(event.value());
                else window.groupInvite = parseUuid(event.value());
            }
            case "group-manage-confirm" -> {
                if (window.groupConfirmation == null) return;
                applyGroupOperation(player, window, window.groupConfirmation, window.groupMember);
                return;
            }
            default -> {
                if (window.groupConfirmation != null || !key.startsWith("manage-")) return;
                GroupOperation operation;
                try { operation = GroupOperation.valueOf(key.substring("manage-".length()).toUpperCase(java.util.Locale.ROOT)); }
                catch (IllegalArgumentException unknown) { return; }
                UUID target = operation == GroupOperation.INVITE ? window.groupInvite : window.groupMember;
                boolean member = target != null && !actor.equals(target) && group.members().stream().anyMatch(entry -> entry.id().equals(target));
                boolean valid = switch (operation) {
                    case LEAVE -> !group.managed();
                    case DELETE -> group.managed();
                    case INVITE -> group.canModerate(actor) && target != null;
                    case KICK -> member && !group.owner().id().equals(target)
                            && (group.managed() || group.canModerate(actor) && !group.moderators().contains(target));
                    case PROMOTE, DEMOTE, TRANSFER -> group.managed() && member;
                };
                if (!valid) return;
                if (Set.of(GroupOperation.LEAVE, GroupOperation.DELETE, GroupOperation.TRANSFER, GroupOperation.KICK).contains(operation))
                    window.groupConfirmation = operation;
                else {
                    applyGroupOperation(player, window, operation, target);
                    return;
                }
            }
        }
        profileDocument(player, window).ifPresent(document -> owner.updateLive(actor, window.session, document));
    }

    private void applyGroupOperation(Player player, Window window, GroupOperation operation, UUID target) {
        window.groupSaving = true;
        finish(backend.manageGroup(player, window.conversation, operation, target), saved -> {
            window.groupSaving = false;
            if (!current(player, window) || !PROFILE.equals(window.template)) return;
            window.groupConfirmation = null;
            if (Boolean.TRUE.equals(saved)) {
                if (!canRead(player, window)) {
                    closeWindow(player.getUniqueId(), window);
                    return;
                }
                if (operation == GroupOperation.KICK) window.groupMember = null;
                if (operation == GroupOperation.INVITE) window.groupInvite = null;
                player.sendMessage(word(player, "Действие выполнено.", "Group action completed."));
            } else player.sendMessage(word(player, "Действие недоступно.", "Group action unavailable."));
            profileDocument(player, window).ifPresent(document -> owner.updateLive(player.getUniqueId(), window.session, document));
        });
    }

    private static String directId(UUID first, UUID second) {
        return first.compareTo(second) < 0 ? "dm:" + first + ":" + second : "dm:" + second + ":" + first;
    }

    private void beginCollection(Player player, Window window, boolean files) {
        window.profileCollection = files ? "files" : "pinned";
        window.collectionCursors.clear();
        window.collectionCursors.add("");
        window.collectionIndex = 0;
        window.collectionPage = null;
        loadCollection(player, window);
    }

    private void loadCollection(Player player, Window window) {
        long request = ++window.collectionRequest;
        window.collectionLoading = true;
        String destination = window.conversation;
        boolean files = window.profileCollection.equals("files");
        String cursor = window.collectionCursors.get(window.collectionIndex);
        finish(backend.collection(player, destination, cursor, files), page -> {
            if (request != window.collectionRequest) return;
            if (page == null) {
                window.collectionLoading = false;
                player.sendMessage(word(player, "Не удалось загрузить список.", "Could not load the list."));
                return;
            }
            if (!current(player, window)
                    || !destination.equals(window.conversation) || window.profileCollection.isEmpty()) return;
            window.collectionPage = page;
            List<CompletableFuture<Optional<MediaView>>> refs = files && media != null ? page.rows().stream()
                    .flatMap(row -> row.attachments().stream()).filter(item -> item.kind().equals("FILE"))
                    .map(item -> media.view(player.getUniqueId(), mediaScope(window), item.id(), "File", false, false, false, true)
                            .exceptionally(failure -> Optional.empty())).toList() : List.of();
            finish(CompletableFuture.allOf(refs.toArray(CompletableFuture<?>[]::new)), ignored -> {
                if (request != window.collectionRequest) return;
                window.collectionLoading = false;
                if (!current(player, window) || !destination.equals(window.conversation)
                        || window.profileCollection.isEmpty() || !canRead(player, window)) return;
                var attachments = refs.stream().flatMap(future -> future.join().stream()).toList();
                var document = layout.collection(player, page, files, attachments, window.collectionIndex > 0);
                if (PROFILE.equals(window.template)) owner.updateLive(player.getUniqueId(), window.session, document);
                else if (MESSENGER.equals(window.template)) navigate(player, window, window.revision, document);
            });
        });
    }

    private void handleCollection(Player player, Window window, Uis.Action event) {
        if (window.collectionPage == null || window.collectionLoading && !event.key().equals("collection-back")) return;
        switch (event.key()) {
            case "collection-newer" -> {
                if (window.collectionIndex > 0) { window.collectionIndex--; loadCollection(player, window); }
            }
            case "collection-older" -> {
                if (!window.collectionPage.before().isEmpty()) {
                    window.collectionCursors.subList(++window.collectionIndex, window.collectionCursors.size()).clear();
                    window.collectionCursors.add(window.collectionPage.before());
                    loadCollection(player, window);
                }
            }
            case "collection-refresh" -> loadCollection(player, window);
            case "collection-back" -> {
                window.profileCollection = "";
                window.collectionRequest++;
                var group = profileDocument(player, window);
                if (group.isPresent()) owner.updateLive(player.getUniqueId(), window.session, group.get());
                else navigate(player, window, event.revision(), build(player, window));
            }
            default -> {
                if (!event.key().startsWith("collection-jump-") || !window.profileCollection.equals("pinned")) return;
                UUID id = parseUuid(event.key().substring("collection-jump-".length()));
                if (id == null || window.collectionPage.rows().stream().noneMatch(row -> row.id().equals(id))) return;
                String destination = window.conversation;
                finish(backend.row(player, destination, id), row -> {
                    if (row == null || !current(player, window) || !destination.equals(window.conversation)
                            || !PROFILE.equals(window.template) || !window.profileCollection.equals("pinned")) return;
                    jumpTo(player, window, destination, row);
                });
            }
        }
    }

    private void jumpTo(Player player, Window window, String destination, Row row) {
        var entry = backend.conversations(player).stream().filter(candidate -> candidate.id().equals(destination)).findFirst();
        if (entry.isEmpty()) return;
        if (!window.conversation.equals(destination)) changeConversation(player, window, entry.get());
        window.profileCollection = "";
        window.search = "";
        window.searchOpen = false;
        window.clearHistoryFilter();
        resetPage(window);
        window.rows = List.of(row);
        window.before = cursorFor(row);
        window.after = cursorFor(row);
        window.tailFollow = false;
        window.loaded = true;
        navigate(player, window, window.revision, build(player, window));
    }

    private void changePreference(Player player, Window window, Uis.Action action) {
        String key = action.key();
        String value = action.value();
        if (window.hudDraft != null || key.equals("hud-editor")) {
            editHud(player, window, key, value);
            return;
        }
        for (var tab : Dev38MessengerLayout.SettingsTab.values()) {
            if (tab.key().equals(key)) {
                window.settingsTab = tab;
                owner.updateLive(player.getUniqueId(), window.session, layout.settings(player, window));
                return;
            }
        }
        if (window.settingsTab == Dev38MessengerLayout.SettingsTab.PRIVACY) {
            if (key.startsWith("settings-unblock-")) {
                UUID target = parseUuid(key.substring("settings-unblock-".length()));
                if (target != null) backend.setBlocked(player, target, false);
            } else if (key.equals("settings-blocked-prev")) window.blockedPage = Math.max(0, window.blockedPage - 1);
            else if (key.equals("settings-blocked-next")) window.blockedPage++;
            else if (!layout.validPreference(key, value)) return;
            if (key.startsWith("settings-")) {
                owner.updateLive(player.getUniqueId(), window.session, layout.settings(player, window));
                return;
            }
        }
        if (!layout.validPreference(key, value)) return;
        finish(backend.setPreference(player, key.equals("customaccent") ? "accent" : key, layout.preferenceValue(key, value)), saved -> {
            if (current(player, window) && SETTINGS.equals(window.template) && Boolean.TRUE.equals(saved)) {
                if (key.equals("gifautoplay") || key.equals("showimages")) window.mediaRefs.clear();
                owner.updateLive(player.getUniqueId(), window.session, layout.settings(player, window));
            }
        });
    }

    private void editHud(Player player, Window window, String key, String value) {
        if (window.schema < dev.expertbridge.api.UiHudPlacement.POSITION_SCHEMA || window.hudSaving) return;
        var standard = AuroraHudLayout.anchored(backend.preference(player, "hudanchor", "TOP_LEFT"),
                backend.preference(player, "callhudanchor", "TOP_RIGHT"));
        switch (key) {
            case "hud-editor" -> window.hudDraft = AuroraHudLayout.parse(
                    backend.preference(player, AuroraHudLayout.PREFERENCE, "")).orElse(standard);
            case "hud-reset" -> window.hudDraft = standard;
            case "hud-cancel" -> window.hudDraft = null;
            case "hud-move" -> {
                if (window.hudDraft == null) return;
                UiGraphs.Move move;
                try { move = UiGraphs.Move.parse(value); } catch (IllegalArgumentException invalid) { return; }
                var point = layout.hudPoint(move);
                window.hudDraft = switch (move.key()) {
                    case "hud-chat" -> new AuroraHudLayout(point, window.hudDraft.call());
                    case "hud-call" -> new AuroraHudLayout(window.hudDraft.chat(), point);
                    default -> window.hudDraft;
                };
            }
            case "hud-save" -> {
                if (window.hudDraft == null) return;
                window.hudSaving = true;
                var stored = window.hudDraft.equals(standard) ? "" : window.hudDraft.value();
                finish(backend.setPreference(player, AuroraHudLayout.PREFERENCE, stored), saved -> {
                    window.hudSaving = false;
                    if (!current(player, window) || !SETTINGS.equals(window.template)) return;
                    if (Boolean.TRUE.equals(saved)) window.hudDraft = null;
                    else player.sendMessage(word(player, "Не удалось сохранить расположение HUD.", "Could not save HUD positions."));
                    owner.updateLive(player.getUniqueId(), window.session, layout.settings(player, window));
                });
                return;
            }
            default -> { return; }
        }
        owner.updateLive(player.getUniqueId(), window.session, layout.settings(player, window));
    }

    private void direct(Player player, Window window, Uis.Action event) {
        switch (event.key()) {
            case "new-channel" -> {
                if (window.pickingGroup) return;
                window.creatingChannel = true;
                window.channelName = "";
                window.channelStatus = "";
            }
            case "new-group" -> {
                if (!window.pickingGroup) {
                    window.pickingGroup = true;
                    window.directName = "";
                    window.directStatus = "";
                    window.directPage = 0;
                    window.groupInvitees.clear();
                } else if (!window.groupInvitees.isEmpty()) {
                    window.creatingChannel = true;
                    window.channelName = "";
                    window.channelStatus = "";
                }
            }
            case "direct-back" -> {
                if (window.pickingGroup) {
                    window.pickingGroup = false;
                    window.groupInvitees.clear();
                } else window.pickingDirect = false;
            }
            case "direct-name" -> {
                window.directName = Dev38MessengerLayout.limit(event.value().strip(), 64);
                window.directPage = 0;
                window.directStatus = "";
            }
            case "direct-prev" -> window.directPage = Math.max(0, window.directPage - 1);
            case "direct-next" -> window.directPage++;
            default -> {
                String prefix = "direct-player-";
                if (!event.key().startsWith(prefix)) return;
                UUID recipient = UUID.fromString(event.key().substring(prefix.length()));
                if (window.pickingGroup) {
                    if (!window.groupInvitees.remove(recipient) && window.groupInvitees.size() < 15
                            && backend.directRecipients(player).stream().anyMatch(candidate -> candidate.id().equals(recipient))) {
                        window.groupInvitees.add(recipient);
                    }
                    scheduleRender(player, window);
                    return;
                }
                String target = backend.openDirect(player, recipient);
                var selected = backend.conversations(player).stream().filter(c -> c.id().equals(target)).findFirst();
                if (selected.isPresent()) {
                    window.pickingDirect = false;
                    if (!window.conversation.equals(target)) changeConversation(player, window, selected.get());
                } else {
                    window.directStatus = word(player, "Игрок больше недоступен.", "The player is no longer available.");
                }
            }
        }
        scheduleRender(player, window);
    }

    private void openMedia(Player player, Window window, Conversation conversation) {
        if (media == null) return;
        media.open(player.getUniqueId(), mediaScope(window));
        if (!hasMediaButtons(player)) {
            window.uploadKind = UploadKind.PHOTO;
            renewInput(player, window, conversation);
        }
    }

    private boolean hasMediaButtons(Player player) {
        return service.capabilities(player.getUniqueId()).filter(peer -> peer.schema() >= 37).isPresent();
    }

    private void selectInput(Player player, Window window, UploadKind kind) {
        if (kind == UploadKind.FILE && window.schema < MediaView.FILE_SCHEMA) return;
        if (media == null || !hasMediaButtons(player) || window.edit != null || !window.canStage()
                || (kind == UploadKind.STICKER ? !media.stickersAvailable() : !media.httpAvailable(player.getUniqueId()))) return;
        var target = conversation(player, window).orElse(null);
        if (target == null || !target.writable()) return;
        if (window.uploadKind == kind) {
            closePicker(window);
            scheduleRender(player, window);
            return;
        }
        closePicker(window);
        if (!backend.allowsAttachment(player, target.id(), kind.content)) return;
        window.uploadKind = kind;
        if (kind == UploadKind.STICKER) loadStickers(player, window, 1);
        else renewInput(player, window, target);
        scheduleRender(player, window);
    }

    private void expressions(Player player, Window window) {
        if (window.schema < 38 || window.edit != null || !window.canStage()) return;
        if (window.uploadKind != null && window.uploadKind.expressions()) {
            closePicker(window);
            scheduleRender(player, window);
            return;
        }
        selectExpressions(player, window);
    }

    private void selectExpressions(Player player, Window window) {
        if (window.schema < 38 || window.edit != null || !window.canStage() || !canWrite(player, window)) return;
        closePicker(window);
        window.uploadKind = UploadKind.EMOJI;
        scheduleRender(player, window);
    }

    private void stickerPage(Player player, Window window, int offset) {
        var catalog = window.stickerCatalog;
        if (catalog == null) return;
        int page = catalog.page() + offset;
        if (page >= 1 && page <= catalog.pages()) loadStickers(player, window, page);
    }

    private void loadStickers(Player player, Window window, int page) {
        if (window.inputPending || window.uploadKind != UploadKind.STICKER) return;
        long revision = window.uploadRevision;
        window.inputPending = true;
        finish(media.stickers(player.getUniqueId(), page), catalog -> {
            if (!current(player, window) || revision != window.uploadRevision) return;
            window.inputPending = false;
            if (catalog != null && catalog.admitted()) {
                window.stickerCatalog = catalog;
                window.stickerPreviews.clear();
                if (window.schema >= dev.expertbridge.api.ChatSurface.INLINE_SCHEMA) {
                    var previews = catalog.packs().stream().flatMap(pack -> pack.stickers().stream()
                            .map(sticker -> java.util.Map.entry(pack.id(), sticker))).limit(12).toList();
                    for (var entry : previews) {
                        var sticker = entry.getValue();
                        finish(media.stickerPreview(player.getUniqueId(), entry.getKey(), sticker), preview -> {
                            if (preview == null || !current(player, window) || revision != window.uploadRevision
                                    || window.stickerCatalog != catalog) return;
                            preview.ifPresent(value -> {
                                window.stickerPreviews.put(stickerKey(entry.getKey(), sticker.id()), value);
                                scheduleRender(player, window);
                            });
                        });
                    }
                }
                window.status = "";
                scheduleRender(player, window);
            } else {
                status(player, window, "Не удалось открыть стикеры. Попробуй ещё раз.", "Could not load stickers. Try again.");
            }
        });
    }

    private void stageSticker(Player player, Window window, String key, long sequence) {
        var catalog = window.stickerCatalog;
        if (catalog == null || window.uploadKind != UploadKind.STICKER || window.inputPending || window.edit != null
                || !canWrite(player, window) || !backend.allowsAttachment(player, window.conversation, "STICKER")) return;
        long revision = window.uploadRevision;
        UUID viewer = player.getUniqueId();
        var scope = mediaScope(window);
        for (var pack : catalog.packs()) {
            for (var sticker : pack.stickers()) {
                if (!stickerKey(pack.id(), sticker.id()).equals(key)) continue;
                window.inputPending = true;
                finish(media.sticker(viewer, scope, pack.id(), sticker.id()), staged -> {
                    if (!current(player, window) || revision != window.uploadRevision) {
                        if (staged != null) staged.ifPresent(id -> media.discard(viewer, scope, id));
                        return;
                    }
                    window.inputPending = false;
                    if (staged == null || staged.isEmpty()) {
                        status(player, window, "Стикер недоступен.", "This sticker is unavailable.");
                        return;
                    }
                    if (window.schema >= dev.expertbridge.api.ChatSurface.INLINE_SCHEMA && window.draftMedia.isEmpty()) {
                        UUID stickerId = staged.get();
                        String target = window.conversation;
                        window.inputPending = true;
                        finish(backend.submit(player, window.session, Long.MAX_VALUE - sequence, scope.scope(), target,
                                "", window.reply, List.of(stickerId)), message -> {
                            if (message == null) media.discard(viewer, scope, stickerId);
                            if (!current(player, window) || revision != window.uploadRevision) return;
                            window.inputPending = false;
                            if (message == null) {
                                status(player, window, "Стикер не отправлен.", "Sticker was not sent.");
                                return;
                            }
                            window.reply = null;
                            window.status = "";
                            closePicker(window);
                            queueRefresh(viewer, window);
                            scheduleRender(player, window);
                        });
                        return;
                    }
                    attachment(player, window, staged.get(), true);
                });
                return;
            }
        }
    }

    static String stickerKey(String pack, String sticker) {
        String identity = pack + "/" + sticker;
        return "sticker-entry-" + UUID.nameUUIDFromBytes(identity.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private void resetInput(Player player, Window window) {
        closePicker(window);
        if (!hasMediaButtons(player)) {
            window.uploadKind = UploadKind.PHOTO;
            conversation(player, window).ifPresent(entry -> renewInput(player, window, entry));
        }
    }

    private static void closePicker(Window window) {
        window.input = null;
        window.uploadKind = null;
        window.stickerCatalog = null;
        window.stickerPreviews.clear();
        window.inputPending = false;
        window.uploadRevision++;
    }

    private void closeMedia(UUID player, Window window) {
        if (media != null && window.session != null) media.close(player, mediaScope(window));
    }

    private void renewInput(Player player, Window window, Conversation conversation) {
        if (media == null || !conversation.writable() || window.inputPending
                || window.uploadKind == null || (window.uploadKind == UploadKind.STICKER || window.uploadKind == UploadKind.EMOJI)) return;
        UUID id = player.getUniqueId();
        var scope = mediaScope(window);
        long revision = window.uploadRevision;
        boolean voice = window.uploadKind == UploadKind.VOICE;
        boolean file = window.uploadKind == UploadKind.FILE;
        if ((voice || file) && !backend.allowsAttachment(player, conversation.id(), window.uploadKind.content)) return;
        window.inputPending = true;
        var grant = file ? media.file(id, scope) : voice ? media.voice(id, scope) : media.input(id, scope,
                window.uploadKind == UploadKind.PHOTO && backend.allowsAttachment(player, conversation.id(), "IMAGE"),
                (window.uploadKind == UploadKind.GIF || !hasMediaButtons(player)) && backend.allowsAttachment(player, conversation.id(), "GIF"));
        finish(grant, input -> {
            if (current(player, window) && revision == window.uploadRevision) {
                window.inputPending = false;
                window.input = input == null ? null : input.orElse(null);
                if (window.input == null && hasMediaButtons(player)) window.uploadKind = null;
                scheduleRender(player, window);
            }
        });
    }

    private void attachment(Player player, Window window, String receipt) {
        UUID id = parseUuid(receipt);
        if (id != null) attachment(player, window, id, false);
    }

    private void attachment(Player player, Window window, UUID mediaId, boolean sticker) {
        if (media == null || !canWrite(player, window) || window.edit != null || !window.canStage()
                || !sticker && window.input == null || window.draftMedia.containsKey(mediaId)) return;
        var scope = mediaScope(window);
        long revision = window.uploadRevision;
        finish(media.staged(player.getUniqueId(), scope, mediaId), accepted -> {
            if (accepted != null && accepted.isPresent() && current(player, window) && revision == window.uploadRevision && window.canStage()) {
                window.draftMedia.put(mediaId, accepted.get());
                closePicker(window);
                selectDraftMedia(player, window, mediaId);
            }
        });
    }

    private static UUID parseUuid(String value) {
        try { return UUID.fromString(value); } catch (IllegalArgumentException invalid) { return null; }
    }

    private void selectDraftMedia(Player player, Window window, UUID id) {
        window.draftSelected = id;
        window.draftPreview = null;
        window.draftPreviewRetry = 0;
        requestDraftPreview(player, window);
        scheduleRender(player, window);
    }

    private void requestDraftPreview(Player player, Window window) {
        var id = window.draftSelected;
        var attachment = id == null ? null : window.draftMedia.get(id);
        if (media == null || window.schema < MeasuredList.MEDIA_COLLECTION_SCHEMA || attachment == null
                || !new Attachment(id, attachment.kind().name()).image() || window.draftPreviewRetry > System.currentTimeMillis()) return;
        window.draftPreviewRetry = System.currentTimeMillis() + 15_000;
        long scope = window.scopeVersion;
        finish(media.stagedPreview(player.getUniqueId(), mediaScope(window), id, word(player, "Вложение", "Attachment")), result -> {
            if (current(player, window) && window.scopeVersion == scope && id.equals(window.draftSelected)
                    && result != null && result.filter(view -> (long) view.content().width() * view.content().height() <= 8L * 1024 * 1024).isPresent()) {
                window.draftPreview = result.get();
                scheduleRender(player, window);
            }
        });
    }

    private void removeAttachment(Player player, Window window, UUID id) {
        if (media == null || window.submitting || window.draftMedia.remove(id) == null) return;
        media.discard(player.getUniqueId(), mediaScope(window), id);
        selectDraftMedia(player, window, window.draftMedia.keySet().stream().findFirst().orElse(null));
        window.status = "";
        resetInput(player, window);
    }

    private void visibleMedia(Player player, Window window, MeasuredList.Visible visible) {
        if (media == null || !media.httpAvailable(player.getUniqueId())) return;
        boolean images = Boolean.parseBoolean(backend.preference(player, "showimages", "true"));
        boolean voice = hasMediaButtons(player);
        boolean files = window.schema >= MediaView.FILE_SCHEMA;
        if (!images && !voice && !files) return;
        var scope = mediaScope(window);
        long scopeVersion = window.scopeVersion;
        boolean inside = false;
        int requested = 0;
        long now = System.currentTimeMillis();
        for (Row row : window.rows) {
            String key = row.id().toString();
            if (key.equals(visible.first())) inside = true;
            if (inside) for (var item : row.attachments()) {
            if (window.schema < MeasuredList.MEDIA_COLLECTION_SCHEMA && !item.id().equals(row.attachmentId())) break;
            UUID mediaId = item.id();
            MediaView existing = window.mediaRefs.get(mediaId);
            boolean voiceNote = "VOICE".equals(item.kind());
            boolean file = "FILE".equals(item.kind());
            boolean display = file ? files : voiceNote ? voice : images && item.image();
            if (requested < MEDIA_VISIBLE_LIMIT && display
                    && (existing == null || existing.content().expiresAtMillis() <= now + 10_000)
                    && window.mediaRetry.getOrDefault(mediaId, 0L) < now && !window.mediaPending.contains(mediaId)) {
                requested++;
                window.mediaPending.add(mediaId);
                boolean animate = Boolean.parseBoolean(backend.preference(player, "gifautoplay", "false"));
                String fallback = voiceNote ? word(player, "Голосовое сообщение", "Voice message")
                        : item.kind().equals("GIF") ? "GIF" : word(player, "Изображение", "Image");
                finish(media.view(player.getUniqueId(), scope, mediaId, fallback, animate, images, voice, files), view -> {
                    if (current(player, window) && scopeVersion == window.scopeVersion) {
                        window.mediaPending.remove(mediaId);
                        if (view == null || view.isEmpty()) window.mediaRetry.put(mediaId, System.currentTimeMillis() + 15_000);
                        if (view == null) return;
                        view.ifPresent(ref -> {
                            window.mediaRefs.put(mediaId, ref);
                            if (window.mediaRefs.size() > MEDIA_CACHE_LIMIT) window.mediaRefs.pollFirstEntry();
                        });
                        if (view.isPresent()) scheduleRender(player, window);
                    }
                });
            }
            }
            if (key.equals(visible.last())) break;
        }
    }

    private Optional<Conversation> conversation(Player player, Window window) {
        return backend.conversations(player).stream().filter(entry -> entry.id().equals(window.conversation)).findFirst();
    }

    private boolean canRead(Player player, Window window) {
        return current(player, window) && player.hasPermission("expertchat.use") && conversation(player, window).isPresent();
    }

    private boolean canWrite(Player player, Window window) {
        return current(player, window) && player.hasPermission("expertchat.use")
                && conversation(player, window).map(Conversation::writable).orElse(false);
    }

    private UiDocument build(Player player, Window window) {
        if (window.creatingChannel) return layout.createChannel(player, window);
        if (window.pickingDirect) return layout.direct(player, window, backend.directRecipients(player));
        var available = backend.conversations(player);
        var selected = available.stream().filter(it -> it.id().equals(window.conversation)).findFirst().orElseThrow();
        return layout.messenger(player, window, available, selected);
    }

    private void scheduleRender(Player player, Window window) {
        window.renderRequested = true;
        if (window.renderScheduled) return;
        window.renderScheduled = true;
        Bukkit.getScheduler().runTask(plugin, () -> {
            window.renderScheduled = false;
            if (!current(player, window) || !MESSENGER.equals(window.template) || !canRead(player, window)
                    || !owner.current(player.getUniqueId(), window.session, window.revision)) return;
            try {
                window.renderRequested = !owner.updateLive(player.getUniqueId(), window.session, build(player, window));
            } catch (IllegalArgumentException invalid) {
                plugin.getLogger().log(Level.WARNING, "ExpertBridge rejected the ExpertChat window", invalid);
                closeWindow(player.getUniqueId(), window);
                player.sendMessage(word(player, "Окно ExpertChat недоступно. История открывается через /chat history.",
                        "The ExpertChat window is unavailable. Use /chat history."));
            }
        });
    }

    private void status(Player player, Window window, String russian, String english) {
        window.status = word(player, russian, english);
        scheduleRender(player, window);
    }

    private void createChannelAction(Player player, Window window, Uis.Action event) {
        if (window.channelPending) return;
        switch (event.key()) {
            case "new-channel-back" -> window.creatingChannel = false;
            case "new-channel-name" -> {
                window.channelName = Dev38MessengerLayout.limit(event.value(), 48);
                window.channelStatus = "";
                return;
            }
            case "new-channel-submit" -> {
                if (window.channelName.isBlank()) {
                    window.channelStatus = word(player, "Введи название канала", "Enter a channel name");
                    break;
                }
                window.channelPending = true;
                var creation = window.pickingGroup
                        ? backend.createGroup(player, window.channelName, Set.copyOf(window.groupInvitees))
                        : backend.createChannel(player, window.channelName);
                creation.whenComplete((id, failure) ->
                        Bukkit.getScheduler().runTask(plugin, () -> {
                            if (!current(player, window)) return;
                            window.channelPending = false;
                            var conversation = id == null ? null : backend.conversations(player).stream()
                                    .filter(entry -> entry.id().equals(id)).findFirst().orElse(null);
                            if (conversation != null) {
                                window.creatingChannel = false;
                                window.pickingDirect = false;
                                window.pickingGroup = false;
                                window.groupInvitees.clear();
                                changeConversation(player, window, conversation);
                            } else {
                                window.channelStatus = word(player, "Канал не создан. Попробуй ещё раз.", "Channel not created. Try again.");
                                scheduleRender(player, window);
                            }
                        }));
            }
            default -> { return; }
        }
        scheduleRender(player, window);
    }

    private Window window(UUID player, UUID session) {
        Window window = windows.get(player);
        return window != null && session.equals(window.session) ? window : null;
    }

    private boolean current(Player player, Window window) {
        return player.isOnline() && windows.get(player.getUniqueId()) == window;
    }

    private void closeWindow(UUID id, Window window) {
        if (!windows.remove(id, window)) return;
        dispose(id, window);
        owner.close(id, window.session);
    }

    private void dispose(UUID id, Window window) {
        Player player = Bukkit.getPlayer(id);
        if (player != null) stopActivity(player, window);
        closeMedia(id, window);
    }

    private <T> void finish(CompletionStage<T> stage, Consumer<T> callback) {
        stage.whenComplete((result, failure) -> onServer(() -> callback.accept(failure == null ? result : null)));
    }

    private void onServer(Runnable action) {
        try {
            Bukkit.getScheduler().runTask(plugin, action);
        } catch (IllegalPluginAccessException disabled) {
            // The plugin can disable while a storage/media operation is still completing.
        }
    }

    static void resetPage(Window window) {
        window.generation++;
        window.before = "";
        window.after = "";
        window.rows = List.of();
        window.loaded = false;
        window.tailFollow = true;
        window.visible = null;
        window.rowPending.clear();
        window.rowDirty.clear();
    }

    static ActionId action(String name) { return new ActionId(NAMESPACE + ":" + name); }

    static String scopeKey(String conversation) {
        return UUID.nameUUIDFromBytes(conversation.getBytes(StandardCharsets.UTF_8)).toString();
    }

    public static String cursorFor(Row row) { return row.created().toEpochMilli() + "." + row.id(); }

    private static String validCursor(String cursor) {
        return UiDocument.validOpaqueKey(cursor) ? cursor : "";
    }

    private static MediaService.UiScope mediaScope(Window window) {
        return new MediaService.UiScope(window.session, scopeKey(window.conversation));
    }

    static String word(Player player, String russian, String english) {
        return player.locale().getLanguage().equals("ru") ? russian : english;
    }

    enum UploadKind {
        PHOTO("IMAGE"), VOICE("VOICE"), GIF("GIF"), STICKER("STICKER"), EMOJI(""), FILE("FILE");

        final String content;

        UploadKind(String content) { this.content = content; }

        boolean expressions() { return this == EMOJI || this == GIF || this == STICKER; }
    }

    static final class Window {
        AuroraHudLayout hudDraft;
        boolean hudSaving;
        HistoryFilter historyFilter = HistoryFilter.NONE;
        String filterAuthor = "";
        String filterFrom = "";
        String filterUntil = "";
        String filterKind = "";
        boolean filtersOpen;
        boolean pinPending;

        boolean searching() { return !search.isEmpty() || historyFilter.active(); }

        void clearHistoryFilter() {
            historyFilter = HistoryFilter.NONE;
            filterAuthor = filterFrom = filterUntil = filterKind = "";
            filtersOpen = false;
        }
        Dev38MessengerLayout.SettingsTab settingsTab = Dev38MessengerLayout.SettingsTab.APPEARANCE;
        int blockedPage;
        UUID profilePeer;
        String profileName;
        UUID profileMessage;
        boolean groupEditing;
        boolean groupManaging;
        UUID groupMember, groupInvite;
        GroupOperation groupConfirmation;
        boolean groupSaving;
        String groupLabel;
        String groupDescription;
        UUID groupAvatar;
        String profileCollection = "";
        final List<String> collectionCursors = new ArrayList<>();
        int collectionIndex;
        long collectionRequest;
        boolean collectionLoading;
        Page collectionPage;
        String globalQuery = "";
        List<SearchHit> globalHits = List.of();
        boolean globalLoading;
        UUID session;
        ActionId template = MESSENGER;
        long revision;
        long generation = 1;
        long scopeVersion;
        String conversation;
        String search = "";
        boolean searchOpen;
        String navSearch = "";
        String directName = "";
        String directStatus = "";
        int directPage;
        boolean pickingDirect;
        boolean creatingChannel;
        boolean channelPending;
        boolean pickingGroup;
        final Set<UUID> groupInvitees = new java.util.LinkedHashSet<>();
        String channelName = "";
        String channelStatus = "";
        String callSummary = "";
        String before = "";
        String after = "";
        String status = "";
        List<Row> rows = List.of();
        boolean loading;
        boolean loaded;
        boolean loadRequested;
        boolean typing;
        boolean tailFollow = true;
        boolean renderScheduled;
        boolean renderRequested;
        boolean refreshScheduled;
        boolean refreshRequested;
        UUID reply;
        UUID edit;
        final Map<UUID, MediaAttachment> draftMedia = new LinkedHashMap<>();
        UUID draftSelected;
        MediaView draftPreview;
        long draftPreviewRetry;
        boolean submitting;
        boolean galleryLoading;
        GalleryFrame gallery;

        boolean canStage() {
            return !submitting && draftMedia.size() < (schema >= MeasuredList.MEDIA_COLLECTION_SCHEMA ? MeasuredList.MAX_ROW_MEDIA : 1);
        }

        void clearDraftMedia() {
            draftMedia.clear();
            draftSelected = null;
            draftPreview = null;
            draftPreviewRetry = 0;
        }
        AttachmentInput input;
        UploadKind uploadKind;
        long uploadRevision;
        boolean inputPending;
        int schema = 37;
        boolean mediaAvailable;
        boolean stickersAvailable;
        MediaService.StickerCatalogPage stickerCatalog;
        final java.util.Map<String, MediaView> stickerPreviews = new java.util.HashMap<>();
        MeasuredList.Visible visible;
        final LinkedHashMap<UUID, MediaView> mediaRefs = new LinkedHashMap<>(16, 0.75f, true);
        final Map<UUID, Long> mediaRetry = new LinkedHashMap<>();
        final Set<UUID> mediaPending = new java.util.HashSet<>();
        final Set<UUID> rowPending = new java.util.HashSet<>();
        final Set<UUID> rowDirty = new java.util.HashSet<>();

        Window(String conversation) { this.conversation = conversation; }

        boolean startLoad() {
            if (loading) return false;
            loading = true;
            return true;
        }

        void deferLoad() {
            loading = false;
            loadRequested = true;
        }

        boolean finishLoad(long generation) {
            loading = false;
            return generation == this.generation;
        }
    }

    static final class HistoryLoadGate {
        private final Map<UUID, Window> active = new LinkedHashMap<>();

        boolean acquire(UUID player, Window window) {
            return active.putIfAbsent(player, window) == null;
        }

        void release(UUID player, Window window) {
            active.remove(player, window);
        }
    }
}
