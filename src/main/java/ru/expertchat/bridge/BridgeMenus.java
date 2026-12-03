package ru.expertchat.bridge;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.event.server.PluginEnableEvent;
import org.bukkit.plugin.IllegalPluginAccessException;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;

/** Optional Bridge window for channel navigation and recent text history. */
public final class BridgeMenus implements AutoCloseable, Listener {
    private static final int OPTIONS_PER_PAGE = 32;
    private static final int HISTORY_LIMIT = 24;
    private static final int WIDTH = 272;

    /** All methods run on the server thread. History must apply the caller's current access policy. */
    public interface Backend {
        List<String> channels(Player player);

        default String channelLabel(Player player, String channel) {
            return channel;
        }

        String selectedChannel(Player player);

        default boolean openPreferred(Player player) { return false; }

        CompletableFuture<List<Component>> history(Player player, String channel);

        void select(Player player, String channel);

        void settings(Player player);
    }

    private final JavaPlugin plugin;
    private final Backend backend;
    private final Map<UUID, View> views = new HashMap<>();
    private final List<AutoCloseable> subscriptions = new ArrayList<>();
    private Plugin provider;
    private BridgeUi bridge;
    private Object owner;
    private AutoCloseable openBinding;

    private BridgeMenus(JavaPlugin plugin, Backend backend) {
        this.plugin = plugin;
        this.backend = backend;
    }

    public static BridgeMenus create(JavaPlugin plugin, Backend backend) {
        var menus = new BridgeMenus(plugin, backend);
        Bukkit.getPluginManager().registerEvents(menus, plugin);
        menus.attach(Bukkit.getPluginManager().getPlugin("ExpertBridge"));
        return menus;
    }

    public boolean open(Player player) {
        if (bridge == null || !player.hasPermission("expertchat.use")) {
            return false;
        }
        UUID id = player.getUniqueId();
        if (views.containsKey(id)) {
            return true;
        }
        var channels = allowedChannels(player);
        String selected = backend.selectedChannel(player);
        String channel = channels.contains(selected) ? selected : channels.stream().findFirst().orElse("");
        var view = new View(channel, Math.max(0, channels.indexOf(channel)) / OPTIONS_PER_PAGE);
        try {
            var peer = bridge.capabilities(id);
            if (peer.isEmpty()) {
                return false;
            }
            Object document = document(player, view, channels);
            if (!bridge.supports(peer.get(), document)) {
                return false;
            }
            view.session = bridge.open(owner, id, document);
            views.put(id, view);
            return true;
        } catch (IllegalStateException unavailable) {
            // Another consumer can own the only remote screen, or the peer can lose readiness here.
            return false;
        } catch (ReflectiveOperationException | IllegalArgumentException | LinkageError incompatible) {
            plugin.getLogger().log(Level.FINE, "ExpertBridge rejected the history window", incompatible);
            return false;
        }
    }

    /** Flushes open views after access policy is reloaded. */
    public void invalidate() {
        for (UUID player : List.copyOf(views.keySet())) {
            closeView(player);
        }
    }

    @EventHandler
    public void onBridgeEnabled(PluginEnableEvent event) {
        attach(event.getPlugin());
    }

    @EventHandler
    public void onBridgeDisabled(PluginDisableEvent event) {
        if (event.getPlugin() == provider) {
            detach();
        }
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        grantBinding(event.getPlayer());
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        closeView(event.getPlayer().getUniqueId());
    }

    @EventHandler
    public void onWorldChange(PlayerChangedWorldEvent event) {
        closeView(event.getPlayer().getUniqueId());
    }

    @Override
    public void close() {
        HandlerList.unregisterAll(this);
        detach();
    }

    private void attach(Plugin candidate) {
        if (bridge != null || candidate == null || !candidate.isEnabled() || !candidate.getName().equals("ExpertBridge")) {
            return;
        }
        try {
            provider = candidate;
            bridge = new BridgeUi(candidate);
            owner = bridge.register();
            subscriptions.add(bridge.listen(owner, "onAction", this::onAction));
            subscriptions.add(bridge.listen(owner, "onReady", this::onReady));
            subscriptions.add(bridge.listen(owner, "onClose", event -> {
                UUID player = bridge.player(event, "close");
                View view = views.get(player);
                if (view != null && view.session.equals(bridge.session(event, "close"))) {
                    views.remove(player);
                }
            }));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            detach();
            plugin.getLogger().log(Level.WARNING, "ExpertBridge UI unavailable; using Minecraft chat commands.", unavailable);
            return;
        }
        try {
            openBinding = bridge.bindOpen(id -> {
                Player player = Bukkit.getPlayer(id);
                if (player != null && player.hasPermission("expertchat.use") && !backend.openPreferred(player) && !open(player)) {
                    player.sendMessage(localize(player, "Команда /chat history открывает историю в обычном чате.",
                            "Use /chat history to read history in Minecraft chat."));
                }
            });
            Bukkit.getOnlinePlayers().forEach(this::grantBinding);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            release(openBinding);
            openBinding = null;
            plugin.getLogger().log(Level.FINE, "ExpertBridge keyboard binding unavailable", unavailable);
        }
    }

    private void grantBinding(Player player) {
        if (openBinding != null) {
            bridge.grant(openBinding, player.getUniqueId(), player.hasPermission("expertchat.use"));
        }
    }

    private void detach() {
        release(openBinding);
        openBinding = null;
        subscriptions.forEach(this::release);
        subscriptions.clear();
        if (owner instanceof AutoCloseable registration) {
            release(registration);
        }
        views.clear();
        owner = null;
        bridge = null;
        provider = null;
    }

    private void release(AutoCloseable handle) {
        if (handle != null) {
            try {
                BridgeUi.dispose(handle);
            } catch (RuntimeException | LinkageError unavailable) {
                plugin.getLogger().log(Level.FINE, "ExpertBridge registration already unavailable", unavailable);
            }
        }
    }

    private void onReady(Object event) {
        UUID id = bridge.player(event, "ready");
        View view = views.get(id);
        Player player = Bukkit.getPlayer(id);
        if (view != null && player != null && !view.started && view.session.equals(bridge.session(event, "ready"))) {
            view.started = true;
            fetch(player, view);
        }
    }

    private void onAction(Object event) {
        UUID id = bridge.player(event, "action");
        View view = views.get(id);
        Player player = Bukkit.getPlayer(id);
        if (view == null || player == null || !view.session.equals(bridge.session(event, "action"))) {
            return;
        }
        if (!player.hasPermission("expertchat.use")) {
            closeView(id);
            return;
        }
        var channels = allowedChannels(player);
        if (!view.channel.isEmpty() && !channels.contains(view.channel)) {
            closeView(id);
            return;
        }
        switch (bridge.actionKey(event)) {
            case "channel" -> {
                String channel = bridge.actionValue(event);
                if (!channel.equals(view.channel) && visibleOptions(view, channels).contains(channel)) {
                    backend.select(player, channel);
                    view.channel = channel;
                    view.lines = List.of();
                    view.loaded = false;
                    view.failed = false;
                    view.generation++;
                    if (show(player, view, channels)) {
                        fetch(player, view);
                    }
                }
            }
            case "refresh" -> fetch(player, view);
            case "previous" -> {
                view.page = Math.max(0, view.page - 1);
                show(player, view, channels);
            }
            case "next" -> {
                view.page = Math.min(lastPage(channels), view.page + 1);
                show(player, view, channels);
            }
            case "settings" -> {
                closeView(id);
                backend.settings(player);
            }
            default -> { }
        }
    }

    private void fetch(Player player, View view) {
        if (view.fetching || view.channel.isEmpty()) {
            return;
        }
        if (!player.hasPermission("expertchat.use") || !allowedChannels(player).contains(view.channel)) {
            closeView(player.getUniqueId());
            return;
        }
        view.fetching = true;
        UUID id = player.getUniqueId();
        long generation = view.generation;
        CompletableFuture<List<Component>> request;
        try {
            request = backend.history(player, view.channel);
        } catch (RuntimeException failure) {
            request = CompletableFuture.failedFuture(failure);
        }
        request.copy().orTimeout(5, TimeUnit.SECONDS)
                .whenComplete((rows, failure) -> submitOnServer(() -> finish(id, view, generation, rows, failure)));
    }

    private void finish(UUID id, View view, long generation, List<Component> rows, Throwable failure) {
        Player player = Bukkit.getPlayer(id);
        if (views.get(id) != view || player == null) {
            return;
        }
        view.fetching = false;
        if (view.generation != generation) {
            fetch(player, view);
            return;
        }
        var channels = allowedChannels(player);
        if (!player.hasPermission("expertchat.use") || !channels.contains(view.channel)) {
            closeView(id);
            return;
        }
        view.failed = failure != null;
        view.loaded = true;
        if (rows != null) {
            int first = Math.max(0, rows.size() - HISTORY_LIMIT);
            List<Component> newestFirst = new ArrayList<>(rows.subList(first, rows.size()));
            Collections.reverse(newestFirst);
            view.lines = newestFirst.stream()
                    .map(PlainTextComponentSerializer.plainText()::serialize).toList();
        }
        show(player, view, channels);
    }

    private void submitOnServer(Runnable task) {
        try {
            Bukkit.getScheduler().runTask(plugin, task);
        } catch (IllegalPluginAccessException disabled) {
            // A history query can finish while the plugin is being disabled.
        }
    }

    private boolean show(Player player, View view, List<String> channels) {
        UUID id = player.getUniqueId();
        try {
            if (bridge.update(owner, id, view.session, document(player, view, channels))) {
                return true;
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            plugin.getLogger().log(Level.FINE, "ExpertBridge history refresh was rejected", unavailable);
        }
        closeView(id);
        player.sendMessage(localize(player, "Окно истории недоступно. Используй /chat history.",
                "The history window is unavailable. Use /chat history."));
        return false;
    }

    private void closeView(UUID id) {
        View view = views.remove(id);
        if (view != null) {
            bridge.close(owner, id, view.session);
        }
    }

    private List<String> allowedChannels(Player player) {
        return backend.channels(player).stream().filter(channel -> channel.matches("[a-zA-Z0-9_.-]{1,96}"))
                .distinct().toList();
    }

    private static List<String> visibleOptions(View view, List<String> channels) {
        int first = Math.min(view.page, lastPage(channels)) * OPTIONS_PER_PAGE;
        return channels.subList(first, Math.min(first + OPTIONS_PER_PAGE, channels.size()));
    }

    private static int lastPage(List<String> channels) {
        return Math.max(0, channels.size() - 1) / OPTIONS_PER_PAGE;
    }

    private Object document(Player player, View view, List<String> channels) throws ReflectiveOperationException {
        List<Object> controls = new ArrayList<>();
        if (!channels.isEmpty()) {
            view.page = Math.min(view.page, lastPage(channels));
            var displayed = visibleOptions(view, channels);
            List<Object> options = new ArrayList<>();
            for (String id : displayed) {
                options.add(bridge.option(id, channelLabel(player, id)));
            }
            boolean containsSelection = displayed.contains(view.channel);
            String caption = localize(player, "Канал", "Channel");
            if (!containsSelection && !view.channel.isEmpty()) {
                caption += " · " + channelLabel(player, view.channel);
            }
            controls.add(bridge.node("channel", "DROPDOWN", WIDTH, 20, caption,
                    "channel", List.of(), options, containsSelection ? view.channel : ""));
            if (channels.size() > OPTIONS_PER_PAGE) {
                List<Object> pages = new ArrayList<>();
                if (view.page > 0) {
                    pages.add(button("previous", 80, localize(player, "← Каналы", "← Channels")));
                }
                if (view.page < lastPage(channels)) {
                    pages.add(button("next", 80, localize(player, "Каналы →", "Channels →")));
                }
                controls.add(bridge.node("channel-pages", "ROW", WIDTH, 20, "", null, pages, null, ""));
            }
        }
        List<Object> history = new ArrayList<>();
        for (int i = 0; i < view.lines.size(); i++) {
            history.add(text("message-" + i, 18, preview(view.lines.get(i))));
        }
        if (history.isEmpty() || view.failed) {
            history.add(text("status", 18, status(player, view)));
        }
        Object historyContent = bridge.node("history-content", "COLUMN", WIDTH, 150, "", null, history, null, "");
        controls.add(bridge.node("history-scroll-" + view.generation, "SCROLL", WIDTH, 150, "", null,
                List.of(historyContent), null, ""));
        List<Object> buttons = new ArrayList<>();
        if (!view.channel.isEmpty()) {
            buttons.add(button("refresh", 108, localize(player, "Обновить", "Refresh")));
        }
        buttons.add(button("settings", 108, localize(player, "Настройки", "Settings")));
        controls.add(bridge.node("controls", "ROW", WIDTH, 20, "", null, buttons, null, ""));
        Object root = bridge.node("root", "COLUMN", WIDTH, 214, localize(player, "История чата", "Chat history"),
                null, controls, null, "");
        return bridge.document(root);
    }

    private Object text(String key, int height, String value) throws ReflectiveOperationException {
        return bridge.node(key, "TEXT", WIDTH - 12, height, value, null, List.of(), null, "");
    }

    private Object button(String key, int width, String label) throws ReflectiveOperationException {
        return bridge.node(key, "BUTTON", width, 20, label, key, List.of(), null, "");
    }

    private static String preview(String line) {
        int limit = 800;
        if (line.length() <= limit) {
            return line;
        }
        int end = Character.isHighSurrogate(line.charAt(limit - 1)) ? limit - 1 : limit;
        return line.substring(0, end) + "…";
    }

    private String channelLabel(Player player, String id) {
        if (id.isEmpty()) {
            return localize(player, "Канал", "Channel");
        }
        String label = backend.channelLabel(player, id);
        return label != null && !label.isBlank() && label.length() <= 256 ? label : id;
    }

    private static String status(Player player, View view) {
        if (view.failed) {
            return localize(player, "Историю загрузить не удалось.", "Could not load history.");
        }
        if (view.channel.isEmpty()) {
            return localize(player, "Нет доступных каналов.", "No available channels.");
        }
        return view.loaded ? localize(player, "Сообщений пока нет.", "No messages yet.")
                : localize(player, "Загрузка истории…", "Loading history…");
    }

    private static String localize(Player player, String ru, String en) {
        return player.locale().getLanguage().equals("ru") ? ru : en;
    }

    private static final class View {
        UUID session;
        String channel;
        int page;
        long generation;
        boolean started;
        boolean fetching;
        boolean loaded;
        boolean failed;
        List<String> lines = List.of();

        View(String channel, int page) {
            this.channel = channel;
            this.page = page;
        }
    }
}
