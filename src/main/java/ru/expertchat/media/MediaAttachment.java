package ru.expertchat.media;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** Safe metadata computed by the server, without a path or a download credential. */
public record MediaAttachment(UUID id, MediaKind kind, String mimeType, long size,
                              int width, int height, int frames, long durationMillis,
                              String sha256, Instant expiresAt) {
    public MediaAttachment {
        Objects.requireNonNull(id);
        Objects.requireNonNull(kind);
        Objects.requireNonNull(mimeType);
        Objects.requireNonNull(sha256);
        Objects.requireNonNull(expiresAt);
    }
}
