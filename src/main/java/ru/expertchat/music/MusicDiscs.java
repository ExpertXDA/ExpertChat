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
import dev.expertbridge.api.UiPresentation;
import io.papermc.paper.datacomponent.DataComponentTypes;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.Predicate;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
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
    private final MusicPlayerPanel panel;
    private final Predicate<Player> canCreate;
    private Multimedia.Owner owner;
    private volatile Thread importWorker;
    private volatile boolean closed;

    public static MusicDiscs install(JavaPlugin plugin, Function<Player, UiPresentation> presentation, Predicate<Player> canCreate) {
        if (!plugin.getConfig().getBoolean("music-discs.enabled", false)
                || !plugin.getServer().getPluginManager().isPluginEnabled("ExpertBridge")) return null;
        var bridge = plugin.getServer().getServicesManager().load(ExpertBridgeApi.class);
        if (bridge == null || !bridge.hasMultimedia()) return null;
        return new MusicDiscs(plugin, bridge, presentation, canCreate);
    }

    private MusicDiscs(JavaPlugin plugin, ExpertBridgeApi bridge, Function<Player, UiPresentation> presentation,
                       Predicate<Player> canCreate) {
        this.plugin = plugin;
        this.bridge = bridge;
        this.canCreate = canCreate;
        library = new DiscLibrary(plugin.getDataFolder().toPath().resolve("music"),
                plugin.getConfig().getString("music-discs.ffmpeg", "ffmpeg"));
        key = new NamespacedKey(plugin, "music_disc");
        radius = Math.clamp(plugin.getConfig().getInt("music-discs.radius", 48), 4, 128);
        panel = new MusicPlayerPanel(this, bridge.uis(), presentation);
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        plugin.getCommand("musicdisc").setExecutor((sender, command, label, args) -> command(sender, args));
        ticker = plugin.getServer().getScheduler().runTaskTimer(plugin, this::tick, 1, 5);
    }

    private boolean command(CommandSender sender, String[] args) {
        if (args.length == 1 && args[0].equals("player") && sender instanceof Player player) {
            var target = player.getTargetBlockExact(7);
            if (target == null || !panel.open(player, target)) player.sendMessage(player.locale().getLanguage().equals("ru")
                    ? "Наведи прицел на играющую пользовательскую пластинку. Для панели нужен клиент ExpertBridge."
                    : "Look at a jukebox playing a custom disc. The player panel requires an ExpertBridge client.");
            return true;
        }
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
                if (!canCreate.test(player)) {
                    player.sendMessage(player.locale().getLanguage().equals("ru")
                            ? "Сейчас нельзя создавать музыкальные пластинки."
                            : "You cannot create music discs right now.");
                    return true;
                }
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
        sender.sendMessage("/musicdisc player · /musicdisc import <id> <file> · /musicdisc create <id> <artist> <title>");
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
                if (playback == null) start(block, jukebox.getRecord());
                else if (!panel.open(player, block)) {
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
        if (!player.hasPermission("expertchat.music.use") || !jukebox.getRecord().isEmpty() || !start(block, item)) return;
        jukebox.getInventory().setRecord(item.asOne());
        if (player.getGameMode() != org.bukkit.GameMode.CREATIVE) item.subtract(1);
    }

    private String track(ItemStack item) {
        if (item == null || item.isEmpty() || !item.hasItemMeta()) return null;
        return item.getItemMeta().getPersistentDataContainer().get(key, PersistentDataType.STRING);
    }

    private boolean start(Block block, ItemStack item) {
        if (closed || playing.size() >= 8 || plugin.getServer().getServicesManager().load(ExpertBridgeApi.class) != bridge) return false;
        var track = describe(item);
        if (track == null) return false;
        if (owner == null) owner = bridge.multimedia().owner(plugin.getName());
        var audio = owner.open(new Policy(Format.PCM_16K_MONO, Routing.SPATIAL, Category.MUSIC, radius, 1));
        var source = audio.source();
        source.position(new Position(block.getWorld().getKey().toString(), block.getX() + .5, block.getY() + .5, block.getZ() + .5));
        var playback = new Playback(track, audio, source);
        playing.put(block, playback);
        playback.play(track);
        return true;
    }

    record Track(String id, String title, String artist, long frames) { }

    record View(Track track, long seconds, boolean paused, int volume, List<Track> queue, boolean manage) { }

    private Track describe(ItemStack item) {
        var id = track(item);
        if (id == null) return null;
        try {
            long frames = library.frames(id);
            var meta = item.getItemMeta();
            var plain = PlainTextComponentSerializer.plainText();
            String title = meta.displayName() == null ? id : compact(plain.serialize(meta.displayName()));
            var lore = meta.lore();
            String artist = lore == null || lore.isEmpty() ? "" : compact(plain.serialize(lore.getFirst()));
            return new Track(id, title.isEmpty() ? id : title, artist, frames);
        } catch (IOException | IllegalArgumentException invalid) {
            return null;
        }
    }

    private static String compact(String text) {
        String line = text.replaceAll("[\\p{Cntrl}\\p{Zl}\\p{Zp}]", " ").strip();
        int length = line.codePointCount(0, line.length());
        return length <= 38 ? line : line.substring(0, line.offsetByCodePoints(0, 37)) + "…";
    }

    private Playback accessible(Player player, Block block) {
        if (!player.isOnline() || !player.hasPermission("expertchat.music.use") || player.getWorld() != block.getWorld()
                || player.getLocation().distanceSquared(block.getLocation().toCenterLocation()) > 64
                || !block.getWorld().isChunkLoaded(block.getX() >> 4, block.getZ() >> 4)
                || !(block.getState() instanceof Jukebox jukebox)) return null;
        var playback = playing.get(block);
        return playback != null && playback.inserted.equals(track(jukebox.getRecord())) ? playback : null;
    }

    View view(Player player, Block block) {
        var playback = accessible(player, block);
        if (playback == null) return null;
        return new View(playback.track, playback.playedFrames / 50, playback.paused, playback.volume,
                List.copyOf(playback.queue), player.hasPermission("expertchat.music.manage"));
    }

    void control(Player player, Block block, String action) {
        var playback = accessible(player, block);
        if (playback == null) return;
        if (action.equals("pause")) {
            playback.togglePause();
            return;
        }
        if (!player.hasPermission("expertchat.music.manage")) return;
        switch (action) {
            case "volume-down" -> playback.volume = Math.max(0, playback.volume - 10);
            case "volume-up" -> playback.volume = Math.min(100, playback.volume + 10);
            case "queue-disc" -> {
                if (playback.queue.size() >= 8) return;
                var next = describe(player.getInventory().getItemInMainHand());
                if (next == null) next = describe(player.getInventory().getItemInOffHand());
                if (next != null) playback.queue.addLast(next);
                else player.sendActionBar(Component.text(player.locale().getLanguage().equals("ru")
                        ? "Возьми пользовательскую пластинку в руку" : "Hold a custom disc"));
            }
            default -> { }
        }
    }

    private void tick() {
        if (plugin.getServer().getServicesManager().load(ExpertBridgeApi.class) != bridge) {
            Set.copyOf(playing.keySet()).forEach(this::stop);
            panel.refresh();
            return;
        }
        for (var entry : Map.copyOf(playing).entrySet()) {
            var block = entry.getKey();
            var playback = entry.getValue();
            if (!block.getWorld().isChunkLoaded(block.getX() >> 4, block.getZ() >> 4)
                    || !(block.getState() instanceof Jukebox jukebox) || !playback.inserted.equals(track(jukebox.getRecord()))) {
                stop(block);
                continue;
            }
            if (playback.ended) {
                var next = playback.queue.pollFirst();
                if (next == null) {
                    stop(block);
                    continue;
                }
                playback.play(next);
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
        panel.refresh();
    }

    private void stop(Block block) {
        var playback = playing.remove(block);
        if (playback == null) return;
        playback.stopped = true;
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
        panel.close();
        if (importWorker != null) importWorker.interrupt();
        Set.copyOf(playing.keySet()).forEach(this::stop);
    }

    private final class Playback {
        final String inserted;
        final Multimedia.Channel channel;
        final Multimedia.Source source;
        final ArrayDeque<Track> queue = new ArrayDeque<>();
        Set<UUID> viewers = Set.of();
        volatile boolean stopped;
        volatile boolean ended;
        volatile long playedFrames;
        volatile int volume = 100;
        Track track;
        long sequence;
        private boolean paused;
        Thread worker;

        Playback(Track track, Multimedia.Channel channel, Multimedia.Source source) {
            this.inserted = track.id();
            this.channel = channel;
            this.source = source;
        }

        void play(Track next) {
            track = next;
            playedFrames = 0;
            ended = false;
            worker = Thread.startVirtualThread(() -> stream(next));
        }

        synchronized boolean togglePause() {
            paused = !paused;
            notifyAll();
            return paused;
        }

        private synchronized boolean awaitPlayback() throws InterruptedException {
            boolean waited = paused;
            while (paused && !stopped) wait();
            return waited;
        }

        void stream(Track current) {
            try (var input = Files.newInputStream(library.track(current.id()), LinkOption.NOFOLLOW_LINKS)) {
                long deadline = System.nanoTime();
                while (!stopped) {
                    if (awaitPlayback()) deadline = System.nanoTime();
                    byte[] pcm = input.readNBytes(DiscLibrary.FRAME_BYTES);
                    if (pcm.length != DiscLibrary.FRAME_BYTES || stopped) break;
                    applyVolume(pcm, volume);
                    source.publish(new Frame(Format.PCM_16K_MONO, sequence++, pcm));
                    playedFrames++;
                    deadline = Math.max(deadline + 20_000_000L, System.nanoTime());
                    long delay = deadline - System.nanoTime();
                    if (delay > 0) TimeUnit.NANOSECONDS.sleep(delay);
                }
            } catch (IOException error) {
                plugin.getLogger().warning("Could not read the selected disc track.");
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            } finally {
                ended = true;
            }
        }
    }

    private static void applyVolume(byte[] pcm, int percent) {
        if (percent == 100) return;
        for (int i = 0; i < pcm.length; i += 2) {
            int sample = (short) ((pcm[i] & 255) | pcm[i + 1] << 8);
            sample = sample * percent / 100;
            pcm[i] = (byte) sample;
            pcm[i + 1] = (byte) (sample >> 8);
        }
    }
}
