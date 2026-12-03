package ru.expertchat.music;

import dev.expertbridge.api.ExpertBridgeApi;
import dev.expertbridge.api.Multimedia;
import dev.expertbridge.api.Multimedia.Access;
import dev.expertbridge.api.Multimedia.Category;
import dev.expertbridge.api.Multimedia.Format;
import dev.expertbridge.api.Multimedia.Frame;
import dev.expertbridge.api.Multimedia.Policy;
import dev.expertbridge.api.Multimedia.Position;
import dev.expertbridge.api.Multimedia.Routing;
import io.papermc.paper.datacomponent.DataComponentTypes;
import java.io.IOException;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.block.Block;
import org.bukkit.block.Jukebox;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

/** An optional ExpertChat module. Vanilla discs and jukeboxes continue to use Minecraft sound. */
public final class MusicDiscs implements Listener, AutoCloseable {
    private final JavaPlugin plugin;
    private final ExpertBridgeApi bridge;
    private final DiscLibrary library;
    private final NamespacedKey key;
    private final double radius;
    private final Map<Block, Playback> playing = new HashMap<>();
    private final AtomicBoolean importing = new AtomicBoolean();
    private final BukkitTask ticker;
    private Multimedia.Owner owner;
    private volatile Thread importWorker;
    private volatile boolean closed;

    public static MusicDiscs install(JavaPlugin plugin) {
        if (!plugin.getConfig().getBoolean("music-discs.enabled", false)
                || !plugin.getServer().getPluginManager().isPluginEnabled("ExpertBridge")) return null;
        var bridge = plugin.getServer().getServicesManager().load(ExpertBridgeApi.class);
        if (bridge == null || !bridge.hasMultimedia()) return null;
        return new MusicDiscs(plugin, bridge);
    }

    private MusicDiscs(JavaPlugin plugin, ExpertBridgeApi bridge) {
        this.plugin = plugin;
        this.bridge = bridge;
        library = new DiscLibrary(plugin.getDataFolder().toPath().resolve("music"),
                plugin.getConfig().getString("music-discs.ffmpeg", "ffmpeg"));
        key = new NamespacedKey(plugin, "music_disc");
        radius = Math.clamp(plugin.getConfig().getInt("music-discs.radius", 48), 4, 128);
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        plugin.getCommand("musicdisc").setExecutor((sender, command, label, args) -> command(sender, args));
        ticker = plugin.getServer().getScheduler().runTaskTimer(plugin, this::tick, 1, 5);
    }

    private boolean command(CommandSender sender, String[] args) {
        if (!sender.hasPermission("expertchat.music.manage")) return false;
        try {
            if (args.length == 3 && args[0].equals("import")) {
                if (!importing.compareAndSet(false, true)) {
                    sender.sendMessage("Уже идёт импорт трека.");
                    return true;
                }
                String id = args[1], filename = args[2];
                importWorker = Thread.startVirtualThread(() -> {
                    String message;
                    try {
                        library.convert(id, filename);
                        message = "Трек «" + id + "» импортирован.";
                    } catch (IOException | IllegalArgumentException error) {
                        message = "Импорт не удался: " + error.getMessage();
                    } catch (InterruptedException stopped) {
                        Thread.currentThread().interrupt();
                        return;
                    } finally {
                        importing.set(false);
                    }
                    var result = message;
                    if (!closed) plugin.getServer().getScheduler().runTask(plugin, () -> sender.sendMessage(result));
                });
                sender.sendMessage("Импортирую аудио из папки music/inbox.");
                return true;
            }
            if (args.length >= 4 && args[0].equals("create") && sender instanceof Player player) {
                String id = args[1];
                long seconds = library.frames(id) / 50;
                var disc = new ItemStack(Material.MUSIC_DISC_13);
                disc.unsetData(DataComponentTypes.JUKEBOX_PLAYABLE);
                var meta = disc.getItemMeta();
                meta.getPersistentDataContainer().set(key, PersistentDataType.STRING, id);
                meta.displayName(Component.text(String.join(" ", java.util.Arrays.copyOfRange(args, 3, args.length))));
                meta.lore(List.of(Component.text(args[2]), Component.text(seconds + " с")));
                disc.setItemMeta(meta);
                player.getInventory().addItem(disc).values().forEach(item -> player.getWorld().dropItemNaturally(player.getLocation(), item));
                return true;
            }
        } catch (IOException | IllegalArgumentException failure) {
            sender.sendMessage("Пластинка недоступна: " + failure.getMessage());
            return true;
        }
        sender.sendMessage("/musicdisc import <id> <file> · /musicdisc create <id> <artist> <title>");
        return true;
    }

    @EventHandler(ignoreCancelled = true)
    public void interact(PlayerInteractEvent event) {
        if (event.getAction() != Action.RIGHT_CLICK_BLOCK || event.getHand() != EquipmentSlot.HAND
                || event.getClickedBlock() == null || !(event.getClickedBlock().getState() instanceof Jukebox jukebox)) return;
        var player = event.getPlayer();
        var block = event.getClickedBlock();
        String inserted = track(jukebox.getRecord());
        if (inserted != null) {
            event.setCancelled(true);
            if (!player.hasPermission("expertchat.music.use")) return;
            if (player.isSneaking()) {
                var playback = playing.get(block);
                if (playback == null) start(block, inserted);
                else {
                    boolean paused = playback.togglePause();
                    player.sendActionBar(Component.text(paused ? "Пластинка на паузе" : "Проигрывание продолжено"));
                }
            } else {
                stop(block);
                var disc = jukebox.getInventory().getRecord().clone();
                jukebox.getInventory().setRecord(ItemStack.empty());
                player.getInventory().addItem(disc).values().forEach(item -> player.getWorld().dropItemNaturally(player.getLocation(), item));
            }
            return;
        }
        var item = event.getItem();
        var id = track(item);
        if (id == null) return;
        event.setCancelled(true);
        if (!player.hasPermission("expertchat.music.use") || !jukebox.getRecord().isEmpty() || !start(block, id)) return;
        jukebox.getInventory().setRecord(item.asOne());
        if (player.getGameMode() != org.bukkit.GameMode.CREATIVE) item.subtract(1);
    }

    private String track(ItemStack item) {
        if (item == null || item.isEmpty() || !item.hasItemMeta()) return null;
        return item.getItemMeta().getPersistentDataContainer().get(key, PersistentDataType.STRING);
    }

    private boolean start(Block block, String id) {
        if (closed || playing.size() >= 8 || plugin.getServer().getServicesManager().load(ExpertBridgeApi.class) != bridge) return false;
        try { library.frames(id); } catch (IOException | IllegalArgumentException invalid) { return false; }
        if (owner == null) owner = bridge.multimedia().owner(plugin.getName());
        var audio = owner.open(new Policy(Format.PCM_16K_MONO, Routing.SPATIAL, Category.MUSIC, radius, 1));
        var source = audio.source();
        source.position(new Position(block.getWorld().getKey().toString(), block.getX() + .5, block.getY() + .5, block.getZ() + .5));
        var playback = new Playback(id, audio, source);
        playing.put(block, playback);
        playback.worker = Thread.startVirtualThread(playback::stream);
        return true;
    }

    private void tick() {
        if (plugin.getServer().getServicesManager().load(ExpertBridgeApi.class) != bridge) {
            Set.copyOf(playing.keySet()).forEach(this::stop);
            return;
        }
        for (var entry : Map.copyOf(playing).entrySet()) {
            var block = entry.getKey();
            var playback = entry.getValue();
            if (playback.finished || !block.getWorld().isChunkLoaded(block.getX() >> 4, block.getZ() >> 4)
                    || !(block.getState() instanceof Jukebox jukebox) || !playback.id.equals(track(jukebox.getRecord()))) {
                stop(block);
                continue;
            }
            var viewers = new HashSet<UUID>();
            for (var player : block.getWorld().getNearbyPlayers(block.getLocation().add(.5, .5, .5), radius)) {
                if (viewers.size() >= 128) break;
                if (!bridge.multimedia().capabilities(player.getUniqueId()).availableAudio().isEmpty()) viewers.add(player.getUniqueId());
            }
            for (var player : playback.viewers)
                if (!viewers.contains(player)) playback.channel.access(player, Access.NONE);
            for (var player : viewers)
                if (!playback.viewers.contains(player)) playback.channel.access(player, new Access(false, true));
            playback.viewers = viewers;
        }
    }

    private void stop(Block block) {
        var playback = playing.remove(block);
        if (playback == null) return;
        playback.finished = true;
        playback.worker.interrupt();
        playback.channel.close();
        if (playing.isEmpty() && owner != null) {
            owner.close();
            owner = null;
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void breakBlock(BlockBreakEvent event) { stop(event.getBlock()); }

    @EventHandler
    public void unload(ChunkUnloadEvent event) {
        var chunk = event.getChunk();
        for (var block : Set.copyOf(playing.keySet()))
            if (block.getWorld() == chunk.getWorld() && (block.getX() >> 4) == chunk.getX() && (block.getZ() >> 4) == chunk.getZ())
                stop(block);
    }

    @Override public void close() {
        closed = true;
        ticker.cancel();
        if (importWorker != null) importWorker.interrupt();
        Set.copyOf(playing.keySet()).forEach(this::stop);
    }

    private final class Playback {
        final String id;
        final Multimedia.Channel channel;
        final Multimedia.Source source;
        Set<UUID> viewers = Set.of();
        volatile boolean finished;
        private boolean paused;
        Thread worker;

        Playback(String id, Multimedia.Channel channel, Multimedia.Source source) {
            this.id = id;
            this.channel = channel;
            this.source = source;
        }

        synchronized boolean togglePause() {
            paused = !paused;
            notifyAll();
            return paused;
        }

        private synchronized boolean awaitPlayback() throws InterruptedException {
            boolean waited = paused;
            while (paused && !finished) wait();
            return waited;
        }

        void stream() {
            try (var input = Files.newInputStream(library.track(id))) {
                long deadline = System.nanoTime();
                for (long sequence = 0; !finished; sequence++) {
                    if (awaitPlayback()) deadline = System.nanoTime();
                    byte[] pcm = input.readNBytes(DiscLibrary.FRAME_BYTES);
                    if (pcm.length != DiscLibrary.FRAME_BYTES || finished) break;
                    source.publish(new Frame(Format.PCM_16K_MONO, sequence, pcm));
                    deadline = Math.max(deadline + 20_000_000L, System.nanoTime());
                    long delay = deadline - System.nanoTime();
                    if (delay > 0) TimeUnit.NANOSECONDS.sleep(delay);
                }
            } catch (IOException error) {
                plugin.getLogger().warning("Could not read the selected disc track.");
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            } finally {
                finished = true;
            }
        }
    }
}
