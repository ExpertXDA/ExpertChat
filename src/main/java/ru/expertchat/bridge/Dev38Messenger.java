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
    static final ActionId CARD = action("card");
    static final int PAGE_SIZE = 24;
    private static final int ROW_LIMIT = 72;
    private static final int MEDIA_VISIBLE_LIMIT = 6;
    private static final int MEDIA_CACHE_LIMIT = 16;

    public record Conversation(String id, String label, boolean writable, boolean direct, double radius, String symbol) {}

    public record DirectRecipient(UUID id, String name) {}

    public record Row(UUID id, UUID authorId, String author, String text, Instant created, UUID attachmentId,
                      String kind, UUID replyId, long version, String reactions, boolean pinned) {}

    public record Page(List<Row> rows, String before, String after) {
        public Page {
            rows = List.copyOf(rows);
            before = validCursor(before);
            after = validCursor(after);
        }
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

        CompletionStage<Page> history(Player player, String id, String search, String cursor, boolean before, int limit);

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
        this.layout = new Dev38MessengerLayout(backend, player -> service.capabilities(player.getUniqueId())
                .filter(peer -> peer.schema() >= 37).isPresent());
        bridgeApi = Bukkit.getServicesManager().load(ExpertBridgeApi.class);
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
            if (message != null && window.search.isEmpty() && window.rows.stream().anyMatch(row -> row.id().equals(message))) {
                refreshRow(player, window, message);
            } else if (window.tailFollow || message != null && !window.search.isEmpty()) {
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
                if (prior.attachmentId() != null) window.mediaRefs.remove(prior.attachmentId());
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
            if (window.input != null && window.attachment == null && window.input.expiresAtMillis() < now + 10_000) {
                conversation(player, window).ifPresent(current -> renewInput(player, window, current));
            }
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
        if (SETTINGS.equals(event.template())) {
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
                    if (!window.searchOpen && !window.search.isEmpty()) changeSearch(player, window, "");
                    else scheduleRender(player, window);
                }
                case "channel-search" -> {
                    window.navSearch = Dev38MessengerLayout.limit(event.value().strip(), 100);
                    scheduleRender(player, window);
                }
                case "history" -> historyAction(player, window, event);
                case "settings" -> navigate(player, window, event.revision(), layout.settings(player, window.schema));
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
                    if (media != null && window.attachment != null) media.discard(player.getUniqueId(), mediaScope(window), window.attachment);
                    window.attachment = null;
                    window.status = "";
                    resetInput(player, window);
                    scheduleRender(player, window);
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
                }
            }
        }
    }

    private void changeSearch(Player player, Window window, String value) {
        String search = Dev38MessengerLayout.limit(value.strip(), 100);
        if (search.equals(window.search)) return;
        window.search = search;
        resetPage(window);
        scheduleRender(player, window);
        load(player, window, "", true, PAGE_SIZE);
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
        window.reply = null;
        window.edit = null;
        window.attachment = null;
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
        }
    }

    private void rowAction(Player player, Window window, Row row, String item, long revision) {
        var current = conversation(player, window).orElse(null);
        if (current == null || !layout.hasRowAction(player, current, row, item)) return;
        switch (item) {
            case "reply", "edit" -> {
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

    private CompletionStage<Uis.DraftReply> onSubmit(Uis.DraftSubmit request) {
        Window window = window(request.player(), request.session());
        Player player = Bukkit.getPlayer(request.player());
        if (player == null) return CompletableFuture.completedFuture(Uis.DraftReply.rejected("Player disconnected"));
        var rejected = Uis.DraftReply.rejected(word(player, "Сообщение отклонено сервером.", "The server rejected this message."));
        if (window == null || !MESSENGER.equals(window.template) || !action("submit").equals(request.action())
                || !scopeKey(window.conversation).equals(request.scope()) || !canWrite(player, window)
                || !request.replyTo().equals(window.reply == null ? "" : window.reply.toString())
                || !request.stagedAttachments().equals(window.attachment == null ? List.of() : List.of(window.attachment.toString()))) {
            return CompletableFuture.completedFuture(rejected);
        }
        String target = window.conversation;
        UUID edit = window.edit;
        CompletionStage<UUID> result = edit == null ? backend.submit(player, request.session(), request.requestId(), request.scope(),
                target, request.text(), window.reply, window.attachment == null ? List.of() : List.of(window.attachment))
                : backend.mutate(player, target, edit, "edit", request.text()).thenApply(ok -> Boolean.TRUE.equals(ok) ? edit : null);
        return result.handle((id, failure) -> {
            if (failure != null || id == null) return rejected;
            onServer(() -> {
                if (!current(player, window) || !target.equals(window.conversation)) return;
                stopActivity(player, window);
                window.reply = null;
                window.edit = null;
                window.attachment = null;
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
            request = backend.history(player, window.conversation, window.search, cursor, before, bounded);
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
        for (Row row : window.rows) if (row.attachmentId() != null) attachmentIds.add(row.attachmentId());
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

    private void changePreference(Player player, Window window, Uis.Action action) {
        String key = action.key();
        String value = action.value();
        if (!layout.validPreference(key, value)) return;
        finish(backend.setPreference(player, key, layout.preferenceValue(key, value)), saved -> {
            if (current(player, window) && SETTINGS.equals(window.template) && Boolean.TRUE.equals(saved)) {
                if (key.equals("gifautoplay") || key.equals("showimages")) window.mediaRefs.clear();
                owner.updateLive(player.getUniqueId(), window.session, layout.settings(player, window.schema));
            }
        });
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
        if (media == null || !hasMediaButtons(player) || window.edit != null || window.attachment != null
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
        if (window.schema < 38 || window.edit != null || window.attachment != null) return;
        if (window.uploadKind != null && window.uploadKind.expressions()) {
            closePicker(window);
            scheduleRender(player, window);
            return;
        }
        selectExpressions(player, window);
    }

    private void selectExpressions(Player player, Window window) {
        if (window.schema < 38 || window.edit != null || window.attachment != null || !canWrite(player, window)) return;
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
                    if (window.schema >= dev.expertbridge.api.ChatSurface.INLINE_SCHEMA) {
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
                    window.attachment = staged.get();
                    window.status = word(player, "Стикер прикреплён · Enter — отправить", "Sticker attached · Enter to send");
                    closePicker(window);
                    scheduleRender(player, window);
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
        if (voice && !backend.allowsAttachment(player, conversation.id(), "VOICE")) return;
        window.inputPending = true;
        var grant = voice ? media.voice(id, scope) : media.input(id, scope,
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
        if (media == null || !canWrite(player, window) || window.edit != null || window.input == null) return;
        UUID mediaId;
        try {
            mediaId = UUID.fromString(receipt);
        } catch (IllegalArgumentException invalid) {
            return;
        }
        var scope = mediaScope(window);
        long revision = window.uploadRevision;
        finish(media.pending(player.getUniqueId(), scope, mediaId), accepted -> {
            if (Boolean.TRUE.equals(accepted) && current(player, window) && revision == window.uploadRevision) {
                window.attachment = mediaId;
                closePicker(window);
                scheduleRender(player, window);
            }
        });
    }

    private void visibleMedia(Player player, Window window, MeasuredList.Visible visible) {
        if (media == null || !media.httpAvailable(player.getUniqueId())) return;
        boolean images = Boolean.parseBoolean(backend.preference(player, "showimages", "true"));
        boolean voice = hasMediaButtons(player);
        if (!images && !voice) return;
        var scope = mediaScope(window);
        long scopeVersion = window.scopeVersion;
        boolean inside = false;
        int requested = 0;
        long now = System.currentTimeMillis();
        for (Row row : window.rows) {
            String key = row.id().toString();
            if (key.equals(visible.first())) inside = true;
            UUID mediaId = row.attachmentId();
            MediaView existing = mediaId == null ? null : window.mediaRefs.get(mediaId);
            boolean voiceNote = "VOICE".equalsIgnoreCase(row.kind());
            if (inside && mediaId != null && requested < MEDIA_VISIBLE_LIMIT && (voiceNote ? voice : images && layout.isImage(row))
                    && (existing == null || existing.content().expiresAtMillis() <= now + 10_000)
                    && window.mediaRetry.getOrDefault(mediaId, 0L) < now && !window.mediaPending.contains(mediaId)) {
                requested++;
                window.mediaPending.add(mediaId);
                boolean animate = Boolean.parseBoolean(backend.preference(player, "gifautoplay", "false"));
                String fallback = voiceNote ? word(player, "Голосовое сообщение", "Voice message")
                        : row.kind().equalsIgnoreCase("GIF") ? "GIF" : word(player, "Изображение", "Image");
                finish(media.view(player.getUniqueId(), scope, mediaId, fallback, animate, images, voice), view -> {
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
        PHOTO("IMAGE"), VOICE("VOICE"), GIF("GIF"), STICKER("STICKER"), EMOJI("");

        final String content;

        UploadKind(String content) { this.content = content; }

        boolean expressions() { return this == EMOJI || this == GIF || this == STICKER; }
    }

    static final class Window {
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
        UUID attachment;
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
