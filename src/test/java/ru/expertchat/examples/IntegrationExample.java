package ru.expertchat.examples;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import ru.expertchat.api.ChatDeliveryEvent;
import ru.expertchat.api.ExpertChatApi;
import ru.expertchat.api.ExpertChatApi.CardType;
import ru.expertchat.api.ExpertChatApi.Channel;
import ru.expertchat.api.ExpertChatApi.Content;
import ru.expertchat.api.ExpertChatApi.Metadata;
import ru.expertchat.api.ExpertChatApi.Registration;
import ru.expertchat.api.ExpertChatApi.Restriction;
import ru.expertchat.api.ExpertChatApi.Scope;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Predicate;

/** Attach in the owning plugin's onEnable and close in onDisable. */
public final class IntegrationExample implements Listener, AutoCloseable {
    private final JavaPlugin plugin;
    private final ExpertChatApi chat;
    private final List<Registration> registrations;

    public IntegrationExample(JavaPlugin plugin, Predicate<Player> externallyMuted) {
        this.plugin = Objects.requireNonNull(plugin);
        Objects.requireNonNull(externallyMuted);
        chat = Objects.requireNonNull(plugin.getServer().getServicesManager().load(ExpertChatApi.class), "ExpertChat service missing");

        Channel events = new Channel("example-events", "События", "", Scope.CUSTOM, "global",
                0, Map.of(), Set.of(), "", "", "", Set.of(Content.CARD), 2, 0, true);
        registrations = List.of(
                chat.registerChannel(events, author -> author == null ? List.of()
                        : author.getWorld().getPlayers().stream().map(Player::getUniqueId).toList()),
                chat.registerFormatProvider((author, current) -> author.hasPermission("example.events.badge")
                        ? new Metadata(Component.text("[Ивент] ", NamedTextColor.AQUA).append(current.prefix()), current.suffix(), current.group())
                        : current),
                chat.registerRestrictionProvider((author, restriction) -> restriction == Restriction.MUTE && externallyMuted.test(author))
        );
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
    }

    public CompletableFuture<UUID> announce(String text) {
        return chat.sendSystem("global", Component.text(text));
    }

    public CompletableFuture<UUID> showHeldItem(Player author) {
        ItemStack snapshot = author.getInventory().getItemInMainHand().clone();
        return chat.showCard(author, CardType.ITEM, new ItemStack[]{snapshot});
    }

    @EventHandler(ignoreCancelled = true)
    public void onDelivery(ChatDeliveryEvent event) {
        if (event.destination().equals("example-events")) {
            plugin.getLogger().fine("Preparing an event message for " + event.recipients().size() + " players");
        }
    }

    @Override public void close() {
        HandlerList.unregisterAll(this);
        registrations.reversed().forEach(Registration::close);
    }
}
