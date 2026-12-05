package ru.expertchat.media;

import org.bukkit.configuration.file.YamlConfiguration;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.UnaryOperator;
import java.util.logging.Logger;

/** Server and player pack manifests. A published pack holds its validated media in the attachment quota. */
public final class StickerPacks {
    private static final long MANIFEST_LIMIT = 128 * 1024;
    private static final long PROFILE_LIMIT = 32 * 1024;
    private static final Instant PREVIEW_EXPIRY = Instant.ofEpochMilli(Long.MAX_VALUE);

    private final Path officialDirectory;
    private final Path communityDirectory;
    private final Path profilesDirectory;
    private final Path blocksFile;
    private final MediaSettings settings;
    private final MediaStore store;
    private final MediaInspector inspector;
    private final Logger logger;
    private volatile Map<String, Map<String, Asset>> assets = Map.of();
    private volatile Map<String, Pack> packs = Map.of();
    private volatile Set<String> blocked = Set.of();

    StickerPacks(Path data, MediaSettings settings, MediaStore store, MediaInspector inspector, Logger logger) {
        officialDirectory = data.resolve("stickers");
        communityDirectory = data.resolve("media").resolve("packs");
        profilesDirectory = data.resolve("media").resolve("sticker-profiles");
        blocksFile = communityDirectory.resolve("blocked.yml");
        this.settings = settings;
        this.store = store;
        this.inspector = inspector;
        this.logger = logger;
    }

    synchronized void reload() throws IOException {
        Files.createDirectories(officialDirectory);
        Files.createDirectories(communityDirectory);
        Files.createDirectories(profilesDirectory);
        Set<String> nextBlocked = new HashSet<>();
        if (MediaStore.regular(blocksFile)) {
            for (String id : yaml(blocksFile, MANIFEST_LIMIT).getStringList("blocked")) {
                if (!validKey(id)) throw new IOException("Invalid blocked sticker key " + id);
                nextBlocked.add(id);
            }
        }

        Map<String, Pack> next = new LinkedHashMap<>();
        Map<String, Map<String, Asset>> nextAssets = new HashMap<>();
        try (DirectoryStream<Path> directories = Files.newDirectoryStream(officialDirectory)) {
            for (Path directory : directories) {
                if (next.size() >= settings.maxPacks()) break;
                Path manifest = directory.resolve("pack.yml");
                if (Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS) && MediaStore.regular(manifest)) {
                    loadPack(directory.getFileName().toString(), directory, null, manifest, next, nextAssets);
                }
            }
        }
        try (DirectoryStream<Path> manifests = Files.newDirectoryStream(communityDirectory, "*.yml")) {
            for (Path manifest : manifests) {
                if (next.size() >= settings.maxPacks()) break;
                if (manifest.equals(blocksFile) || !MediaStore.regular(manifest)) continue;
                String name = manifest.getFileName().toString();
                loadPack(name.substring(0, name.length() - 4), null, communityDirectory, manifest, next, nextAssets);
            }
        }

        blocked = Set.copyOf(nextBlocked);
        assets = Map.copyOf(nextAssets);
        packs = Collections.unmodifiableMap(next);
    }

    private void loadPack(String id, Path official, Path community, Path manifest, Map<String, Pack> next,
                          Map<String, Map<String, Asset>> nextAssets) {
        try {
            if (!validName(id) || id.equals("blocked") || next.containsKey(id)) throw new IOException("Invalid or conflicting pack ID");
            YamlConfiguration yaml = yaml(manifest, MANIFEST_LIMIT);
            if (!id.equals(yaml.getString("id", id))) throw new IOException("Manifest ID differs from its folder or file");
            UUID owner = community == null ? null : UUID.fromString(yaml.getString("owner", ""));
            if (owner != null && ownedPacks(next, owner) >= settings.maxPlayerPacks()) {
                throw new IOException("Player pack quota exceeded");
            }
            String name = label(yaml.getString("name", ""), 64);
            String author = label(yaml.getString("author", ""), 64);
            String category = label(yaml.getString("category", "Общее"), 40);
            String version = label(yaml.getString("version", "1"), 24);
            String permission = yaml.getString("permission", "");
            if (!permission.isEmpty() && !permission.matches("[a-zA-Z0-9._-]{1,128}")) throw new IOException("Invalid sticker permission");
            if (owner != null && !permission.isEmpty()) throw new IOException("Player packs cannot define permission nodes");
            Map<String, Asset> content = new LinkedHashMap<>();
            var entries = yaml.getConfigurationSection("stickers");
            if (entries == null || entries.getKeys(false).isEmpty() || entries.getKeys(false).size() > settings.maxStickersPerPack()) {
                throw new IOException("Invalid sticker count");
            }
            for (String key : entries.getKeys(false)) {
                if (!validName(key)) throw new IOException("Invalid sticker ID");
                String title = label(entries.getString(key + ".name", key), 64);
                String file = entries.getString(key + ".file", "");
                String reference = id + "/" + key;
                MediaAttachment metadata;
                Path path;
                if (official != null) {
                    if (!file.matches("[a-zA-Z0-9_-]{1,90}\\.[a-zA-Z0-9]{2,5}")) throw new IOException("Sticker files must be direct children of the pack folder");
                    path = official.resolve(file);
                    if (!MediaStore.regular(path)) throw new IOException("Sticker file missing: " + file);
                    metadata = inspector.inspect(path, UUID.nameUUIDFromBytes(reference.getBytes(StandardCharsets.UTF_8)),
                            MediaKind.STICKER, PREVIEW_EXPIRY);
                } else {
                    UUID mediaId = UUID.fromString(file);
                    MediaStore.Entry entry = store.catalog(mediaId, reference).orElseThrow(() -> new IOException("Sticker media missing"));
                    if (!owner.equals(entry.owner())) throw new IOException("Sticker owner does not match the pack");
                    metadata = MediaStore.expires(entry.attachment(), PREVIEW_EXPIRY);
                    path = store.path(mediaId);
                }
                content.put(key, new Asset(path, new Sticker(key, title, metadata), owner));
            }
            String cover = yaml.getString("cover", content.keySet().iterator().next());
            if (!content.containsKey(cover)) throw new IOException("Cover is not a sticker in this pack");
            List<Sticker> stickers = content.values().stream().map(Asset::sticker).toList();
            next.put(id, new Pack(id, name, author, cover, category, version, permission, owner, stickers));
            nextAssets.put(id, Map.copyOf(content));
        } catch (IOException | IllegalArgumentException ex) {
            logger.warning("Sticker pack " + id + " was skipped: " + ex.getMessage());
        }
    }

    public List<Pack> snapshot() {
        var excluded = blocked;
        return packs.values().stream().filter(pack -> available(pack, excluded)).map(pack -> snapshot(pack, excluded)).toList();
    }

    CatalogPage snapshot(long offset, int limit) {
        if (offset < 0 || limit < 1) throw new IllegalArgumentException("Invalid sticker catalog page");
        var catalog = packs;
        var excluded = blocked;
        List<Pack> page = catalog.values().stream().skip(offset).limit(limit)
                .filter(pack -> available(pack, excluded)).map(pack -> snapshot(pack, excluded)).toList();
        return new CatalogPage(page, catalog.size());
    }

    public synchronized Optional<Pack> pack(String packId) {
        Pack pack = packs.get(packId);
        return pack != null && available(pack, blocked) ? Optional.of(pack) : Optional.empty();
    }

    synchronized Optional<Asset> asset(String packId, String stickerId) {
        if (pack(packId).isEmpty() || blocked.contains(packId + "/" + stickerId)) return Optional.empty();
        return Optional.ofNullable(assets.getOrDefault(packId, Map.of()).get(stickerId));
    }

    boolean catalogExists(String key) {
        if (!validKey(key) || key.indexOf('/') < 1) return false;
        int separator = key.indexOf('/');
        Map<String, Asset> content = assets.get(key.substring(0, separator));
        return content != null && content.containsKey(key.substring(separator + 1));
    }

    synchronized Pack publish(UUID player, PackDraft draft) throws IOException {
        if (!settings.userPacks()) throw new IOException("Player sticker packs are disabled");
        String id = draft.id();
        if (!validName(id) || id.equals("blocked") || packs.containsKey(id) || packs.size() >= settings.maxPacks()
                || ownedPacks(packs, player) >= settings.maxPlayerPacks()) {
            throw new IOException("Pack ID unavailable or pack quota exceeded");
        }
        int stickers = draft.stickers().size();
        if (stickers == 0 || stickers > settings.maxStickersPerPack()) throw new IOException("Invalid sticker count");
        if (new HashSet<>(draft.stickers().values().stream().map(StickerDraft::mediaId).toList()).size() != stickers) {
            throw new IOException("Use a separate upload for each sticker");
        }

        YamlConfiguration yaml = new YamlConfiguration();
        yaml.set("id", id);
        yaml.set("name", label(draft.name(), 64));
        yaml.set("author", label(draft.author(), 64));
        yaml.set("owner", player.toString());
        yaml.set("category", label(draft.category(), 40));
        yaml.set("version", label(draft.version(), 24));
        if (!draft.stickers().containsKey(draft.cover())) throw new IOException("Invalid pack cover");
        yaml.set("cover", draft.cover());
        Map<String, UUID> pinned = new LinkedHashMap<>();
        for (var entry : draft.stickers().entrySet()) {
            String key = entry.getKey();
            if (!validName(key)) throw new IOException("Invalid sticker ID");
            yaml.set("stickers." + key + ".name", label(entry.getValue().name(), 64));
            yaml.set("stickers." + key + ".file", entry.getValue().mediaId().toString());
            pinned.put(id + "/" + key, entry.getValue().mediaId());
        }

        Path manifest = communityDirectory.resolve(id + ".yml");
        if (Files.exists(manifest, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Pack ID already exists on disk");
        store.pinPack(player, pinned);
        try {
            write(manifest, yaml);
            Map<String, Pack> next = new LinkedHashMap<>(packs);
            Map<String, Map<String, Asset>> nextAssets = new HashMap<>(assets);
            loadPack(id, null, communityDirectory, manifest, next, nextAssets);
            Pack pack = next.get(id);
            if (pack == null) throw new IOException("Pack manifest could not be activated");
            assets = Map.copyOf(nextAssets);
            packs = Collections.unmodifiableMap(next);
            return pack;
        } catch (IOException ex) {
            try {
                Files.deleteIfExists(manifest);
                store.unpinPack(pinned);
            } catch (IOException rollback) {
                ex.addSuppressed(rollback);
            }
            throw ex;
        }
    }

    synchronized boolean remove(UUID player, String id) throws IOException {
        Pack pack = packs.get(id);
        if (pack == null || !player.equals(pack.owner())) return false;
        Files.deleteIfExists(communityDirectory.resolve(id + ".yml"));
        Map<String, Pack> next = new LinkedHashMap<>(packs);
        next.remove(id);
        Map<String, Map<String, Asset>> nextAssets = new HashMap<>(assets);
        nextAssets.remove(id);
        packs = Collections.unmodifiableMap(next);
        assets = Map.copyOf(nextAssets);
        Map<String, UUID> removed = new LinkedHashMap<>();
        for (Sticker sticker : pack.stickers()) removed.put(id + "/" + sticker.id(), sticker.media().id());
        store.unpinPack(removed);
        return true;
    }

    synchronized int evictOwner(UUID owner) throws IOException {
        List<String> owned = packs.values().stream().filter(pack -> owner.equals(pack.owner())).map(Pack::id).toList();
        for (String id : owned) remove(owner, id);
        return owned.size();
    }

    synchronized boolean block(String key, boolean value) throws IOException {
        if (!validKey(key)) throw new IOException("Invalid pack or sticker ID");
        Set<String> next = new LinkedHashSet<>(blocked);
        boolean changed = value ? next.add(key) : next.remove(key);
        if (!changed) return false;
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.set("blocked", next.stream().sorted().toList());
        if (yaml.saveToString().getBytes(StandardCharsets.UTF_8).length > MANIFEST_LIMIT) throw new IOException("Sticker block list exceeds quota");
        write(blocksFile, yaml);
        blocked = Set.copyOf(next);
        return true;
    }

    StickerProfile profile(UUID player) throws IOException {
        Path file = profilesDirectory.resolve(player + ".yml");
        if (!MediaStore.regular(file)) return new StickerProfile(List.of(), List.of(), List.of());
        YamlConfiguration yaml = yaml(file, PROFILE_LIMIT);
        return new StickerProfile(yaml.getStringList("installed"), yaml.getStringList("favorites"), yaml.getStringList("recent"));
    }

    StickerProfile profile(UUID player, UnaryOperator<StickerProfile> operation) throws IOException {
        StickerProfile result = operation.apply(profile(player));
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.set("installed", result.installed());
        yaml.set("favorites", result.favorites());
        yaml.set("recent", result.recent());
        write(profilesDirectory.resolve(player + ".yml"), yaml);
        return result;
    }

    static List<String> moveFirst(List<String> existing, String key, boolean add, int limit) {
        List<String> next = new ArrayList<>();
        if (add) next.add(key);
        existing.stream().filter(item -> !item.equals(key)).limit(limit - next.size()).forEach(next::add);
        return List.copyOf(next);
    }

    private static boolean available(Pack pack, Set<String> excluded) {
        return !excluded.contains(pack.id()) && pack.stickers().stream()
                .anyMatch(sticker -> !excluded.contains(pack.id() + "/" + sticker.id()));
    }

    private static Pack snapshot(Pack pack, Set<String> excluded) {
        Pack visible = new Pack(pack.id(), pack.name(), pack.author(), pack.cover(), pack.category(), pack.version(),
                pack.permission(), pack.owner(), pack.stickers().stream()
                .filter(sticker -> !excluded.contains(pack.id() + "/" + sticker.id())).toList());
        return visible.stickers().stream().anyMatch(sticker -> sticker.id().equals(visible.cover())) ? visible
                : new Pack(visible.id(), visible.name(), visible.author(), visible.stickers().getFirst().id(), visible.category(),
                visible.version(), visible.permission(), visible.owner(), visible.stickers());
    }

    private static long ownedPacks(Map<String, Pack> source, UUID owner) {
        return source.values().stream().filter(pack -> owner.equals(pack.owner())).count();
    }

    private static YamlConfiguration yaml(Path file, long limit) throws IOException {
        if (Files.size(file) > limit) throw new IOException("Sticker metadata file exceeds quota");
        YamlConfiguration yaml = new YamlConfiguration();
        try {
            yaml.loadFromString(Files.readString(file, StandardCharsets.UTF_8));
        } catch (org.bukkit.configuration.InvalidConfigurationException ex) {
            throw new IOException("Invalid sticker YAML", ex);
        }
        return yaml;
    }

    private static void write(Path file, YamlConfiguration yaml) throws IOException {
        Path temporary = Files.createTempFile(file.getParent(), ".sticker-", ".tmp");
        try {
            Files.writeString(temporary, yaml.saveToString(), StandardCharsets.UTF_8);
            MediaStore.move(temporary, file);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    static boolean validName(String value) {
        return value != null && value.matches("[a-z0-9][a-z0-9_-]{0,39}");
    }

    private static boolean validKey(String value) {
        if (value == null || value.length() > 81) return false;
        int separator = value.indexOf('/');
        return separator < 0 ? validName(value) : validName(value.substring(0, separator)) && validName(value.substring(separator + 1));
    }

    private static String label(String value, int limit) throws IOException {
        if (value == null || value.isBlank() || value.length() > limit || value.codePoints().anyMatch(Character::isISOControl)) {
            throw new IOException("Invalid sticker label");
        }
        return value;
    }

    public record Sticker(String id, String name, MediaAttachment media) { }

    record CatalogPage(List<Pack> packs, int totalPacks) {
        CatalogPage {
            packs = List.copyOf(packs);
        }
    }

    public record Pack(String id, String name, String author, String cover, String category, String version,
                       String permission, UUID owner, List<Sticker> stickers) {
        public Pack {
            stickers = List.copyOf(stickers);
        }
    }

    public record StickerDraft(String name, UUID mediaId) { }

    public record PackDraft(String id, String name, String author, String cover, String category, String version,
                            Map<String, StickerDraft> stickers) {
        public PackDraft {
            stickers = Collections.unmodifiableMap(new LinkedHashMap<>(stickers));
        }
    }

    public record StickerProfile(List<String> installed, List<String> favorites, List<String> recent) {
        public StickerProfile {
            installed = List.copyOf(installed);
            favorites = List.copyOf(favorites);
            recent = List.copyOf(recent);
        }
    }

    record Asset(Path path, Sticker sticker, UUID owner) { }
}
