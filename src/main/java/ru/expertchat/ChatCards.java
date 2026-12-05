package ru.expertchat;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.Damageable;
import ru.expertchat.ChatModel.Card;
import ru.expertchat.api.ExpertChatApi.CardType;

import java.time.Duration;
import java.util.Arrays;
import java.util.Locale;
import java.util.UUID;

final class ChatCards implements Listener {
    record Preview(Card card, Component component) {}

    static Preview capture(ChatConfig config, Player author, CardType type, ItemStack[] contents, UUID message) {
        boolean details = author.hasPermission("expertchat.card.details");
        int maxSize = switch (type) { case ITEM -> 1; case INVENTORY -> 41; case ENDER -> 27; };
        ItemStack[] copy = Arrays.stream(contents).limit(maxSize).map(item -> safe(item, details)).toArray(ItemStack[]::new);
        if (type == CardType.ITEM && (copy.length == 0 || copy[0] == null)) {
            return null;
        }
        UUID id = UUID.randomUUID();
        long expires = System.currentTimeMillis() + Duration.ofMinutes(config.settings().getInt("cards.ttl-minutes")).toMillis();
        Card card = new Card(id, message, type.name(), ItemStack.serializeItemsAsBytes(copy), expires);
        Component label = config.text("card-" + type.name().toLowerCase(Locale.ROOT), type == CardType.ITEM ? String.valueOf(copy[0].getAmount()) : "");
        if (type == CardType.ITEM) {
            label = label.hoverEvent(copy[0].asHoverEvent());
        }
        return new Preview(card, label.clickEvent(ClickEvent.runCommand("/expertchat card " + id)));
    }

    static String inlineItem(Card card) {
        if (card == null || !CardType.ITEM.name().equals(card.type())) return "";
        ItemStack[] contents = ItemStack.deserializeItemsFromBytes(card.items());
        if (contents.length != 1 || contents[0] == null || contents[0].isEmpty()) return "";
        ItemStack stack = contents[0];
        var item = new com.google.gson.JsonObject();
        item.addProperty("id", stack.getType().getKey().asString());
        item.addProperty("count", Math.min(stack.getAmount(), stack.getMaxStackSize()));
        return item.toString();
    }

    private static ItemStack safe(ItemStack source, boolean details) {
        if (source == null || source.isEmpty()) {
            return null;
        }
        ItemStack copy = ItemStack.of(source.getType(), source.getAmount());
        var sourceMeta = source.getItemMeta();
        if (sourceMeta == null) {
            return copy;
        }
        copy.editMeta(meta -> {
            if (sourceMeta.hasCustomName()) {
                meta.customName(plain(sourceMeta.customName()));
            }
            if (sourceMeta.hasLore()) {
                meta.lore(sourceMeta.lore().stream().limit(20).map(ChatCards::plain).toList());
            }
            sourceMeta.getEnchants().forEach((enchantment, level) -> meta.addEnchant(enchantment, level, true));
            if (details && meta instanceof Damageable damage && sourceMeta instanceof Damageable original) {
                damage.setDamage(original.getDamage());
            }
        });
        return copy;
    }

    private static Component plain(Component component) {
        String text = PlainTextComponentSerializer.plainText().serialize(component);
        int end = text.offsetByCodePoints(0, Math.min(256, text.codePointCount(0, text.length())));
        return Component.text(text.substring(0, end));
    }

    static void open(Player viewer, Card card) {
        CardType type = CardType.valueOf(card.type());
        int size = switch (type) { case ITEM -> 9; case INVENTORY -> 45; case ENDER -> 27; };
        SnapshotHolder holder = new SnapshotHolder();
        Inventory inventory = Bukkit.createInventory(holder, size, Component.text(switch (type) {
            case ITEM -> "ExpertChat · Item";
            case INVENTORY -> "ExpertChat · Inventory";
            case ENDER -> "ExpertChat · Ender chest";
        }));
        holder.inventory = inventory;
        ItemStack[] items = ItemStack.deserializeItemsFromBytes(card.items());
        inventory.setContents(Arrays.copyOf(items, size));
        viewer.openInventory(inventory);
    }

    @EventHandler public void click(InventoryClickEvent event) {
        if (event.getView().getTopInventory().getHolder(false) instanceof SnapshotHolder) {
            event.setCancelled(true);
        }
    }

    @EventHandler public void drag(InventoryDragEvent event) {
        if (event.getView().getTopInventory().getHolder(false) instanceof SnapshotHolder) {
            event.setCancelled(true);
        }
    }

    private static final class SnapshotHolder implements InventoryHolder {
        private Inventory inventory;
        @Override public Inventory getInventory() { return inventory; }
    }
}
