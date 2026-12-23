package ru.expertchat;

import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;

import java.util.UUID;

/** Optional per-viewer presentation for Bridge clients. */
interface ChatPresentation {
    ChatPresentation VANILLA = new ChatPresentation() {};

    default boolean system(Player viewer, UUID delivery, Component rendered) { return false; }
    default void changed(String destination, UUID message) {}
    default void removed(String destination, UUID message, java.util.Set<UUID> viewers) { changed(destination, message); }
    default void attachment(Player viewer, UUID message, UUID attachment) {}
    default boolean item(Player viewer, UUID delivery, Component rendered, String item) { return false; }
    default void delivered(Player viewer, ChatModel.Message message) {}
    default boolean messageNotice(Player viewer, ChatModel.Message message, boolean mention) { return false; }
    default void selected(Player player) {}
    default void channelsChanged() {}
}
