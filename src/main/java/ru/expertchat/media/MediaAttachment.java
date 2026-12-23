package ru.expertchat.media;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** Safe metadata computed by the server, without a path or a download credential. */
public record MediaAttachment(UUID id, MediaKind kind, String mimeType, long size,
                              int width, int height, int frames, long durationMillis,
                              String sha256, Instant expiresAt, String fileName) {
    public MediaAttachment(UUID id, MediaKind kind, String mimeType, long size, int width, int height,
                           int frames, long durationMillis, String sha256, Instant expiresAt) {
        this(id, kind, mimeType, size, width, height, frames, durationMillis, sha256, expiresAt, "");
    }

    public MediaAttachment {
        Objects.requireNonNull(id);
        Objects.requireNonNull(kind);
        Objects.requireNonNull(mimeType);
        Objects.requireNonNull(sha256);
        Objects.requireNonNull(expiresAt);
        Objects.requireNonNull(fileName);
        if (kind == MediaKind.FILE) {
            if (!validFileName(fileName) || !mimeType.equals("application/octet-stream") || width != 0 || height != 0)
                throw new IllegalArgumentException("Invalid file attachment metadata");
        } else if (!fileName.isEmpty() || mimeType.equals("application/octet-stream")) {
            throw new IllegalArgumentException("File metadata belongs to file attachments");
        }
    }

    static boolean validFileName(String name) {
        return !name.isBlank() && name.length() <= 120 && name.equals(name.strip()) && !name.endsWith(".")
                && !name.matches("(?is).*[\\p{C}\\p{Zl}\\p{Zp}/\\\\<>:\"|?*].*")
                && !name.matches("(?i)^(?:CON|PRN|AUX|NUL|COM[1-9¹²³]|LPT[1-9¹²³])(?:[. ].*|$)");
    }
}
