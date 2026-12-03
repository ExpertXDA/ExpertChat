package ru.expertchat;

import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;

import java.util.UUID;

/** Optional per-viewer presentation. Native signed chat always remains in Paper's pipeline. */
interface ChatPresentation {
    ChatPresentation VANILLA = new ChatPresentation() {};

    default boolean system(Player viewer, UUID delivery, Component rendered) { return false; }
    default void signed(Player viewer, UUID delivery, byte[] signature, Component annotation) {}
    default void changed(String destination, UUID message) {}
    default void removed(String destination, UUID message, java.util.Set<UUID> viewers) { changed(destination, message); }
    default void attachment(Player viewer, UUID message, UUID attachment) {}
    default void selected(Player player) {}
}
