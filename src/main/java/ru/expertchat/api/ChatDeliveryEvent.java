package ru.expertchat.api;

import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.bukkit.event.Cancellable;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

import java.util.Set;
import java.util.UUID;

/** Fired on the main thread after ExpertChat policy checks. Author is absent for system messages. */
public final class ChatDeliveryEvent extends Event implements Cancellable {
    private static final HandlerList HANDLERS = new HandlerList();
    private final UUID id;
    private final Player author;
    private final String destination;
    private final ExpertChatApi.Content kind;
    private final Component message;
    private final Set<UUID> recipients;
    private boolean cancelled;

    public ChatDeliveryEvent(UUID id, Player author, String destination, ExpertChatApi.Content kind,
                             Component message, Set<UUID> recipients) {
        this.id = id;
        this.author = author;
        this.destination = destination;
        this.kind = kind;
        this.message = message;
        this.recipients = Set.copyOf(recipients);
    }

    public UUID id() { return id; }
    public Player author() { return author; }
    public String destination() { return destination; }
    public ExpertChatApi.Content kind() { return kind; }
    public Component message() { return message; }
    public Set<UUID> recipients() { return recipients; }
    @Override public boolean isCancelled() { return cancelled; }
    @Override public void setCancelled(boolean cancelled) { this.cancelled = cancelled; }
    @Override public HandlerList getHandlers() { return HANDLERS; }
    public static HandlerList getHandlerList() { return HANDLERS; }
}
