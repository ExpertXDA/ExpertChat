package ru.expertchat.api;

import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.util.Collection;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** The registered Bukkit service. Unless marked otherwise, call from the server thread. */
public interface ExpertChatApi {
    enum Scope { SERVER, WORLD, RADIUS, PERMISSION, CUSTOM }
    enum Content { TEXT, IMAGE, GIF, VOICE, STICKER, CARD, FILE }
    enum Restriction {
        MUTE, IMAGE_MUTE, GIF_MUTE, VOICE_MUTE, STICKER_MUTE, MEDIA_MUTE, DM_MUTE, CALL_MUTE, CARD_MUTE,
        PROXIMITY_MUTE, MUSIC_MUTE, CAMERA_MUTE, SCREENSHARE_MUTE, PRESENTATION_MUTE
    }
    enum CardType { ITEM, INVENTORY, ENDER }

    record Channel(String id, String label, String symbol, Scope scope, String format,
                   double radius, java.util.Map<String, Double> worldRadius, Set<String> worlds,
                   String sendPermission, String readPermission, String historyPermission,
                   Set<Content> attachments, int cooldownSeconds, int slowmodeSeconds, boolean notifications) {
        public Channel {
            worlds = Set.copyOf(worlds);
            worldRadius = java.util.Map.copyOf(worldRadius);
            attachments = Set.copyOf(attachments);
        }
    }

    record Metadata(Component prefix, Component suffix, String group) {}

    @FunctionalInterface interface RecipientProvider {
        Collection<UUID> resolve(Player author);
    }

    @FunctionalInterface interface FormatProvider {
        Metadata provide(Player author, Metadata current);
    }

    @FunctionalInterface interface RestrictionProvider {
        boolean blocked(Player author, Restriction restriction);
    }

    @FunctionalInterface interface VisibilityProvider {
        boolean visible(Player observer, Player target);
    }

    /** Closing a registration removes its contribution. */
    interface Registration extends AutoCloseable {
        @Override void close();
    }

    Registration registerChannel(Channel channel, RecipientProvider provider);
    Registration registerFormatProvider(FormatProvider provider);
    Registration registerRestrictionProvider(RestrictionProvider provider);
    Registration registerVisibilityProvider(VisibilityProvider provider);
    Collection<Channel> channels(Player viewer);
    boolean canSend(Player author, String channel, Content content);
    boolean notify(Player viewer, Component content);
    CompletableFuture<UUID> sendSystem(String channel, Component content);
    CompletableFuture<UUID> showCard(Player author, CardType type, ItemStack[] snapshot);
}
