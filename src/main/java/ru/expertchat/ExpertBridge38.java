package ru.expertchat;

import ru.expertchat.bridge.AuroraTheme;

import dev.expertbridge.api.ActionId;
import dev.expertbridge.api.AttachmentInput;
import dev.expertbridge.api.MediaView;
import dev.expertbridge.api.ExpertBridgeApi;
import dev.expertbridge.api.Subscription;
import dev.expertbridge.api.UiDocument;
import dev.expertbridge.api.UiNodes;
import dev.expertbridge.api.Uis;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;
import ru.expertchat.bridge.Dev38ChatSurface;
import ru.expertchat.bridge.Dev38Media;
import ru.expertchat.bridge.Dev38Messenger;
import ru.expertchat.bridge.CallPanel;
import ru.expertchat.media.MediaService;
import ru.expertchat.voice.CallService;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Level;

/** Link to the optional SDK from this class only. ExpertChat stays operational without its provider. */
final class ExpertBridge38 implements ChatPresentation, Listener, AutoCloseable {
    static final String COMPOSER_SCOPE = "composer";
    private static final ActionId ATTACHMENT = new ActionId(Dev38Messenger.NAMESPACE + ":chat-attachment");
    private static final ActionId SEND_ATTACHMENT = new ActionId(Dev38Messenger.NAMESPACE + ":chat-attachment/send");
    private final ExpertChatPlugin plugin;
    private final ChatService chat;
    private final Uis.Owner owner;
    private final ChatBridgeBackend backend;
    private final AuroraHud hud;
    private record Burst(long expires, int count) {}
    private final Map<UUID, Map<String, Burst>> notifications = new HashMap<>();
    private final Dev38Messenger messenger;
    private final CallPanel callPanel;
    private final CallHotkeys callHotkeys;
    private final Dev38ChatSurface surface;
    private final Dev38Media media;
    private final Map<UUID, MediaService.UiScope> composers = new HashMap<>();
    private final Map<UUID, AttachmentWindow> attachments = new HashMap<>();
    private final Map<UUID, LinkedHashMap<UUID, UUID>> recentAttachments = new HashMap<>();
    private final Subscription attachmentActions;
    private final Subscription attachmentCloses;
    private final BukkitTask activity;
    private final BukkitTask callHudActivity;

    private record AttachmentWindow(MediaService.UiScope scope, String destination, boolean voice) {}

    static boolean compatible(Plugin candidate) {
        if (candidate == null || !candidate.isEnabled()) return false;
        String version = candidate.getPluginMeta().getVersion();
        if (version.equals("3.0.0") || version.matches("[45]\\.[0-9]{1,4}\\.[0-9]{1,4}(-dev\\.[0-9]{1,4})?")) return true;
        if (!version.matches("3\\.0\\.0-dev\\.[0-9]{1,4}")) return false;
        return Integer.parseInt(version.substring(version.lastIndexOf('.') + 1)) >= 38;
    }

    static ExpertBridge38 attach(ExpertChatPlugin plugin, ChatService chat, MediaService media, CallService calls) {
        ExpertBridgeApi api = Bukkit.getServicesManager().load(ExpertBridgeApi.class);
        if (api == null || !api.hasUis()) {
            return null;
        }
        Uis uis = api.uis();
        Uis.Owner owner = uis.register(Dev38Messenger.NAMESPACE);
        try {
            return new ExpertBridge38(plugin, chat, media, calls, api, uis, owner);
        } catch (RuntimeException | LinkageError failure) {
            owner.close();
            throw failure;
        }
    }

    private ExpertBridge38(ExpertChatPlugin plugin, ChatService chat, MediaService mediaService, CallService calls,
                           ExpertBridgeApi api, Uis uis, Uis.Owner owner) {
        this.plugin = plugin;
        this.chat = chat;
        this.owner = owner;
        this.backend = new ChatBridgeBackend(chat, mediaService, calls);
        this.media = new Dev38Media(mediaService, player ->
                uis.capabilities(player).filter(peer -> peer.schema() >= MediaView.PINNED_HTTPS_SCHEMA).isPresent());
        this.messenger = new Dev38Messenger(plugin, uis, owner, backend, media);
        this.surface = new Dev38ChatSurface(plugin, api, uis, owner, new Dev38ChatSurface.Backend() {
            @Override public String channelLabel(Player player) {
                UUID recipient = chat.composerPeer(player);
                if (recipient != null) {
                    var peer = Bukkit.getPlayer(recipient);
                    return peer != null && chat.directAllowed(player, peer) ? "@" + peer.getName()
                            : word(player, "Личное сообщение", "Direct message");
                }
                return isPrefixMode(player) ? word(player, "По префиксу", "Prefix mode") : chat.selected(player).label();
            }

            @Override public void toggle(Player player) {
                String local = chat.config().defaultChannel();
                String global = chat.config().globalChannel();
                chat.select(player, global.equals(chat.selected(player).id()) ? local : global);
            }

            @Override public boolean isPrefixMode(Player player) { return chat.preferences(player).mode() == ChatModel.Mode.PREFIX; }

            @Override public void prefixMode(Player player) { chat.setMode(player, ChatModel.Mode.PREFIX); }

            @Override public String selected(Player player) {
                UUID peer = chat.composerPeer(player);
                if (peer != null) return "dm." + peer;
                return isPrefixMode(player) ? "prefix" : "channel." + chat.selected(player).id();
            }

            @Override public List<UiDocument.Option> destinations(Player player) {
                return composerOptions(player);
            }

            @Override public void select(Player player, String option) {
                if (composerOptions(player).stream().noneMatch(entry -> entry.enabled() && entry.value().equals(option))) return;
                if (option.equals("prefix")) prefixMode(player);
                else if (option.startsWith("channel.")) chat.select(player, option.substring(8));
                else if (option.startsWith("dm.")) chat.selectDirect(player, UUID.fromString(option.substring(3)));
            }

            @Override public boolean canAttach(Player player, boolean voice) {
                return media.httpAvailable(player.getUniqueId()) && canAttachTo(player, composerDestination(player), voice);
            }

            @Override public void attach(Player player, boolean voice) { openAttachment(player, voice); }

            @Override public boolean open(Player player) { return messenger.open(player); }

            @Override public void composerActivity(Player player, boolean open) { composer(player, open); }

            @Override public void retryMedia(Player player, UUID delivery) {
                var recent = recentAttachments.get(player.getUniqueId());
                UUID attachment = recent == null ? null : recent.get(delivery);
                if (attachment != null) {
                    composer(player, true);
                    previewAttachment(player, delivery, attachment);
                }
            }

            @Override public void callAction(Player player, UUID invitation, boolean accept) {
                calls.handleAction(player, invitation, accept);
            }
        });
        attachmentActions = owner.onAction(this::sendAttachment);
        attachmentCloses = owner.onClose(event -> {
            var window = attachments.get(event.player());
            if (ATTACHMENT.equals(event.template()) && window != null && window.scope().session().equals(event.session()))
                closeAttachment(event.player(), window);
        });
        backend.onActivity(messenger::activityChanged);
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        callPanel = new CallPanel(calls, uis, owner, messenger, voiceRoutes(api),
                (viewer, result) -> chat.finish(chat.callHistory(viewer), result, () -> result.accept(null)));
        callHotkeys = new CallHotkeys(api.input(), calls, callPanel);
        hud = new AuroraHud(chat, calls, messenger, uis, owner);
        activity = Bukkit.getScheduler().runTaskTimer(plugin, () -> {
            backend.expireActivity();
            messenger.callChanged();
            callPanel.refresh();
            callHotkeys.refresh();
            hud.tick();
        }, 10L, 10L);
        callHudActivity = Bukkit.getScheduler().runTaskTimer(plugin, hud::tickCalls, 2L, 2L);
    }

    private static String word(Player player, String ru, String en) {
        return player.locale().getLanguage().equals("ru") ? ru : en;
    }

    private List<UiDocument.Option> composerOptions(Player player) {
        var options = new ArrayList<UiDocument.Option>();
        options.add(new UiDocument.Option("prefix", word(player, "По префиксу", "Prefix mode"), chat.loaded(player)));
        String local = chat.config().defaultChannel();
        String global = chat.config().globalChannel();
        backend.conversations(player).stream().filter(entry -> entry.writable() && !entry.direct()
                        && ("channel." + entry.id()).matches("[a-zA-Z0-9_.-]{1,96}"))
                .sorted(java.util.Comparator.comparingInt(entry -> entry.id().equals(local) ? 0 : entry.id().equals(global) ? 1 : 2))
                .limit(79).forEach(entry -> options.add(new UiDocument.Option("channel." + entry.id(),
                        (entry.id().equals(local) ? "[L] " : entry.id().equals(global) ? "[G] " : "# ") + entry.label(), true)));
        backend.directRecipients(player).stream().sorted(java.util.Comparator.comparing(
                        Dev38Messenger.DirectRecipient::name, String.CASE_INSENSITIVE_ORDER))
                .limit(128 - options.size()).forEach(peer -> options.add(new UiDocument.Option("dm." + peer.id(),
                        word(player, "Личка · ", "DM · ") + peer.name(), true)));
        return List.copyOf(options);
    }

    private String composerDestination(Player player) {
        var peer = chat.composerPeer(player);
        if (peer != null) return ChatModel.direct(player.getUniqueId(), peer);
        return chat.preferences(player).mode() == ChatModel.Mode.PREFIX
                ? chat.config().globalChannel() : chat.selected(player).id();
    }

    private boolean canAttachTo(Player player, String destination, boolean voice) {
        return voice ? backend.allowsAttachment(player, destination, "VOICE")
                : backend.allowsAttachment(player, destination, "IMAGE") || backend.allowsAttachment(player, destination, "GIF");
    }

    private void openAttachment(Player player, boolean voice) {
        UUID id = player.getUniqueId();
        String destination = composerDestination(player);
        if (!media.httpAvailable(id) || !canAttachTo(player, destination, voice) || attachments.containsKey(id)) return;
        try {
            String title = voice ? word(player, "Голосовое сообщение", "Voice note") : word(player, "Фото", "Photo");
            String target = backend.conversations(player).stream().filter(entry -> entry.id().equals(destination))
                    .map(entry -> entry.direct() ? "@" + entry.label() : entry.label()).findFirst().orElseGet(() -> {
                        UUID peerId = chat.composerPeer(player);
                        Player peer = peerId == null ? null : Bukkit.getPlayer(peerId);
                        return peer == null ? destination : "@" + peer.getName();
                    });
            UUID session = owner.open(id, attachmentDocument(player, title, target, null,
                    word(player, "Подключаю загрузку…", "Preparing upload…")));
            var window = new AttachmentWindow(new MediaService.UiScope(session, "chat-attachment"), destination, voice);
            attachments.put(id, window);
            media.open(id, window.scope());
            var upload = voice ? media.voice(id, window.scope()) : media.input(id, window.scope(),
                    backend.allowsAttachment(player, destination, "IMAGE"), backend.allowsAttachment(player, destination, "GIF"));
            upload.whenComplete((input, failure) -> chat.main(() -> {
                if (attachments.get(id) != window || !player.isOnline()) return null;
                if (failure != null) {
                    plugin.getLogger().log(Level.FINE, "Could not issue chat attachment upload", failure);
                }
                var lease = failure == null && input != null ? input.orElse(null) : null;
                if (!owner.updateLive(id, session, attachmentDocument(player, title, target, lease,
                        word(player, "Загрузка недоступна", "Upload unavailable")))) {
                    closeAttachment(id, window);
                    owner.close(id, session);
                }
                return null;
            }));
        } catch (IllegalStateException unavailable) {
            var window = attachments.get(id);
            if (window != null) {
                closeAttachment(id, window);
                owner.close(id, window.scope().session());
            }
            player.sendMessage(Component.text(word(player, "Не удалось открыть вложение", "Could not open attachment")));
        }
    }

    private UiDocument attachmentDocument(Player player, String title, String target, AttachmentInput lease, String status) {
        var root = UiNodes.node("upload", UiDocument.Kind.COLUMN).size(240, 122).text(title)
                .tooltip("bridge.window/flat/1").presentation(messenger.presentation(player))
                .add(UiNodes.node("target", UiDocument.Kind.TEXT).size(208, 13).text(target).build());
        if (lease == null) root.add(UiNodes.node("status", UiDocument.Kind.TEXT).size(208, 15).text(status).build());
        else root.add(UiNodes.node("input", UiDocument.Kind.ATTACHMENT_INPUT).size(240, 94)
                .action(SEND_ATTACHMENT).text(title).attachment(lease).build());
        int schema = lease != null && lease.origin().getRawFragment() != null ? MediaView.PINNED_HTTPS_SCHEMA : 37;
        return AuroraTheme.window(ATTACHMENT, schema, root.build());
    }

    private void sendAttachment(Uis.Action event) {
        UUID id = event.player();
        var window = attachments.get(id);
        var player = Bukkit.getPlayer(id);
        if (!ATTACHMENT.equals(event.template()) || !SEND_ATTACHMENT.equals(event.action()) || window == null
                || player == null || !window.scope().session().equals(event.session())
                || !owner.current(id, event.session(), event.revision()) || !canAttachTo(player, window.destination(), window.voice())) return;
        UUID attachment;
        try { attachment = UUID.fromString(event.value()); }
        catch (IllegalArgumentException invalid) { return; }
        backend.submit(player, event.session(), event.sequence(), window.scope().scope(),
                window.destination(), "", null, List.of(attachment)).whenComplete((message, failure) -> chat.main(() -> {
            if (attachments.get(id) != window) return null;
            if (message == null || failure != null)
                player.sendMessage(Component.text(word(player, "Вложение не отправилось", "Attachment was not sent")));
            closeAttachment(id, window);
            owner.close(id, window.scope().session());
            return null;
        }));
    }

    private void closeAttachment(UUID id, AttachmentWindow window) {
        if (attachments.remove(id, window)) media.close(id, window.scope());
    }

    boolean open(Player player) { return messenger.open(player); }
    dev.expertbridge.api.UiPresentation uiPresentation(Player player) { return messenger.presentation(player); }
    boolean openCallPanel(Player player) { return callPanel.open(player); }

    private static java.util.function.Function<UUID, String> voiceRoutes(ExpertBridgeApi api) {
        try {
            if (api.hasMultimedia()) {
                var media = api.multimedia();
                return id -> {
                    var provider = media.capabilities(id).activeAudio();
                    if (provider == null) return "";
                    return switch (provider) {
                        case NATIVE -> "ExpertBridge";
                        case SIMPLE_VOICE_CHAT -> "Simple Voice Chat";
                        case PLASMO_VOICE -> "Plasmo Voice";
                    };
                };
            }
        } catch (LinkageError olderBridge) {
            // The optional 3.0.0 integration still exposes the SVC call controls.
        }
        return id -> "";
    }

    void invalidate() {
        messenger.invalidate();
        for (Player player : Bukkit.getOnlinePlayers()) {
            endComposer(player);
            surface.refresh(player);
            composer(player, true);
        }
    }

    private void composer(Player player, boolean open) {
        if (!open) {
            if (!surface.supportsInline(player)) endComposer(player);
            return;
        }
        surface.composerSession(player).ifPresent(session -> {
            MediaService.UiScope scope = new MediaService.UiScope(session, COMPOSER_SCOPE);
            if (!scope.equals(composers.get(player.getUniqueId()))) {
                endComposer(player);
                media.open(player.getUniqueId(), scope);
                composers.put(player.getUniqueId(), scope);
                var recent = recentAttachments.get(player.getUniqueId());
                if (recent != null) recent.reversed().entrySet().stream().limit(4)
                        .forEach(entry -> previewAttachment(player, entry.getKey(), entry.getValue()));
            }
        });
    }

    private void endComposer(Player player) {
        MediaService.UiScope scope = composers.remove(player.getUniqueId());
        if (scope != null) media.close(player.getUniqueId(), scope);
    }

    @EventHandler public void join(PlayerJoinEvent event) { callHotkeys.join(event.getPlayer()); }

    @EventHandler public void quit(PlayerQuitEvent event) {
        callHotkeys.quit(event.getPlayer());
        endComposer(event.getPlayer());
        UUID id = event.getPlayer().getUniqueId();
        hud.clear(id);
        notifications.remove(id);
        recentAttachments.remove(id);
        var window = attachments.get(id);
        if (window != null) closeAttachment(id, window);
        media.closeAll(id);
        backend.stop(event.getPlayer());
    }

    @EventHandler public void world(PlayerChangedWorldEvent event) {
        endComposer(event.getPlayer());
        hud.clear(event.getPlayer().getUniqueId());
        backend.stop(event.getPlayer());
        surface.refresh(event.getPlayer());
        composer(event.getPlayer(), true);
    }

    @Override public boolean system(Player viewer, UUID delivery, Component rendered) {
        return surface.system(viewer.getUniqueId(), delivery, rendered);
    }

    @Override public boolean item(Player viewer, UUID delivery, Component rendered, String item) {
        return surface.item(viewer, delivery, rendered, item);
    }

    @Override public void delivered(Player viewer, ChatModel.Message message) { hud.add(viewer, message); }

    @Override public boolean messageNotice(Player viewer, ChatModel.Message message, boolean mention) {
        var preferences = chat.preferences(viewer);
        if (preferences.on("donotdisturb", false) || !mention && !preferences.on("directnotices", true)) return false;
        int ttl = switch (preferences.get("noticetime", "5000")) {
            case "3000" -> 3000;
            case "8000" -> 8000;
            default -> 5000;
        };
        String id = mention ? "mentions" : "direct-notice";
        var bursts = notifications.computeIfAbsent(viewer.getUniqueId(), ignored -> new HashMap<>());
        var previous = bursts.get(id);
        long now = System.currentTimeMillis();
        int count = previous == null || previous.expires() < now ? 1 : Math.min(999, previous.count() + 1);
        String title = mention ? word(viewer, "Упоминание", "Mention") : word(viewer, "Личное сообщение", "Direct message");
        if (count > 1) title += " · " + count;
        String body = preferences.on("noticepreview", true) ? message.authorName() + ": " + message.text()
                : word(viewer, "Открой ExpertChat", "Open ExpertChat");
        bursts.put(id, new Burst(now + ttl, count));
        return surface.notification(viewer, id, title, body.replace('\r', ' ').replace('\n', ' '), ttl);
    }

    @Override public void changed(String destination, UUID message) {
        backend.changed(message);
        messenger.delivered(destination, message);
    }

    @Override public void removed(String destination, UUID message, Set<UUID> viewers) {
        viewers.forEach(viewer -> {
            surface.remove(viewer, message);
            hud.removed(viewer, message);
            var recent = recentAttachments.get(viewer);
            if (recent != null) recent.remove(message);
        });
        changed(destination, message);
    }

    @Override public void attachment(Player viewer, UUID message, UUID attachment) {
        var recent = recentAttachments.computeIfAbsent(viewer.getUniqueId(), viewerId -> new LinkedHashMap<>());
        recent.put(message, attachment);
        if (recent.size() > 16) recent.pollFirstEntry();
        if (surface.supportsInline(viewer) && !composers.containsKey(viewer.getUniqueId())) composer(viewer, true);
        previewAttachment(viewer, message, attachment);
    }

    private void previewAttachment(Player viewer, UUID message, UUID attachment) {
        UUID id = viewer.getUniqueId();
        MediaService.UiScope scope = composers.get(id);
        if (scope == null) {
            return;
        }
        media.view(id, scope, attachment, word(viewer, "Вложение", "Attachment"),
                chat.preferences(viewer).on("gifautoplay", false), chat.preferences(viewer).on("showimages", true),
                surface.supportsExpandedComposer(viewer))
                .whenComplete((value, failure) -> chat.main(() -> {
                    if (failure != null) {
                        plugin.getLogger().log(Level.FINE, "ExpertChat native preview unavailable", failure);
                    } else if (viewer.isOnline() && scope.equals(composers.get(id))) {
                        value.ifPresent(ref -> surface.preview(viewer, message, ref));
                    }
                    return null;
                }));
    }

    @Override public void selected(Player player) {
        backend.stop(player);
        surface.refresh(player);
        messenger.channelsChanged();
    }

    @Override public void channelsChanged() {
        messenger.channelsChanged();
    }

    boolean invite(Player target, UUID invitation, String title, String body, String accept, String decline, int ttlMillis) {
        return surface.invite(target, invitation, title, body, accept, decline, ttlMillis);
    }

    void dismiss(Player target, UUID invitation) { surface.dismiss(target, invitation); }

    @Override public void close() {
        activity.cancel();
        callHudActivity.cancel();
        callHotkeys.close();
        hud.close();
        notifications.clear();
        HandlerList.unregisterAll(this);
        composers.forEach(media::close);
        composers.clear();
        List.copyOf(attachments.entrySet()).forEach(entry -> closeAttachment(entry.getKey(), entry.getValue()));
        recentAttachments.clear();
        attachmentActions.close();
        attachmentCloses.close();
        try {
            try { callPanel.close(); }
            finally { messenger.close(); }
        } finally {
            try {
                surface.close();
            } finally {
                owner.close();
            }
        }
    }
}
