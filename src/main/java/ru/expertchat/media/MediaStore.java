package ru.expertchat.media;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.logging.Logger;

final class MediaStore {
    private final Path directory;
    private final MediaSettings settings;
    private final Logger logger;
    private final Map<UUID, Entry> entries = new HashMap<>();
    private final Map<UUID, Slot> transfers = new HashMap<>();
    private final Map<UUID, Usage> owners = new HashMap<>();
    private long bytes;

    MediaStore(Path directory, MediaSettings settings, Logger logger) {
        this.directory = directory;
        this.settings = settings;
        this.logger = logger;
    }

    synchronized void open() throws IOException {
        Files.createDirectories(directory);
        try (DirectoryStream<Path> files = Files.newDirectoryStream(directory, "*.properties")) {
            for (Path file : files) {
                UUID id = fileId(file, ".properties");
                if (id == null || !regular(file)) continue;
                try {
                    Entry entry = load(file, id);
                    if (entry.active() && entry.catalogKey() == null && persistentImage(entry.attachment())
                            && entry.attachment().expiresAt().toEpochMilli() != Long.MAX_VALUE) {
                        entry = new Entry(entry.owner(), expires(entry.attachment(), Instant.ofEpochMilli(Long.MAX_VALUE)),
                                entry.messageId(), true, entry.stickerSource(), null, entry.uiScope());
                        save(entry);
                    }
                    if (!entry.usable(Instant.now()) && entry.catalogKey() == null) {
                        deleteFiles(id);
                    } else {
                        entries.put(id, entry);
                        account(entry.owner(), entry.attachment().size(), 1);
                    }
                } catch (IllegalArgumentException ex) {
                    logger.warning("Unreadable media metadata for " + id + ": " + ex.getMessage());
                    deleteFiles(id);
                }
            }
        }
        clearOrphanFiles("*.upload", ".upload", true);
        clearOrphanFiles("*.record", ".record", true);
        clearOrphanFiles("*.blob", ".blob", false);
    }

    private void clearOrphanFiles(String pattern, String suffix, boolean all) throws IOException {
        try (DirectoryStream<Path> files = Files.newDirectoryStream(directory, pattern)) {
            for (Path file : files) {
                UUID id = fileId(file, suffix);
                if (id != null && (all || !entries.containsKey(id))) Files.deleteIfExists(file);
            }
        }
    }

    synchronized Optional<Slot> begin(UUID id, UUID owner, long length) {
        Usage usage = owners.getOrDefault(owner, Usage.EMPTY);
        if (length <= 0 || entries.size() + transfers.size() >= settings.maxAttachments()
                || usage.attachments() >= settings.maxPlayerAttachments() || entries.containsKey(id)
                || transfers.containsKey(id) || length > settings.storageBytes() - bytes
                || quotaBytes(length) > settings.playerBytes() - usage.bytes()) {
            return Optional.empty();
        }
        Slot slot = new Slot(id, owner, length, directory.resolve(id + ".upload"));
        transfers.put(id, slot);
        account(owner, length, 1);
        return Optional.of(slot);
    }

    synchronized void complete(Slot slot, MediaAttachment attachment, StickerSource stickerSource) throws IOException {
        complete(slot, attachment, stickerSource, null);
    }

    synchronized void complete(Slot slot, MediaAttachment attachment, StickerSource stickerSource, MediaService.UiScope uiScope) throws IOException {
        if (transfers.get(slot.id()) != slot || !slot.id().equals(attachment.id()) || slot.length() != attachment.size()) {
            throw new IOException("Upload was cancelled");
        }
        Entry entry = new Entry(slot.owner(), attachment, null, false, stickerSource, null, uiScope);
        move(slot.path(), path(slot.id()));
        try {
            save(entry);
        } catch (IOException ex) {
            Files.deleteIfExists(path(slot.id()));
            throw ex;
        }
        transfers.remove(slot.id());
        entries.put(slot.id(), entry);
    }

    synchronized void fail(Slot slot) throws IOException {
        if (transfers.remove(slot.id(), slot)) {
            account(slot.owner(), -slot.length(), -1);
            Files.deleteIfExists(slot.path());
        }
    }

    synchronized Optional<Entry> pending(UUID player, UUID mediaId) {
        Entry entry = entries.get(mediaId);
        return entry != null && entry.owner().equals(player) && entry.messageId() == null && entry.catalogKey() == null
                && entry.usable(Instant.now()) ? Optional.of(entry) : Optional.empty();
    }

    synchronized Optional<MediaAttachment> reserve(UUID player, UUID mediaId, UUID messageId) throws IOException {
        Entry entry = pending(player, mediaId).orElse(null);
        if (entry == null) return Optional.empty();
        update(new Entry(entry.owner(), entry.attachment(), messageId, false, entry.stickerSource(), null, entry.uiScope()));
        return Optional.of(entry.attachment());
    }

    synchronized boolean activate(UUID mediaId, UUID messageId) throws IOException {
        Entry entry = entries.get(mediaId);
        Instant now = Instant.now();
        if (entry == null || !messageId.equals(entry.messageId()) || !entry.usable(now)) return false;
        if (entry.active()) return true;
        var expiresAt = persistentImage(entry.attachment()) ? Instant.ofEpochMilli(Long.MAX_VALUE)
                : now.plus(settings.retention().get(entry.attachment().kind()));
        update(new Entry(entry.owner(), expires(entry.attachment(), expiresAt),
                messageId, true, entry.stickerSource(), null, entry.uiScope()));
        return true;
    }

    synchronized void release(UUID mediaId, UUID messageId) throws IOException {
        Entry entry = entries.get(mediaId);
        if (entry != null && !entry.active() && messageId.equals(entry.messageId())) {
            update(new Entry(entry.owner(), entry.attachment(), null, false, entry.stickerSource(), null, entry.uiScope()));
        }
    }

    synchronized boolean cancel(UUID player, UUID mediaId) throws IOException {
        if (pending(player, mediaId).isEmpty()) return false;
        remove(mediaId);
        return true;
    }

    synchronized void restoreDraft(UUID mediaId, UUID messageId) throws IOException {
        Entry entry = entries.get(mediaId);
        if (entry == null || entry.uiScope() == null || !messageId.equals(entry.messageId())) return;
        var attachment = expires(entry.attachment(), Instant.now().plus(settings.pendingTtl()));
        update(new Entry(entry.owner(), attachment, null, false, entry.stickerSource(), null, entry.uiScope()));
    }

    synchronized Optional<Entry> active(UUID id) {
        Entry entry = entries.get(id);
        return entry != null && entry.active() && entry.usable(Instant.now()) ? Optional.of(entry) : Optional.empty();
    }

    synchronized Optional<Entry> catalog(UUID id, String key) {
        Entry entry = entries.get(id);
        return entry != null && key.equals(entry.catalogKey()) ? Optional.of(entry) : Optional.empty();
    }

    synchronized List<MediaAttachment> pinPack(UUID owner, Map<String, UUID> ids) throws IOException {
        List<Entry> pending = new ArrayList<>();
        for (UUID id : ids.values()) {
            Entry entry = pending(owner, id).orElse(null);
            if (entry == null || entry.stickerSource() != null || entry.uiScope() != null || entry.attachment().kind() != MediaKind.STICKER) {
                throw new IOException("Each sticker must be a pending upload owned by the pack creator");
            }
            pending.add(entry);
        }
        List<Entry> updated = new ArrayList<>();
        int i = 0;
        try {
            for (String key : ids.keySet()) {
                Entry entry = pending.get(i++);
                update(new Entry(owner, entry.attachment(), null, false, null, key, null));
                updated.add(entry);
            }
        } catch (IOException ex) {
            for (Entry entry : updated) {
                try {
                    update(entry);
                } catch (IOException rollback) {
                    ex.addSuppressed(rollback);
                }
            }
            throw ex;
        }
        return pending.stream().map(Entry::attachment).toList();
    }

    synchronized void unpinPack(Map<String, UUID> ids) throws IOException {
        IOException error = null;
        for (var entry : ids.entrySet()) {
            Entry pinned = catalog(entry.getValue(), entry.getKey()).orElse(null);
            if (pinned == null) continue;
            try {
                update(new Entry(pinned.owner(), pinned.attachment(), null, false, null, null, null));
            } catch (IOException ex) {
                if (error == null) error = ex;
                else error.addSuppressed(ex);
            }
        }
        if (error != null) throw error;
    }

    synchronized void removeMessage(UUID messageId) throws IOException {
        List<UUID> removed = entries.values().stream().filter(entry -> messageId.equals(entry.messageId()))
                .map(entry -> entry.attachment().id()).toList();
        for (UUID id : removed) remove(id);
    }

    private static boolean persistentImage(MediaAttachment attachment) {
        return attachment.kind() == MediaKind.IMAGE || attachment.kind() == MediaKind.GIF;
    }

    synchronized void expire(Instant now, Predicate<String> catalogExists) throws IOException {
        List<UUID> removed = entries.values().stream().filter(entry -> entry.catalogKey() == null
                        ? !entry.usable(now) : !catalogExists.test(entry.catalogKey()))
                .map(entry -> entry.attachment().id()).toList();
        for (UUID id : removed) remove(id);
    }

    synchronized int evictOwner(UUID owner) throws IOException {
        List<Slot> cancelled = transfers.values().stream().filter(slot -> owner.equals(slot.owner())).toList();
        for (Slot slot : cancelled) fail(slot);
        List<UUID> removed = entries.values().stream().filter(entry -> owner.equals(entry.owner()))
                .map(entry -> entry.attachment().id()).toList();
        for (UUID id : removed) remove(id);
        return cancelled.size() + removed.size();
    }

    Path path(UUID id) {
        return directory.resolve(id + ".blob");
    }

    private void remove(UUID id) throws IOException {
        Files.deleteIfExists(directory.resolve(id + ".properties"));
        Entry entry = entries.remove(id);
        if (entry != null) account(entry.owner(), -entry.attachment().size(), -1);
        Files.deleteIfExists(path(id));
    }

    private void deleteFiles(UUID id) throws IOException {
        Files.deleteIfExists(directory.resolve(id + ".properties"));
        Files.deleteIfExists(path(id));
    }

    private void update(Entry entry) throws IOException {
        save(entry);
        entries.put(entry.attachment().id(), entry);
    }

    private void account(UUID owner, long length, int attachments) {
        bytes += length;
        Usage current = owners.getOrDefault(owner, Usage.EMPTY);
        long quota = quotaBytes(Math.abs(length));
        Usage updated = new Usage(current.bytes() + (length < 0 ? -quota : quota),
                current.attachments() + attachments);
        if (updated.bytes() == 0 && updated.attachments() == 0) owners.remove(owner);
        else owners.put(owner, updated);
    }

    private long quotaBytes(long length) {
        return Math.max(length, settings.minimumObjectBytes());
    }

    private Entry load(Path file, UUID id) throws IOException {
        Properties record = new Properties();
        try (InputStream input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            record.load(input);
        }
        UUID owner = UUID.fromString(record.getProperty("owner", ""));
        MediaKind kind = MediaKind.valueOf(record.getProperty("kind", ""));
        String mimeType = record.getProperty("mime", "");
        if (!validMime(mimeType)) throw new IllegalArgumentException("Unknown MIME type");
        long length = Long.parseLong(record.getProperty("size", "0"));
        if (length <= 0 || !regular(path(id)) || length != Files.size(path(id))) throw new IllegalArgumentException("Missing media file");
        String sha256 = record.getProperty("sha256", "");
        if (!sha256.matches("[a-f0-9]{64}")) throw new IllegalArgumentException("Invalid media hash");
        MediaAttachment attachment = new MediaAttachment(id, kind, mimeType, length,
                Integer.parseInt(record.getProperty("width", "0")), Integer.parseInt(record.getProperty("height", "0")),
                Integer.parseInt(record.getProperty("frames", "0")), Long.parseLong(record.getProperty("duration", "0")),
                sha256, Instant.ofEpochMilli(Long.parseLong(record.getProperty("expires", "0"))), record.getProperty("file-name", ""));
        String message = record.getProperty("message");
        String uiSession = record.getProperty("ui-session");
        MediaService.UiScope uiScope = uiSession == null ? null
                : new MediaService.UiScope(UUID.fromString(uiSession), record.getProperty("ui-scope", ""));
        return new Entry(owner, attachment, message == null ? null : UUID.fromString(message),
                Boolean.parseBoolean(record.getProperty("active")) && message != null,
                stickerSource(record), record.getProperty("catalog"), uiScope);
    }

    private static StickerSource stickerSource(Properties record) {
        String key = record.getProperty("sticker");
        String media = record.getProperty("sticker-media");
        String owner = record.getProperty("sticker-owner");
        if (key == null) {
            if (media != null || owner != null) throw new IllegalArgumentException("Incomplete sticker source");
            return null;
        }
        int separator = key.indexOf('/');
        if (separator < 1 || separator != key.lastIndexOf('/') || separator == key.length() - 1) {
            throw new IllegalArgumentException("Invalid sticker source");
        }
        return new StickerSource(key.substring(0, separator), key.substring(separator + 1),
                owner == null ? null : UUID.fromString(owner), media == null ? null : UUID.fromString(media));
    }

    private void save(Entry entry) throws IOException {
        MediaAttachment attachment = entry.attachment();
        Properties record = new Properties();
        record.setProperty("owner", entry.owner().toString());
        record.setProperty("kind", attachment.kind().name());
        record.setProperty("mime", attachment.mimeType());
        if (attachment.kind() == MediaKind.FILE) record.setProperty("file-name", attachment.fileName());
        record.setProperty("size", Long.toString(attachment.size()));
        record.setProperty("width", Integer.toString(attachment.width()));
        record.setProperty("height", Integer.toString(attachment.height()));
        record.setProperty("frames", Integer.toString(attachment.frames()));
        record.setProperty("duration", Long.toString(attachment.durationMillis()));
        record.setProperty("sha256", attachment.sha256());
        record.setProperty("expires", Long.toString(attachment.expiresAt().toEpochMilli()));
        record.setProperty("active", Boolean.toString(entry.active()));
        if (entry.messageId() != null) record.setProperty("message", entry.messageId().toString());
        if (entry.stickerSource() != null) {
            record.setProperty("sticker", entry.stickerSource().key());
            if (entry.stickerSource().mediaId() != null) {
                record.setProperty("sticker-media", entry.stickerSource().mediaId().toString());
            }
            if (entry.stickerSource().owner() != null) {
                record.setProperty("sticker-owner", entry.stickerSource().owner().toString());
            }
        }
        if (entry.catalogKey() != null) record.setProperty("catalog", entry.catalogKey());
        if (entry.uiScope() != null) {
            record.setProperty("ui-session", entry.uiScope().session().toString());
            record.setProperty("ui-scope", entry.uiScope().scope());
        }

        Path temporary = directory.resolve(attachment.id() + ".record");
        try {
            try (OutputStream output = Files.newOutputStream(temporary, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                record.store(output, null);
            }
            move(temporary, directory.resolve(attachment.id() + ".properties"));
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    static void move(Path from, Path to) throws IOException {
        try {
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException ex) {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    static boolean regular(Path path) {
        return Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS);
    }

    private static UUID fileId(Path path, String suffix) {
        String name = path.getFileName().toString();
        if (!name.endsWith(suffix)) return null;
        try {
            UUID id = UUID.fromString(name.substring(0, name.length() - suffix.length()));
            return (id + suffix).equals(name) ? id : null;
        } catch (IllegalArgumentException exception) {
            return null;
        }
    }

    private static boolean validMime(String mime) {
        return switch (mime) {
            case "image/png", "image/jpeg", "image/webp", "image/gif", "audio/ogg", "audio/wav", "application/octet-stream" -> true;
            default -> false;
        };
    }

    static MediaAttachment expires(MediaAttachment original, Instant expiresAt) {
        return new MediaAttachment(original.id(), original.kind(), original.mimeType(), original.size(), original.width(),
                original.height(), original.frames(), original.durationMillis(), original.sha256(), expiresAt, original.fileName());
    }

    record Slot(UUID id, UUID owner, long length, Path path) { }

    record StickerSource(String packId, String stickerId, UUID owner, UUID mediaId) {
        StickerSource {
            if (!StickerPacks.validName(packId) || !StickerPacks.validName(stickerId) || owner != null && mediaId == null) {
                throw new IllegalArgumentException("Invalid sticker source");
            }
        }

        String key() {
            return packId + "/" + stickerId;
        }
    }

    private record Usage(long bytes, int attachments) {
        private static final Usage EMPTY = new Usage(0, 0);
    }

    record Entry(UUID owner, MediaAttachment attachment, UUID messageId, boolean active, StickerSource stickerSource,
                 String catalogKey, MediaService.UiScope uiScope) {
        boolean usable(Instant now) {
            return attachment.expiresAt().isAfter(now);
        }
    }
}
