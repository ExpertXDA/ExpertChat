package ru.expertchat.bridge;

import dev.expertbridge.api.ActionId;
import dev.expertbridge.api.ChatSurface;
import dev.expertbridge.api.ClientNotices;
import dev.expertbridge.api.ClientState;
import dev.expertbridge.api.ExpertBridgeApi;
import dev.expertbridge.api.MediaView;
import dev.expertbridge.api.Subscription;
import dev.expertbridge.api.UiDocument;
import dev.expertbridge.api.UiNodes;
import dev.expertbridge.api.Uis;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.logging.Level;

/** Server-thread presentation for schema 33. The caller owns message delivery and domain policy. */
public final class Dev38ChatSurface implements AutoCloseable {
    static final String NAMESPACE = "expertchatui";
    private static final ActionId TEMPLATE = action("composer");
    private static final ActionId LIFECYCLE = action("composer_lifecycle");
    private static final ActionId TOGGLE = action("composer_toggle");
    private static final ActionId PREFIX = action("composer_prefix");
    private static final ActionId SELECT = action("composer_select");
    private static final ActionId PHOTO = action("composer_photo");
    private static final ActionId VOICE = action("composer_voice");
    private static final ActionId OPEN = action("composer_open");
    private static final ActionId ACCEPT = action("call_accept");
    private static final ActionId DECLINE = action("call_decline");
    private static final int MAX_MEDIA = 16;
    private static final int[] NEGOTIATION_DELAY = {2, 8, 20, 40};
    private static final PlainTextComponentSerializer PLAIN = PlainTextComponentSerializer.plainText();
    private static final LegacyComponentSerializer STYLED =
            LegacyComponentSerializer.builder().hexColors().useUnusualXRepeatedCharacterHexFormat().build();
    private static final ClientNotices.ChatOperation STYLED_SYSTEM = styledOperation();

    private static ClientNotices.ChatOperation styledOperation() {
        try {
            return ClientNotices.ChatOperation.valueOf("STYLED_SYSTEM");
        } catch (IllegalArgumentException unavailable) {
            return null;
        }
    }

    public interface Backend {
        String channelLabel(Player player);

        void toggle(Player player);

        boolean isPrefixMode(Player player);

        void prefixMode(Player player);

        boolean open(Player player);

        default String selected(Player player) { return ""; }
        default List<UiDocument.Option> destinations(Player player) { return List.of(); }
        default void select(Player player, String option) {}
        default boolean canAttach(Player player, boolean voice) { return false; }
        default void attach(Player player, boolean voice) {}

        default void composerActivity(Player player, boolean open) {}
        default void retryMedia(Player player, UUID delivery) {}

        default void callAction(Player player, UUID invitation, boolean accept) {}
    }

    private final JavaPlugin plugin;
    private final ExpertBridgeApi api;
    private final Uis uis;
    private final Uis.Owner owner;
    private final Backend backend;
    private final Map<UUID, View> views = new HashMap<>();
    private final Map<UUID, Object> negotiated = new HashMap<>();
    private final Subscription actions;
    private final Subscription closes;
    private final Subscription sessions;
    private ClientNotices notices;
    private ClientNotices.Owner noticeOwner;
    private Subscription toastActions;
    private boolean closed;

    public Dev38ChatSurface(JavaPlugin plugin, ExpertBridgeApi api, Uis uis, Uis.Owner sharedOwner, Backend backend) {
        this.plugin = plugin;
        this.api = api;
        this.uis = uis;
        this.owner = sharedOwner;
        this.backend = backend;
        actions = owner.onAction(this::action);
        closes = owner.onClose(event -> {
            View view = views.get(event.player());
            if (TEMPLATE.equals(event.template()) && view != null && event.session().equals(view.session)) {
                forget(event.player(), view);
            }
        });
        sessions = api.onSession(event -> {
            UUID id = event.player();
            if (!event.connected() || event.state() != ClientState.ACTIVE) {
                negotiated.remove(id);
                closeView(id);
            } else {
                probe(id);
            }
        });
        registerNotices();
        plugin.getServer().getOnlinePlayers().forEach(player -> {
            if (api.state(player.getUniqueId()) == ClientState.ACTIVE) {
                probe(player.getUniqueId());
            }
        });
    }

    private void registerNotices() {
        try {
            if (api.hasClientNotices()) {
                notices = api.clientNotices();
                noticeOwner = notices.register(NAMESPACE);
                try {
                    toastActions = noticeOwner.onToastAction(this::toastAction);
                } catch (UnsupportedOperationException unavailable) {
                    plugin.getLogger().log(Level.FINE, "ExpertBridge interactive notices unavailable", unavailable);
                }
            }
        } catch (RuntimeException | LinkageError unavailable) {
            plugin.getLogger().log(Level.FINE, "ExpertBridge client notices unavailable", unavailable);
        }
    }

    private void probe(UUID id) {
        Object token = new Object();
        negotiated.put(id, token);
        probe(id, token, 0);
    }

    private void probe(UUID id, Object token, int step) {
        if (closed || negotiated.get(id) != token) {
            return;
        }
        Player player = plugin.getServer().getPlayer(id);
        if (player == null || !player.hasPermission("expertchat.use") || api.state(id) != ClientState.ACTIVE
                || refresh(player) || step == NEGOTIATION_DELAY.length) {
            negotiated.remove(id, token);
            return;
        }
        plugin.getServer().getScheduler().runTaskLater(plugin, () -> probe(id, token, step + 1), NEGOTIATION_DELAY[step]);
    }

    public boolean refresh(Player player) {
        UUID id = player.getUniqueId();
        if (closed || !player.isOnline() || !player.hasPermission("expertchat.use")) {
            closeView(id);
            return false;
        }
        View view = views.get(id);
        if (view == null) {
            view = new View();
        }
        if (!supportsInline(player)) {
            long now = System.currentTimeMillis();
            view.media.values().removeIf(media -> media.content().expiresAtMillis() <= now);
        }
        if (show(player, view)) {
            return true;
        }
        closeView(id);
        return false;
    }

    public boolean system(UUID viewer, UUID deliveryId, Component rendered) {
        String full = PLAIN.serialize(rendered);
        if (full.isBlank() || full.length() > 400) {
            return false;
        }
        String styled = STYLED.serialize(rendered.replaceText(builder -> builder.matchLiteral("§").replacement("§§")));
        if (!styled.equals(full)) {
            if (STYLED_SYSTEM == null || styled.length() > 1800) return false;
            String compact = styled.length() <= 600 ? styled : ellipsize(full, 160).replace("§", "§§");
            return deliver(viewer, new ClientNotices.ChatEntry(STYLED_SYSTEM,
                    deliveryId.toString(), "", compact, styled));
        }
        return deliver(viewer, new ClientNotices.ChatEntry(ClientNotices.ChatOperation.SYSTEM,
                deliveryId.toString(), "", ellipsize(full, 160), full));
    }

    public boolean item(Player player, UUID delivery, Component rendered, String item) {
        View view = views.get(player.getUniqueId());
        if (view == null || !supportsInline(player) || !system(player.getUniqueId(), delivery, rendered)) return false;
        view.items.put(delivery.toString(), item);
        if (view.items.size() > MAX_MEDIA) view.items.pollFirstEntry();
        show(player, view);
        return true;
    }

    public boolean supportsInline(Player player) {
        return uis.capabilities(player.getUniqueId()).filter(peer -> peer.schema() >= ChatSurface.INLINE_SCHEMA).isPresent();
    }

    public boolean remove(UUID viewer, UUID deliveryId) {
        Player player = plugin.getServer().getPlayer(viewer);
        if (player != null) {
            clearPreview(player, deliveryId);
            View view = views.get(viewer);
            if (view != null && view.items.remove(deliveryId.toString()) != null) show(player, view);
        }
        return deliver(viewer, new ClientNotices.ChatEntry(ClientNotices.ChatOperation.REMOVE,
                deliveryId.toString(), "", "", ""));
    }

    public Optional<UUID> composerSession(Player player) {
        View view = views.get(player.getUniqueId());
        return !closed && player.hasPermission("expertchat.use") && view != null && (view.editing || supportsInline(player))
                ? Optional.of(view.session) : Optional.empty();
    }

    public boolean clearPreview(Player player, UUID deliveryId) {
        View view = views.get(player.getUniqueId());
        return view != null && view.media.remove(deliveryId.toString()) != null && refresh(player);
    }

    /** The caller supplies a fresh, audience-checked lease for an already delivered entry. */
    public boolean preview(Player player, UUID deliveryId, MediaView media) {
        if (composerSession(player).isEmpty() || media.content().expiresAtMillis() <= System.currentTimeMillis()) {
            return false;
        }
        View view = views.get(player.getUniqueId());
        String id = deliveryId.toString();
        var previous = new LinkedHashMap<>(view.media);
        view.media.remove(id);
        view.media.put(id, media);
        if (view.media.size() > MAX_MEDIA) {
            view.media.pollFirstEntry();
        }
        if (show(player, view)) {
            return true;
        }
        view.media.clear();
        view.media.putAll(previous);
        return false;
    }

    public boolean invite(Player player, UUID invitation, String title, String body,
                          String acceptLabel, String declineLabel, int ttlMillis) {
        if (ttlMillis < 1000 || ttlMillis > 30000) {
            return false;
        }
        UUID id = player.getUniqueId();
        try {
            return toastActions != null && player.hasPermission("expertchat.call") && supportsNotices(id)
                    && noticeOwner.toast(id, new ClientNotices.Toast(invitation.toString(), ellipsize(title, 80),
                    ellipsize(body, 180), ClientNotices.Signal.INFO, ttlMillis,
                    List.of(new ClientNotices.ToastAction(ACCEPT, acceptLabel), new ClientNotices.ToastAction(DECLINE, declineLabel))));
        } catch (RuntimeException | LinkageError unavailable) {
            plugin.getLogger().log(Level.FINE, "ExpertBridge call toast unavailable", unavailable);
            return false;
        }
    }

    public boolean notification(Player player, String id, String title, String body, int ttlMillis) {
        UUID viewer = player.getUniqueId();
        try {
            return supportsNotices(viewer) && noticeOwner.toast(viewer, new ClientNotices.Toast(id,
                    ellipsize(title, 80), ellipsize(body, 180), ClientNotices.Signal.INFO, ttlMillis, List.of()));
        } catch (RuntimeException | LinkageError unavailable) {
            plugin.getLogger().log(Level.FINE, "ExpertBridge message notification unavailable", unavailable);
            return false;
        }
    }

    public void dismiss(Player player, UUID invitation) {
        try {
            if (supportsNotices(player.getUniqueId())) {
                noticeOwner.dismissToast(player.getUniqueId(), invitation.toString());
            }
        } catch (RuntimeException | LinkageError unavailable) {
            plugin.getLogger().log(Level.FINE, "ExpertBridge toast already unavailable", unavailable);
        }
    }

    private void toastAction(ClientNotices.ToastRequest request) {
        if (closed || !ACCEPT.equals(request.action()) && !DECLINE.equals(request.action())) {
            return;
        }
        UUID invitation;
        try {
            invitation = UUID.fromString(request.id());
        } catch (IllegalArgumentException invalidId) {
            return;
        }
        Player player = plugin.getServer().getPlayer(request.player());
        if (player != null && player.hasPermission("expertchat.call")) {
            backend.callAction(player, invitation, ACCEPT.equals(request.action()));
        }
    }

    private boolean deliver(UUID viewer, ClientNotices.ChatEntry entry) {
        try {
            return supportsNotices(viewer) && noticeOwner.entry(viewer, entry);
        } catch (RuntimeException | LinkageError unavailable) {
            plugin.getLogger().log(Level.FINE, "ExpertBridge chat entry unavailable", unavailable);
            return false;
        }
    }

    private boolean supportsNotices(UUID viewer) {
        return !closed && noticeOwner != null && api.hasClientNotices() && notices.supportsChatEntries(viewer);
    }

    private void action(Uis.Action event) {
        if (!TEMPLATE.equals(event.template())) {
            return;
        }
        View view = views.get(event.player());
        Player player = plugin.getServer().getPlayer(event.player());
        if (view == null || player == null || !event.session().equals(view.session)) {
            return;
        }
        if (!player.hasPermission("expertchat.use")) {
            closeView(event.player());
            return;
        }
        if (LIFECYCLE.equals(event.action())) {
            if (event.value().equals("OPEN")) {
                activity(player, view, true);
            } else if (event.value().equals("CLOSE")) {
                boolean hadMedia = !view.media.isEmpty();
                if (!supportsInline(player)) view.media.clear();
                activity(player, view, false);
                if (hadMedia && !supportsInline(player) && views.get(event.player()) == view) refresh(player);
            } else if (supportsInline(player) && event.value().startsWith("MEDIA:")) {
                try { backend.retryMedia(player, UUID.fromString(event.value().substring(6))); }
                catch (IllegalArgumentException invalid) { }
            }
        } else if (TOGGLE.equals(event.action()) && view.editing) {
            backend.toggle(player);
        } else if (PREFIX.equals(event.action()) && view.editing) {
            backend.prefixMode(player);
        } else if (SELECT.equals(event.action()) && view.editing) {
            backend.select(player, event.value());
        } else if (view.editing && (PHOTO.equals(event.action()) || VOICE.equals(event.action()))) {
            boolean voice = VOICE.equals(event.action());
            if (backend.canAttach(player, voice)) backend.attach(player, voice);
        } else if (OPEN.equals(event.action()) && view.editing && !backend.open(player)) {
            player.sendMessage(Component.text(localize(player, "История доступна через /chat history.",
                    "Use /chat history to open chat history.")));
        }
    }

    private boolean show(Player player, View view) {
        try {
            UUID id = player.getUniqueId();
            UiDocument document = toolbar(player, view.media, view.items);
            if (uis.capabilities(id).filter(peer -> peer.supports(document)).isEmpty()) {
                return false;
            }
            if (view.session == null) {
                view.session = owner.chatComposer(id, document);
                views.put(id, view);
            } else if (!document.equals(view.displayed) && !owner.updateLive(id, view.session, document)) {
                return false;
            }
            view.displayed = document;
            return true;
        } catch (RuntimeException | LinkageError unavailable) {
            plugin.getLogger().log(Level.FINE, "ExpertBridge chat toolbar unavailable", unavailable);
            return false;
        }
    }

    private UiDocument toolbar(Player player, Map<String, MediaView> media, Map<String, String> items) {
        String channel = backend.channelLabel(player);
        String channelLabel = channel == null || channel.isBlank() ? localize(player, "Канал", "Channel") : channel;
        var channelButton = UiNodes.node("channel", UiDocument.Kind.BUTTON).text(ellipsize(channelLabel, 80)).action(TOGGLE).build();
        String prefix = localize(player, "По префиксу", "Prefix mode");
        var prefixButton = UiNodes.node("prefix", UiDocument.Kind.BUTTON)
                .text(backend.isPrefixMode(player) ? "✓ " + prefix : prefix).action(PREFIX).build();
        var openButton = UiNodes.node("open", UiDocument.Kind.BUTTON).text("ExpertChat").action(OPEN).build();
        if (supportsExpandedComposer(player)) {
            boolean icons = uis.capabilities(player.getUniqueId()).filter(peer -> peer.schema() >= 38).isPresent();
            var options = backend.destinations(player);
            String selected = backend.selected(player);
            String selection = options.stream().anyMatch(option -> option.value().equals(selected)) ? selected : "";
            var choice = UiNodes.node("destination", UiDocument.Kind.DROPDOWN).action(SELECT)
                    .text(ellipsize(channelLabel, 80)).choices(options, selection).build();
            var voice = UiNodes.node("voice", UiDocument.Kind.BUTTON).action(VOICE)
                    .text(localize(player, "Записать голосовое", "Record voice note")).tooltip(icons ? "bridge.icon/1:microphone" : "").enabled(backend.canAttach(player, true)).build();
            var photo = UiNodes.node("photo", UiDocument.Kind.BUTTON).action(PHOTO)
                    .text(localize(player, "Фото", "Photo")).tooltip(icons ? "bridge.icon/1:photo" : "").enabled(backend.canAttach(player, false)).build();
            boolean inline = supportsInline(player);
            var toolbar = inline ? new ChatSurface(ChatSurface.Anchor.LEFT, "open", media, items)
                    : new ChatSurface(ChatSurface.Anchor.LEFT, "open", media);
            var root = UiNodes.node("bar", UiDocument.Kind.CHAT_TOOLBAR).action(LIFECYCLE)
                    .tooltip(inline ? ChatSurface.INLINE : ChatSurface.SPLIT_TOOLBAR)
                    .chatToolbar(toolbar)
                    .add(choice, openButton, voice, photo).build();
            int schema = inline ? ChatSurface.INLINE_SCHEMA : media.values().stream().anyMatch(view -> view.origin().getRawFragment() != null)
                    ? MediaView.PINNED_HTTPS_SCHEMA : 37;
            return new UiDocument(TEMPLATE, schema, root, UiDocument.Surface.CHAT_COMPOSER);
        }
        var root = UiNodes.node("bar", UiDocument.Kind.CHAT_TOOLBAR).action(LIFECYCLE)
                .chatToolbar(new ChatSurface(ChatSurface.Anchor.LEFT, "open", media))
                .add(channelButton, prefixButton, openButton).build();
        return new UiDocument(TEMPLATE, 33, root, UiDocument.Surface.CHAT_COMPOSER);
    }

    public boolean supportsExpandedComposer(Player player) {
        return uis.capabilities(player.getUniqueId()).filter(peer -> peer.schema() >= 37
                && peer.components().getOrDefault(UiDocument.Surface.CHAT_COMPOSER, java.util.Set.of())
                .contains(UiDocument.Kind.DROPDOWN)).isPresent();
    }

    private void closeView(UUID player) {
        View view = views.get(player);
        if (view == null) {
            return;
        }
        forget(player, view);
        try {
            owner.close(player, view.session);
        } catch (RuntimeException | LinkageError unavailable) {
            plugin.getLogger().log(Level.FINE, "ExpertBridge chat toolbar already closed", unavailable);
        }
    }

    private void forget(UUID id, View view) {
        views.remove(id, view);
        Player player = plugin.getServer().getPlayer(id);
        if (player != null) {
            activity(player, view, false);
        }
    }

    private void activity(Player player, View view, boolean open) {
        if (view.editing != open) {
            view.editing = open;
            backend.composerActivity(player, open);
        }
    }

    private void release(Subscription subscription) {
        if (subscription != null) {
            try {
                subscription.close();
            } catch (RuntimeException | LinkageError unavailable) {
                plugin.getLogger().log(Level.FINE, "ExpertBridge subscription already unavailable", unavailable);
            }
        }
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        negotiated.clear();
        release(actions);
        release(closes);
        release(sessions);
        release(toastActions);
        List.copyOf(views.keySet()).forEach(this::closeView);
        try {
            if (noticeOwner != null) {
                noticeOwner.close();
            }
        } catch (RuntimeException | LinkageError unavailable) {
            plugin.getLogger().log(Level.FINE, "ExpertBridge notice owner already unavailable", unavailable);
        }
    }

    private static ActionId action(String key) {
        return new ActionId(NAMESPACE + ':' + key);
    }

    private static String localize(Player player, String ru, String en) {
        return player.locale().getLanguage().equals("ru") ? ru : en;
    }

    private static String ellipsize(String value, int max) {
        if (value.length() <= max) {
            return value;
        }
        int end = max - 1;
        if (Character.isHighSurrogate(value.charAt(end - 1))) {
            --end;
        }
        return value.substring(0, end) + "…";
    }

    private static final class View {
        final LinkedHashMap<String, String> items = new LinkedHashMap<>();
        final LinkedHashMap<String, MediaView> media = new LinkedHashMap<>();
        UUID session;
        UiDocument displayed;
        boolean editing;
    }
}
