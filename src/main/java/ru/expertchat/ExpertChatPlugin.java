package ru.expertchat;

import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.event.server.PluginEnableEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.java.JavaPlugin;
import ru.expertchat.api.ExpertChatApi;
import ru.expertchat.api.ExpertChatApi.Content;
import ru.expertchat.api.ExpertChatApi.Restriction;
import ru.expertchat.bridge.BridgeMenus;
import ru.expertchat.media.MediaAttachment;
import ru.expertchat.media.MediaKind;
import ru.expertchat.media.MediaService;
import ru.expertchat.media.MediaSettings;
import ru.expertchat.media.StickerPacks;
import ru.expertchat.voice.CallHistoryEntry;
import ru.expertchat.voice.CallPolicy;
import ru.expertchat.voice.CallService;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.logging.Level;

public final class ExpertChatPlugin extends JavaPlugin {
    private ChatStorage storage;
    private ChatService chat;
    private ChatCommands commands;
    private CallService calls;
    private MediaService media;
    private BridgeMenus bridge;
    private ExpertBridge38 bridge38;
    private boolean reloading;
    private ru.expertchat.music.MusicDiscs musicDiscs;

    @Override public void onEnable() {
        Path directory = getDataFolder().toPath();
        try {
            for (String file : List.of("config.yml", "channels.yml", "formats.yml", "storage.yml", "media.yml",
                    "lang/ru_RU.yml", "lang/en_US.yml")) {
                copyDefault(directory, file);
            }
            if (!Files.exists(directory.resolve("stickers"))) {
                for (String file : List.of("pack.yml", "sparkle.png", "pulse.gif")) {
                    if (getClassLoader().getResource("stickers/expert/" + file) != null) {
                        copyDefault(directory, "stickers/expert/" + file);
                    }
                }
            }
            ChatConfig config = ChatConfig.load(directory);
            ChatStorage.Setup setup = ChatStorage.Setup.read(directory, ChatConfig.read(directory, "storage.yml"));
            MediaSettings mediaSettings = MediaSettings.from(ChatConfig.read(directory, "media.yml"));
            storage = new ChatStorage(setup, getLogger());
            storage.open().whenComplete((result, error) -> {
                if (error == null) {
                    getLogger().info("Chat storage is ready");
                } else {
                    getLogger().log(Level.SEVERE, "Could not open ExpertChat storage", error);
                }
            });
            chat = new ChatService(this, config, storage);
            getServer().getPluginManager().registerEvents(chat, this);
            getServer().getPluginManager().registerEvents(new ChatCards(), this);
            getServer().getServicesManager().register(ExpertChatApi.class, chat, this, ServicePriority.Normal);
            Bukkit.getOnlinePlayers().forEach(chat::load);
            calls = CallService.install(this, callPolicy());
            chat.groupMembershipChanged(calls::recheck);
            if (getConfig().getBoolean("music-discs.enabled", false)
                    && getServer().getPluginManager().isPluginEnabled("ExpertBridge")) {
                try {
                    musicDiscs = ru.expertchat.music.MusicDiscs.install(this, player -> bridge38 == null
                            ? dev.expertbridge.api.UiPresentation.DEFAULTS : bridge38.uiPresentation(player),
                            player -> chat.loaded(player) && !chat.restricted(player, Restriction.MUSIC_MUTE));
                } catch (LinkageError unavailable) {
                    getLogger().warning("Музыкальным пластинкам нужен Multimedia API ExpertBridge.");
                }
            }
            media = new MediaService(directory, mediaSettings, mediaAccess(), getLogger());
            media.start().whenComplete((result, error) -> {
                if (error != null) {
                    getLogger().log(Level.WARNING, "Could not open ExpertChat media storage", error);
                }
            });
            getServer().getServicesManager().register(MediaService.class, media, this, ServicePriority.Normal);
            commands = new ChatCommands(this, chat, media);
            commands.install();
            bridge = BridgeMenus.create(this, bridgeBackend());
            attachBridge38(getServer().getPluginManager().getPlugin("ExpertBridge"));
            getServer().getPluginManager().registerEvents(new Listener() {
                @EventHandler public void bridgeEnabled(PluginEnableEvent event) {
                    if (event.getPlugin().getName().equals("ExpertBridge")) attachBridge38(event.getPlugin());
                }

                @EventHandler public void bridgeDisabled(PluginDisableEvent event) {
                    if (event.getPlugin().getName().equals("ExpertBridge")) detachBridge38();
                }
            }, this);
            Bukkit.getScheduler().runTaskTimer(this, () -> storage.purge().exceptionally(error -> {
                getLogger().log(Level.WARNING, "Could not apply ExpertChat retention", error);
                return null;
            }), 72000L, 72000L);
        } catch (Exception | LinkageError failure) {
            getLogger().log(Level.SEVERE, "ExpertChat startup failed", failure);
            getServer().getPluginManager().disablePlugin(this);
        }
    }

    private void copyDefault(Path directory, String file) {
        if (!Files.exists(directory.resolve(file))) {
            saveResource(file, false);
        }
    }

    boolean openBridge(Player player) {
        return (bridge38 != null && bridge38.open(player)) || (bridge != null && bridge.open(player));
    }

    private void attachBridge38(Plugin provider) {
        if (bridge38 != null || provider == null || !provider.isEnabled()) {
            return;
        }
        try {
            if (ExpertBridge38.compatible(provider)) {
                bridge38 = ExpertBridge38.attach(this, chat, media, calls);
                if (bridge38 != null) {
                    chat.presentation(bridge38);
                    getLogger().info("ExpertBridge communication UI ready (schema 33)");
                }
            }
        } catch (RuntimeException | LinkageError failure) {
            getLogger().log(Level.WARNING, "ExpertBridge schema 33 unavailable; old chat interfaces remain available", failure);
        }
    }

    private void detachBridge38() {
        if (bridge38 != null) {
            ExpertBridge38 current = bridge38;
            bridge38 = null;
            chat.presentation(ChatPresentation.VANILLA);
            current.close();
        }
    }
    void recheckCalls() { if (calls != null) calls.recheck(); }
    boolean voiceAvailable() { return calls != null && calls.available(); }

    void reload(CommandSender sender) {
        if (reloading) {
            chat.config().tell(sender, "slow");
            return;
        }
        reloading = true;
        Path directory = getDataFolder().toPath();
        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            try {
                ChatConfig config = ChatConfig.load(directory);
                ChatStorage.Setup.read(directory, ChatConfig.read(directory, "storage.yml"));
                MediaSettings.from(ChatConfig.read(directory, "media.yml"));
                chat.main(() -> {
                    try {
                        ChatConfig previous = chat.config();
                        chat.config(config);
                        boolean voiceReloaded = calls.reload();
                        if (!voiceReloaded) {
                            chat.config(previous);
                            chat.config().tell(sender, "reload-error");
                        } else {
                            bridge.invalidate();
                            if (bridge38 != null) bridge38.invalidate();
                            chat.config().tell(sender, "reload");
                            chat.config().tell(sender, "reload-network");
                        }
                    } catch (RuntimeException failure) {
                        getLogger().log(Level.WARNING, "ExpertChat rejected reload", failure);
                        chat.config().tell(sender, "reload-error");
                    } finally {
                        reloading = false;
                    }
                    return null;
                });
            } catch (Exception failure) {
                getLogger().log(Level.WARNING, "ExpertChat rejected reload", failure);
                chat.main(() -> {
                    reloading = false;
                    chat.config().tell(sender, "reload-error");
                    return null;
                });
            }
        });
    }

    private CallPolicy callPolicy() {
        return new CallPolicy() {
            @Override public boolean muted(Player player, boolean includeFullMute) {
                return !chat.loaded(player) || chat.restricted(player, Restriction.CALL_MUTE)
                        || includeFullMute && chat.restricted(player, Restriction.MUTE);
            }

            @Override public boolean proximityMuted(Player player) {
                return !chat.loaded(player) || chat.restricted(player, Restriction.PROXIMITY_MUTE);
            }

            @Override public boolean visible(Player viewer, Player subject) {
                return viewer.canSee(subject) && chat.visible(viewer, subject);
            }

            @Override public boolean groupMember(String group, Player player) {
                return chat.canJoinGroupChat(group, player);
            }

            @Override public java.util.Set<dev.expertbridge.api.Multimedia.VideoInput> allowedVideoInputs(UUID speaker) {
                var player = getServer().getPlayer(speaker);
                if (player == null || !chat.loaded(player)) return java.util.Set.of();
                var allowed = java.util.EnumSet.allOf(dev.expertbridge.api.Multimedia.VideoInput.class);
                allowed.removeIf(input -> chat.restricted(player, switch (input) {
                    case CAMERA -> Restriction.CAMERA_MUTE;
                    case SCREEN -> Restriction.SCREENSHARE_MUTE;
                    case OTHER -> Restriction.PRESENTATION_MUTE;
                }));
                return allowed;
            }

            @Override public java.util.Set<UUID> ignoredPublishers(UUID listener) {
                var player = getServer().getPlayer(listener);
                return player == null ? java.util.Set.of() : chat.preferences(player).ignored();
            }

            @Override public boolean accepts(Player target, Player inviter, boolean group) {
                return chat.loaded(target) && chat.visible(target, inviter) && !chat.ignores(target, inviter.getUniqueId())
                        && !chat.ignores(inviter, target.getUniqueId())
                        && chat.preferences(target).on("calls", true) && (!group || chat.preferences(target).on("groupcalls", true));
            }

            @Override public void record(CallHistoryEntry entry) {
                storage.call(entry).exceptionally(failure -> {
                    getLogger().log(Level.WARNING, "Could not save ExpertChat call history", failure);
                    return null;
                });
            }

            @Override public boolean toast(Player target, UUID invitation, String title, String body,
                                           String accept, String decline, int ttlMillis) {
                return bridge38 != null && bridge38.invite(target, invitation, title, body, accept, decline, ttlMillis);
            }

            @Override public void dismiss(Player target, UUID invitation) {
                if (bridge38 != null) bridge38.dismiss(target, invitation);
            }

            @Override public boolean openPanel(Player viewer) {
                return bridge38 != null && bridge38.openCallPanel(viewer);
            }
        };
    }

    private MediaService.Access mediaAccess() {
        return new MediaService.Access() {
            @Override public CompletionStage<Boolean> mayUpload(UUID player, MediaKind kind) {
                return chat.main(() -> {
                    Player author = Bukkit.getPlayer(player);
                    return author != null && author.hasPermission("expertchat.media.upload") && chat.loaded(author)
                            && chat.allowedKind(author, Content.valueOf(kind.name()), false);
                });
            }

            @Override public CompletionStage<Boolean> mayRead(UUID player, UUID message, MediaAttachment attachment) {
                return chat.canReadAttachment(player, message, attachment.id(), Content.valueOf(attachment.kind().name()));
            }

            @Override public CompletionStage<Boolean> mayReadUi(UUID player, MediaService.UiScope scope, UUID message, MediaAttachment attachment) {
                boolean history = !scope.scope().equals(ExpertBridge38.COMPOSER_SCOPE);
                return chat.canReadAttachment(player, message, attachment.id(), Content.valueOf(attachment.kind().name()), history);
            }

            @Override public CompletionStage<Boolean> mayUseSticker(UUID player, StickerPacks.Pack pack) {
                return chat.main(() -> {
                    Player viewer = Bukkit.getPlayer(player);
                    return mayUseSticker(viewer, pack);
                });
            }

            @Override public CompletionStage<Set<String>> mayUseStickerPacks(UUID player, List<StickerPacks.Pack> packs) {
                return chat.main(() -> {
                    Player viewer = Bukkit.getPlayer(player);
                    if (viewer == null || !chat.loaded(viewer) || !viewer.hasPermission("expertchat.use")) return Set.of();
                    return packs.stream().filter(pack -> mayUseSticker(viewer, pack)).map(StickerPacks.Pack::id)
                            .collect(java.util.stream.Collectors.toUnmodifiableSet());
                });
            }

            private boolean mayUseSticker(Player viewer, StickerPacks.Pack pack) {
                return viewer != null && chat.loaded(viewer) && viewer.hasPermission("expertchat.use")
                        && (pack.permission().isEmpty() || viewer.hasPermission(pack.permission()));
            }
        };
    }

    private BridgeMenus.Backend bridgeBackend() {
        return new BridgeMenus.Backend() {
            @Override public List<String> channels(Player player) {
                return chat.channels(player).stream().filter(channel -> chat.canHistory(player, channel))
                        .map(ExpertChatApi.Channel::id).toList();
            }

            @Override public String selectedChannel(Player player) { return chat.selected(player).id(); }

            @Override public boolean openPreferred(Player player) { return bridge38 != null && bridge38.open(player); }

            @Override public String channelLabel(Player player, String id) {
                ExpertChatApi.Channel channel = chat.channel(id);
                return channel == null ? id : channel.label();
            }

            @Override public CompletableFuture<List<Component>> history(Player player, String channel) {
                return chat.history(player, channel, null, "", false).thenApply(ChatService.Query::lines);
            }

            @Override public void select(Player player, String channel) { chat.select(player, channel); }

            @Override public void settings(Player player) { commands.settings(player); }
        };
    }

    @Override public void onDisable() {
        if (musicDiscs != null) musicDiscs.close();
        if (calls != null) calls.close();
        detachBridge38();
        if (bridge != null) bridge.close();
        if (media != null) media.close();
        getServer().getServicesManager().unregisterAll(this);
        if (storage != null) storage.close();
    }
}
