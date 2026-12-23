package ru.expertchat;

import dev.expertbridge.api.ActionDefinition;
import dev.expertbridge.api.ActionHandle;
import dev.expertbridge.api.ActionId;
import dev.expertbridge.api.BridgeInput;
import dev.expertbridge.api.EventType;
import dev.expertbridge.api.Scope;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import ru.expertchat.bridge.CallPanel;
import ru.expertchat.bridge.Dev38Messenger;
import ru.expertchat.voice.CallService;

final class CallHotkeys implements AutoCloseable {
    private final CallService calls;
    private final ActionHandle open;
    private final ActionHandle microphone;
    private final ActionHandle listening;
    private final Set<UUID> granted = new HashSet<>();

    CallHotkeys(BridgeInput input, CallService calls, CallPanel panel) {
        this.calls = calls;
        open = action(input, "panel", 299, "Open call panel", "Открыть панель звонков", panel::open);
        microphone = action(input, "microphone", 297, "Toggle call microphone", "Переключить микрофон звонка",
                player -> calls.microphone(player, null));
        listening = action(input, "listening", 298, "Toggle incoming call audio", "Переключить входящий звук звонка",
                player -> calls.listening(player, !calls.listeningEnabled(player)));
        Bukkit.getOnlinePlayers().forEach(this::join);
    }

    private ActionHandle action(BridgeInput input, String key, int defaultKey, String label, String russian,
                                Consumer<Player> activate) {
        var id = new ActionId(Dev38Messenger.NAMESPACE + ":call-key/" + key);
        var definition = new ActionDefinition(id, "ExpertChat", label, label, Set.of(EventType.PRESS),
                List.of(defaultKey), Scope.BACKEND).localized("ru_ru", "ExpertChat", russian, russian);
        var handle = input.action(definition);
        handle.onInput(event -> {
            if (event.synthetic() || event.type() != EventType.PRESS) return;
            Player player = Bukkit.getPlayer(event.player());
            if (player != null && allowed(player) && (key.equals("panel") || granted.contains(event.player()))) activate.accept(player);
        });
        return handle;
    }

    void join(Player player) {
        if (allowed(player)) open.grant(player.getUniqueId());
    }

    void quit(Player player) {
        UUID id = player.getUniqueId();
        if (granted.remove(id)) revokeCall(id);
        open.revoke(id);
    }

    void refresh() {
        Set<UUID> connected = calls.connectedViewers();
        granted.removeIf(id -> {
            var player = Bukkit.getPlayer(id);
            if (connected.contains(id) && player != null && allowed(player)) return false;
            revokeCall(id);
            return true;
        });
        for (UUID id : connected) {
            var player = Bukkit.getPlayer(id);
            if (player == null || !allowed(player) || !granted.add(id)) continue;
            microphone.grant(id);
            listening.grant(id);
        }
    }

    private static boolean allowed(Player player) { return player.hasPermission("expertchat.call"); }

    private void revokeCall(UUID id) {
        microphone.revoke(id);
        listening.revoke(id);
    }

    @Override public void close() {
        listening.close();
        microphone.close();
        open.close();
        granted.clear();
    }
}
