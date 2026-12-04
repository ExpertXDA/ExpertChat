package ru.expertchat;

import dev.expertbridge.api.ExpertBridgeApi;
import dev.expertbridge.api.Uis;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;
import ru.expertchat.bridge.Dev38ChatSurface;
import ru.expertchat.bridge.Dev38Media;
import ru.expertchat.bridge.Dev38Messenger;
import ru.expertchat.bridge.CallPanel;
import ru.expertchat.media.MediaService;
import ru.expertchat.voice.CallService;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Level;

/** Link to the optional SDK from this class only. ExpertChat stays operational without its provider. */
final class ExpertBridge38 implements ChatPresentation, Listener, AutoCloseable {
    static final String COMPOSER_SCOPE = "composer";
    private final ExpertChatPlugin plugin;
    private final ChatService chat;
    private final Uis.Owner owner;
    private final ChatBridgeBackend backend;
    private final Dev38Messenger messenger;
    private final CallPanel callPanel;
    private final Dev38ChatSurface surface;
    private final Dev38Media media;
    private final Map<UUID, MediaService.UiScope> composers = new HashMap<>();
    private final BukkitTask activity;

    static boolean compatible(Plugin candidate) {
        if (candidate == null || !candidate.isEnabled()) return false;
        String version = candidate.getPluginMeta().getVersion();
        if (version.equals("3.0.0") || version.equals("4.0.0")
                || version.matches("4\\.0\\.0-dev\\.[0-9]{1,4}")) return true;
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
        this.media = new Dev38Media(mediaService);
        this.messenger = new Dev38Messenger(plugin, uis, owner, backend, media);
        this.surface = new Dev38ChatSurface(plugin, api, uis, owner, new Dev38ChatSurface.Backend() {
            @Override public String channelLabel(Player player) {
                return chat.selected(player).label();
            }

            @Override public void toggle(Player player) {
                var available = chat.channels(player).stream().filter(channel -> chat.bridgeRoute(player, channel.id()) != null)
                        .map(ru.expertchat.api.ExpertChatApi.Channel::id).toList();
                if (!available.isEmpty()) {
                    int current = available.indexOf(chat.selected(player).id());
                    chat.select(player, available.get((current + 1) % available.size()));
                }
            }

            @Override public boolean open(Player player) { return messenger.open(player); }

            @Override public void composerActivity(Player player, boolean open) { composer(player, open); }

            @Override public void callAction(Player player, UUID invitation, boolean accept) {
                calls.handleAction(player, invitation, accept);
            }
        });
        backend.onActivity(messenger::activityChanged);
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        callPanel = new CallPanel(calls, uis, owner, messenger, voiceRoutes(api));
        activity = Bukkit.getScheduler().runTaskTimer(plugin, () -> {
            backend.expireActivity();
            callPanel.refresh();
        }, 10L, 10L);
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
            endComposer(player);
            return;
        }
        surface.composerSession(player).ifPresent(session -> {
            MediaService.UiScope scope = new MediaService.UiScope(session, COMPOSER_SCOPE);
            if (!scope.equals(composers.get(player.getUniqueId()))) {
                endComposer(player);
                media.open(player.getUniqueId(), scope);
                composers.put(player.getUniqueId(), scope);
            }
        });
    }

    private void endComposer(Player player) {
        MediaService.UiScope scope = composers.remove(player.getUniqueId());
        if (scope != null) media.close(player.getUniqueId(), scope);
    }

    @EventHandler public void quit(PlayerQuitEvent event) {
        endComposer(event.getPlayer());
        media.closeAll(event.getPlayer().getUniqueId());
        backend.stop(event.getPlayer());
    }

    @EventHandler public void world(PlayerChangedWorldEvent event) {
        endComposer(event.getPlayer());
        backend.stop(event.getPlayer());
        surface.refresh(event.getPlayer());
        composer(event.getPlayer(), true);
    }

    @Override public boolean system(Player viewer, UUID delivery, Component rendered) {
        return surface.system(viewer.getUniqueId(), delivery, rendered);
    }

    @Override public void signed(Player viewer, UUID delivery, byte[] signature, Component annotation) {
        surface.decorate(viewer.getUniqueId(), delivery, signature, annotation);
    }

    @Override public void changed(String destination, UUID message) {
        backend.changed(message);
        messenger.delivered(destination, message);
    }

    @Override public void removed(String destination, UUID message, Set<UUID> viewers) {
        viewers.forEach(viewer -> surface.remove(viewer, message));
        changed(destination, message);
    }

    @Override public void attachment(Player viewer, UUID message, UUID attachment) {
        UUID id = viewer.getUniqueId();
        MediaService.UiScope scope = composers.get(id);
        if (scope == null || !chat.preferences(viewer).on("showimages", true)) {
            return;
        }
        media.view(id, scope, attachment, "Вложение", chat.preferences(viewer).on("gifautoplay", false))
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
    }

    boolean invite(Player target, UUID invitation, String title, String body, String accept, String decline, int ttlMillis) {
        return surface.invite(target, invitation, title, body, accept, decline, ttlMillis);
    }

    void dismiss(Player target, UUID invitation) { surface.dismiss(target, invitation); }

    @Override public void close() {
        activity.cancel();
        HandlerList.unregisterAll(this);
        composers.forEach(media::close);
        composers.clear();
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
