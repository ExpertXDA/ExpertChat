package ru.expertchat.media;

import org.bukkit.configuration.ConfigurationSection;

import java.net.URI;
import java.time.Duration;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

public record MediaSettings(boolean enabled, String bind, int port, URI publicBase,
                            int maxFileBytes, long storageBytes, long playerBytes, int maxAttachments,
                            int maxPlayerAttachments, int minimumObjectBytes,
                            int maxWidth, int maxHeight, int maxFrames, long maxAnimationPixels,
                            long maxAudioMillis, int requestsPerMinute, int workers, int maxTickets,
                            Duration grantTtl, Duration pendingTtl, Duration requestTimeout,
                            Map<MediaKind, Duration> retention, boolean userPacks, int maxPacks,
                            int maxPlayerPacks, int maxStickersPerPack) {
    private static final Set<String> LOOPBACK = Set.of("127.0.0.1", "::1");
    private static final int DEFAULT_PLAYER_ATTACHMENTS = 512;
    private static final int DEFAULT_MINIMUM_OBJECT_BYTES = 4096;
    private static final int DEFAULT_PLAYER_PACKS = 8;

    public MediaSettings {
        Objects.requireNonNull(publicBase);
        Objects.requireNonNull(grantTtl);
        Objects.requireNonNull(pendingTtl);
        Objects.requireNonNull(requestTimeout);
        var periods = new EnumMap<MediaKind, Duration>(MediaKind.class);
        periods.putAll(retention);
        periods.putIfAbsent(MediaKind.FILE, Duration.ofDays(30));
        retention = Map.copyOf(periods);
        if (!LOOPBACK.contains(bind)) {
            throw new IllegalArgumentException("media.yml: HTTP bind must be 127.0.0.1 or ::1");
        }
        if (publicBase.getHost() == null || !"https".equalsIgnoreCase(publicBase.getScheme())
                || publicBase.getUserInfo() != null || publicBase.getQuery() != null
                || publicBase.getRawFragment() != null && !publicBase.getRawFragment().matches("spki-[0-9a-f]{64}")
                || (!publicBase.getRawPath().isEmpty() && !publicBase.getRawPath().equals("/"))) {
            throw new IllegalArgumentException("media.yml: public-base must be an HTTPS origin without a path");
        }
        range("port", port, 1, 65535);
        range("limits.file-bytes", maxFileBytes, 1024, 16L * 1024 * 1024);
        range("limits.storage-bytes", storageBytes, maxFileBytes, Long.MAX_VALUE / 4);
        range("limits.player-bytes", playerBytes, maxFileBytes, storageBytes);
        range("limits.attachments", maxAttachments, 1, 100000);
        range("limits.player-attachments", maxPlayerAttachments, 1, maxAttachments);
        range("limits.minimum-object-bytes", minimumObjectBytes, 1, maxFileBytes);
        range("limits.width", maxWidth, 1, 4096);
        range("limits.height", maxHeight, 1, 4096);
        range("limits.frames", maxFrames, 1, 512);
        range("limits.animation-pixels", maxAnimationPixels, 1, 200_000_000);
        range("limits.audio-seconds", maxAudioMillis, 1000, 600_000);
        range("limits.requests-per-minute", requestsPerMinute, 1, 600);
        range("http.workers", workers, 1, 8);
        range("limits.tickets", maxTickets, 1, 8192);
        range("http.grant-seconds", grantTtl.toSeconds(), 5, 120);
        range("http.timeout-seconds", requestTimeout.toSeconds(), 3, 60);
        range("limits.pending-minutes", pendingTtl.toMinutes(), 1, 120);
        range("stickers.max-packs", maxPacks, 1, 4096);
        range("stickers.max-player-packs", maxPlayerPacks, 1, maxPacks);
        range("stickers.max-per-pack", maxStickersPerPack, 1, 64);
        for (MediaKind kind : MediaKind.values()) {
            Duration duration = Objects.requireNonNull(retention.get(kind), kind.name());
            range("retention-days." + kind.name().toLowerCase(Locale.ROOT), duration.toDays(), 1, 3650);
        }
    }

    /** Preserves the constructor used by integrations compiled before owner-count quotas were introduced. */
    public MediaSettings(boolean enabled, String bind, int port, URI publicBase,
                         int maxFileBytes, long storageBytes, long playerBytes, int maxAttachments,
                         int maxWidth, int maxHeight, int maxFrames, long maxAnimationPixels,
                         long maxAudioMillis, int requestsPerMinute, int workers, int maxTickets,
                         Duration grantTtl, Duration pendingTtl, Duration requestTimeout,
                         Map<MediaKind, Duration> retention, boolean userPacks, int maxPacks,
                         int maxStickersPerPack) {
        this(enabled, bind, port, publicBase, maxFileBytes, storageBytes, playerBytes, maxAttachments,
                Math.min(maxAttachments, DEFAULT_PLAYER_ATTACHMENTS),
                Math.min(maxFileBytes, DEFAULT_MINIMUM_OBJECT_BYTES),
                maxWidth, maxHeight, maxFrames, maxAnimationPixels, maxAudioMillis, requestsPerMinute, workers,
                maxTickets, grantTtl, pendingTtl, requestTimeout, retention, userPacks, maxPacks,
                Math.min(maxPacks, DEFAULT_PLAYER_PACKS), maxStickersPerPack);
    }

    public static MediaSettings from(ConfigurationSection config) {
        EnumMap<MediaKind, Duration> retention = new EnumMap<>(MediaKind.class);
        for (MediaKind kind : MediaKind.values()) {
            String name = kind.name().toLowerCase(Locale.ROOT);
            retention.put(kind, Duration.ofDays(config.getInt("retention-days." + name, 30)));
        }
        return new MediaSettings(config.getBoolean("enabled", false), config.getString("http.bind", "127.0.0.1"),
                config.getInt("http.port", 8789), URI.create(config.getString("http.public-base", "https://media.example.org")),
                config.getInt("limits.file-bytes", 8 * 1024 * 1024), config.getLong("limits.storage-bytes", 2 * 1024L * 1024 * 1024),
                config.getLong("limits.player-bytes", 64 * 1024L * 1024), config.getInt("limits.attachments", 20000),
                config.getInt("limits.player-attachments",
                        Math.min(config.getInt("limits.attachments", 20000), DEFAULT_PLAYER_ATTACHMENTS)),
                config.getInt("limits.minimum-object-bytes",
                        Math.min(config.getInt("limits.file-bytes", 8 * 1024 * 1024), DEFAULT_MINIMUM_OBJECT_BYTES)),
                config.getInt("limits.width", 2048), config.getInt("limits.height", 2048), config.getInt("limits.frames", 150),
                config.getLong("limits.animation-pixels", 48_000_000), config.getLong("limits.audio-seconds", 120) * 1000L,
                config.getInt("limits.requests-per-minute", 40), config.getInt("http.workers", 3), config.getInt("limits.tickets", 2048),
                Duration.ofSeconds(config.getInt("http.grant-seconds", 30)), Duration.ofMinutes(config.getInt("limits.pending-minutes", 15)),
                Duration.ofSeconds(config.getInt("http.timeout-seconds", 15)), retention,
                config.getBoolean("stickers.allow-user-packs", false), config.getInt("stickers.max-packs", 256),
                config.getInt("stickers.max-player-packs",
                        Math.min(config.getInt("stickers.max-packs", 256), DEFAULT_PLAYER_PACKS)),
                config.getInt("stickers.max-per-pack", 32));
    }

    private static void range(String key, long value, long min, long max) {
        if (value < min || value > max) {
            throw new IllegalArgumentException("media.yml: " + key + " must be in [" + min + ", " + max + "]");
        }
    }
}
