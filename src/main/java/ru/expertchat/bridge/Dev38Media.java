package ru.expertchat.bridge;

import dev.expertbridge.api.AttachmentInput;
import dev.expertbridge.api.MediaView;
import ru.expertchat.media.MediaAttachment;
import ru.expertchat.media.MediaKind;
import ru.expertchat.media.MediaService;
import ru.expertchat.media.MediaService.UiScope;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.EnumSet;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** The dev.38 client receives short HTTPS leases and typed image metadata through Bridge UI. */
public final class Dev38Media {
    private final MediaService media;
    private final java.util.function.Predicate<UUID> pinnedHttps;

    public Dev38Media(MediaService media, java.util.function.Predicate<UUID> pinnedHttps) {
        this.media = Objects.requireNonNull(media);
        this.pinnedHttps = Objects.requireNonNull(pinnedHttps);
    }

    public boolean httpAvailable(UUID player) {
        return media.httpAvailable() && (media.httpsPin().isEmpty() || pinnedHttps.test(player));
    }
    boolean stickersAvailable() { return media.available(); }

    CompletableFuture<MediaService.StickerCatalogPage> stickers(UUID player, int page) {
        return media.stickerCatalog(player, page);
    }

    CompletableFuture<Optional<UUID>> sticker(UUID player, UiScope scope, String pack, String sticker) {
        return media.stageUiSticker(player, scope, pack, sticker).thenApply(result -> result.map(MediaAttachment::id));
    }

    CompletableFuture<Optional<MediaView>> stickerPreview(UUID player, String pack, ru.expertchat.media.StickerPacks.Sticker sticker) {
        if (!httpAvailable(player) || !canRender(sticker.media())) return CompletableFuture.completedFuture(Optional.empty());
        return media.issueStickerPreview(player, pack, sticker.id()).thenApply(result -> result.map(grant -> {
            var a = sticker.media();
            return new MediaView(origin(grant.url()), new MediaView.Ref(a.id().toString(), format(a), a.sha256(),
                    a.width(), a.height(), Math.toIntExact(a.size()), grant.expiresAt().toEpochMilli(),
                    grant.url().getRawPath(), grant.bearer()), fallback(sticker.name()), a.frames() > 1);
        }));
    }

    public void open(UUID player, UiScope scope) {
        media.openUiScope(player, scope);
    }

    public void close(UUID player, UiScope scope) {
        media.closeUiScope(player, scope);
    }

    public void closeAll(UUID player) {
        media.closeUiScopes(player);
    }

    public CompletableFuture<Optional<AttachmentInput>> input(UUID player, UiScope scope, boolean images, boolean gifs) {
        if (!httpAvailable(player) || (!images && !gifs)) return CompletableFuture.completedFuture(Optional.empty());
        EnumSet<MediaKind> kinds = EnumSet.noneOf(MediaKind.class);
        if (images) kinds.add(MediaKind.IMAGE);
        if (gifs) kinds.add(MediaKind.GIF);
        return input(player, scope, kinds);
    }

    public CompletableFuture<Optional<AttachmentInput>> voice(UUID player, UiScope scope) {
        return input(player, scope, EnumSet.of(MediaKind.VOICE));
    }

    CompletableFuture<Optional<AttachmentInput>> file(UUID player, UiScope scope) {
        return input(player, scope, EnumSet.of(MediaKind.FILE));
    }

    private CompletableFuture<Optional<AttachmentInput>> input(UUID player, UiScope scope, EnumSet<MediaKind> kinds) {
        if (!httpAvailable(player)) return CompletableFuture.completedFuture(Optional.empty());
        return media.issueUiUpload(player, scope, kinds, MediaView.MAX_BYTES).thenApply(result -> result.flatMap(upload -> {
            var grant = upload.grant();
            EnumSet<MediaView.Format> formats = EnumSet.noneOf(MediaView.Format.class);
            if (upload.kinds().contains(MediaKind.IMAGE)) formats.addAll(EnumSet.of(MediaView.Format.PNG, MediaView.Format.JPEG, MediaView.Format.WEBP));
            if (upload.kinds().contains(MediaKind.GIF)) formats.add(MediaView.Format.GIF);
            if (upload.kinds().contains(MediaKind.VOICE)) formats.add(MediaView.Format.WAV);
            if (upload.kinds().contains(MediaKind.FILE)) formats.add(MediaView.Format.FILE);
            try {
                return Optional.of(new AttachmentInput(origin(grant.url()), grant.url().getRawPath(), grant.bearer(),
                        grant.expiresAt().toEpochMilli(), formats, upload.maximumBytes()));
            } catch (IllegalArgumentException ex) {
                return Optional.empty();
            }
        }));
    }

    public CompletableFuture<Boolean> pending(UUID player, UiScope scope, UUID mediaId) {
        if (!media.available()) return CompletableFuture.completedFuture(false);
        return media.pendingUiAttachment(player, scope, mediaId).thenApply(Optional::isPresent);
    }

    public CompletableFuture<Boolean> discard(UUID player, UiScope scope, UUID mediaId) {
        if (!media.available()) return CompletableFuture.completedFuture(false);
        return media.discardUiAttachment(player, scope, mediaId);
    }

    public CompletableFuture<Optional<MediaView>> view(UUID player, UiScope scope, UUID mediaId, String fallback, boolean animate) {
        return view(player, scope, mediaId, fallback, animate, true, false);
    }

    public CompletableFuture<Optional<MediaView>> view(UUID player, UiScope scope, UUID mediaId, String fallback,
                                                       boolean animate, boolean images, boolean voice) {
        return view(player, scope, mediaId, fallback, animate, images, voice, false);
    }

    CompletableFuture<Optional<MediaView>> view(UUID player, UiScope scope, UUID mediaId, String fallback,
                                               boolean animate, boolean images, boolean voice, boolean files) {
        if (!httpAvailable(player)) return CompletableFuture.completedFuture(Optional.empty());
        return media.issueUiDownload(player, scope, mediaId, attachment ->
                (attachment.kind() == MediaKind.FILE ? files : attachment.kind() == MediaKind.VOICE ? voice : images)
                        && canRender(attachment)).thenApply(result -> result.flatMap(delivery -> descriptor(delivery, fallback, animate)));
    }

    CompletableFuture<Optional<MediaAttachment>> staged(UUID player, UiScope scope, UUID id) {
        return media.pendingUiAttachment(player, scope, id);
    }

    CompletableFuture<Optional<MediaView>> stagedPreview(UUID player, UiScope scope, UUID id, String fallback) {
        return media.issueDraftPreview(player, scope, id).thenApply(result -> result.filter(entry -> canRender(entry.attachment()))
                .flatMap(delivery -> descriptor(delivery, fallback, false)));
    }

    private Optional<MediaView> descriptor(MediaService.Delivery delivery, String fallback, boolean animate) {
            var attachment = delivery.attachment();
            var grant = delivery.grant();
            try {
                var reference = new MediaView.Ref(attachment.id().toString(), format(attachment), attachment.sha256(),
                        attachment.width(), attachment.height(), Math.toIntExact(attachment.size()), grant.expiresAt().toEpochMilli(),
                        grant.url().getRawPath(), grant.bearer());
                String label = attachment.kind() == MediaKind.FILE ? attachment.fileName() : fallback(fallback);
                return Optional.of(new MediaView(origin(grant.url()), reference, label,
                        animate && reference.format() == MediaView.Format.GIF && attachment.frames() > 1));
            } catch (IllegalArgumentException ex) {
                return Optional.empty();
            }
    }

    private URI origin(URI url) {
        try {
            String pin = media.httpsPin();
            return new URI("https", null, url.getHost(), url.getPort(), null, null, pin.isEmpty() ? null : "spki-" + pin);
        } catch (URISyntaxException ex) {
            throw new IllegalArgumentException("Invalid image service origin", ex);
        }
    }

    private static boolean canRender(MediaAttachment attachment) {
        MediaView.Format format = format(attachment);
        return format != null && attachment.size() > 0 && attachment.size() <= MediaView.MAX_BYTES
                && (format == MediaView.Format.WAV || format == MediaView.Format.FILE
                || attachment.width() > 0 && attachment.height() > 0
                && attachment.width() <= 4096 && attachment.height() <= 4096
                && (long) attachment.width() * attachment.height() <= MediaView.MAX_PIXELS
                && (format != MediaView.Format.WEBP || attachment.frames() == 1));
    }

    private static MediaView.Format format(MediaAttachment attachment) {
        return switch (attachment.mimeType()) {
            case "image/png" -> MediaView.Format.PNG;
            case "image/jpeg" -> MediaView.Format.JPEG;
            case "image/webp" -> MediaView.Format.WEBP;
            case "image/gif" -> MediaView.Format.GIF;
            case "audio/wav" -> MediaView.Format.WAV;
            case "application/octet-stream" -> MediaView.Format.FILE;
            default -> null;
        };
    }

    private static String fallback(String supplied) {
        if (supplied == null || supplied.isBlank()) return "Image";
        if (supplied.length() <= 192) return supplied;
        int end = Character.isHighSurrogate(supplied.charAt(191)) ? 191 : 192;
        return supplied.substring(0, end);
    }
}
