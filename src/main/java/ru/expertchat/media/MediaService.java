package ru.expertchat.media;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.function.Predicate;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Async attachment vault, sticker catalog and authenticated HTTP transfer endpoint. */
public final class MediaService implements AutoCloseable {
    private static final String HTTP_PATH = "/expertchat/media/";
    private static final HexFormat HEX = HexFormat.of();
    private static final String TOKEN_PREFIX = "Bearer ";
    private static final long RATE_WINDOW_SECONDS = 60;
    private static final int STICKER_CATALOG_PAGE_PACKS = 2;

    private final MediaSettings settings;
    private final Access access;
    private final Logger logger;
    private final MediaStore store;
    private final MediaInspector inspector;
    private final StickerPacks stickers;
    private final ExecutorService queue;
    private final ExecutorService httpWorkers;
    private final ScheduledExecutorService clock;
    private final SecureRandom random = new SecureRandom();
    private final Object ticketLock = new Object();
    private final Map<String, Ticket> tickets = new HashMap<>();
    private final Map<UUID, Rate> requests = new HashMap<>();
    private final Set<UUID> stickerCatalogRequests = new HashSet<>();
    private final Map<UUID, Transfer> transfers = new ConcurrentHashMap<>();
    private final Map<UUID, Map<UiScope, UiScope>> uiScopes = new ConcurrentHashMap<>();
    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();

    private volatile boolean ready;
    private volatile HttpServer http;

    public MediaService(Path pluginData, MediaSettings settings, Access access, Logger logger) {
        this.settings = Objects.requireNonNull(settings);
        this.access = Objects.requireNonNull(access);
        this.logger = Objects.requireNonNull(logger);
        store = new MediaStore(pluginData.resolve("media").resolve("attachments"), settings, logger);
        inspector = new MediaInspector(settings);
        stickers = new StickerPacks(pluginData, settings, store, inspector, logger);
        queue = pool("expertchat-media-store", 1, 128);
        httpWorkers = pool("expertchat-media-http", settings.workers(), settings.workers() * 2);
        clock = Executors.newSingleThreadScheduledExecutor(threadFactory("expertchat-media-watchdog"));
    }

    public CompletableFuture<Void> start() {
        if (!started.compareAndSet(false, true)) return CompletableFuture.failedFuture(new IllegalStateException("Media already started"));
        return submit(false, () -> {
            store.open();
            stickers.reload();
            store.expire(Instant.now(), stickers::catalogExists);
            if (settings.enabled()) {
                try {
                    HttpServer server = HttpServer.create(new InetSocketAddress(settings.bind(), settings.port()), settings.workers() * 4);
                    server.createContext(HTTP_PATH, this::handle);
                    server.setExecutor(httpWorkers);
                    synchronized (this) {
                        if (closed.get()) {
                            server.stop(0);
                            throw new IOException("Media shut down during startup");
                        }
                        server.start();
                        http = server;
                    }
                } catch (IOException ex) {
                    if (closed.get()) throw ex;
                    logger.log(Level.WARNING, "Could not start ExpertChat media HTTP listener", ex);
                }
            }
            ready = true;
            clock.scheduleAtFixedRate(this::clean, 30, 30, TimeUnit.SECONDS);
            return null;
        });
    }

    public boolean available() {
        return ready && !closed.get();
    }

    public String httpsPin() {
        String fragment = settings.publicBase().getRawFragment();
        return fragment == null ? "" : fragment.substring("spki-".length());
    }

    public boolean httpAvailable() {
        return available() && http != null;
    }

    public CompletableFuture<Optional<Grant>> issueUpload(UUID player, MediaKind kind) {
        return submit(() -> {
            if (!httpAvailable() || !allowed(() -> access.mayUpload(player, kind))) return Optional.empty();
            return issue(Ticket.upload(player, UUID.randomUUID(), Set.of(kind), settings.maxFileBytes(), null, expiry()));
        });
    }

    public CompletableFuture<Optional<Grant>> issueDownload(UUID viewer, UUID mediaId) {
        return submit(() -> {
            if (!httpAvailable() || readable(viewer, mediaId).isEmpty()) return Optional.empty();
            return issue(Ticket.download(viewer, mediaId, null, 1, expiry()));
        });
    }

    /** Keep the window and composer scopes independent. */
    public void openUiScope(UUID player, UiScope scope) {
        Objects.requireNonNull(scope);
        synchronized (ticketLock) {
            if (closed.get()) return;
            var current = uiScopes.getOrDefault(player, Map.of());
            if (current.containsKey(scope) || current.size() >= 4) return;
            Map<UiScope, UiScope> next = new HashMap<>(current);
            next.put(scope, new UiScope(scope.session(), UUID.randomUUID().toString()));
            uiScopes.put(player, Map.copyOf(next));
        }
    }

    /** Scope comparison keeps a previous window's close callback from revoking a newer window. */
    public void closeUiScope(UUID player, UiScope scope) {
        UiScope revoked;
        synchronized (ticketLock) {
            var current = uiScopes.get(player);
            if (current == null) return;
            revoked = current.get(scope);
            if (revoked == null) return;
            if (current.size() == 1) {
                uiScopes.remove(player);
            } else {
                Map<UiScope, UiScope> next = new HashMap<>(current);
                next.remove(scope);
                uiScopes.put(player, Map.copyOf(next));
            }
        }
        revokeUiTransfers(player, revoked);
    }

    public void closeUiScopes(UUID player) {
        Map<UiScope, UiScope> revoked;
        synchronized (ticketLock) {
            revoked = uiScopes.remove(player);
        }
        if (revoked != null) revoked.values().forEach(binding -> revokeUiTransfers(player, binding));
    }

    public CompletableFuture<Optional<Upload>> issueUiUpload(UUID player, UiScope scope, Set<MediaKind> formats, int maximumBytes) {
        Objects.requireNonNull(scope);
        Set<MediaKind> requested = Set.copyOf(formats);
        if (requested.isEmpty() || !Set.of(MediaKind.IMAGE, MediaKind.GIF, MediaKind.VOICE, MediaKind.FILE).containsAll(requested)
                || requested.contains(MediaKind.FILE) && requested.size() != 1 || maximumBytes < 1) {
            return CompletableFuture.completedFuture(Optional.empty());
        }
        UiScope binding = boundScope(player, scope);
        if (binding == null) return CompletableFuture.completedFuture(Optional.empty());
        return submit(() -> {
            if (!httpAvailable() || !scopeLive(player, binding)) return Optional.empty();
            Set<MediaKind> permitted = requested.stream().filter(kind -> allowed(() -> access.mayUpload(player, kind)))
                    .collect(java.util.stream.Collectors.toUnmodifiableSet());
            if (permitted.isEmpty()) return Optional.empty();
            int limit = Math.min(maximumBytes, settings.maxFileBytes());
            return issue(Ticket.upload(player, UUID.randomUUID(), permitted, limit, binding, expiry()))
                    .map(grant -> new Upload(permitted, limit, grant));
        });
    }

    public CompletableFuture<Optional<Delivery>> issueUiDownload(UUID player, UiScope scope, UUID mediaId) {
        return issueUiDownload(player, scope, mediaId, attachment -> true);
    }

    public CompletableFuture<Optional<Delivery>> issueUiDownload(UUID player, UiScope scope, UUID mediaId,
                                                                 Predicate<MediaAttachment> compatible) {
        Objects.requireNonNull(scope);
        Objects.requireNonNull(compatible);
        UiScope binding = boundScope(player, scope);
        if (binding == null) return CompletableFuture.completedFuture(Optional.empty());
        return submit(() -> {
            if (!httpAvailable() || !scopeLive(player, binding)) return Optional.empty();
            var entry = readable(player, mediaId, binding).orElse(null);
            if (entry == null || !compatible.test(entry.attachment())) return Optional.empty();
            return issue(Ticket.download(player, mediaId, binding, 4, expiry())).map(grant -> new Delivery(entry.attachment(), grant));
        });
    }

    public CompletableFuture<Optional<MediaAttachment>> pendingAttachment(UUID owner, UUID mediaId) {
        return submit(() -> pending(owner, mediaId, null).map(MediaStore.Entry::attachment));
    }

    public CompletableFuture<Optional<Delivery>> issueDraftPreview(UUID owner, UiScope scope, UUID id) {
        UiScope binding = boundScope(owner, Objects.requireNonNull(scope));
        if (binding == null) return CompletableFuture.completedFuture(Optional.empty());
        return submit(() -> pending(owner, id, binding).filter(entry -> entry.attachment().kind() == MediaKind.IMAGE
                || entry.attachment().kind() == MediaKind.GIF).flatMap(entry -> issue(Ticket.draftPreview(owner, id, binding, expiry()))
                .map(grant -> new Delivery(entry.attachment(), grant))));
    }

    public CompletableFuture<Optional<MediaAttachment>> pendingUiAttachment(UUID owner, UiScope scope, UUID mediaId) {
        UiScope binding = boundScope(owner, Objects.requireNonNull(scope));
        if (binding == null) return CompletableFuture.completedFuture(Optional.empty());
        return submit(() -> pending(owner, mediaId, binding).map(MediaStore.Entry::attachment));
    }

    public CompletableFuture<Boolean> discardUiAttachment(UUID owner, UiScope scope, UUID mediaId) {
        UiScope binding = boundScope(owner, Objects.requireNonNull(scope));
        if (binding == null) return CompletableFuture.completedFuture(false);
        return submit(() -> pending(owner, mediaId, binding).isPresent() && store.cancel(owner, mediaId));
    }

    /** Reserve after all message policies pass. Activate before making the attachment visible in a committed message. */
    public CompletableFuture<Optional<MediaAttachment>> reserveAttachment(UUID owner, UUID mediaId, UUID messageId) {
        return reserveAttachment(owner, null, mediaId, messageId);
    }

    public CompletableFuture<Optional<MediaAttachment>> reserveUiAttachment(UUID owner, UiScope scope, UUID mediaId, UUID messageId) {
        UiScope binding = boundScope(owner, Objects.requireNonNull(scope));
        return binding == null ? CompletableFuture.completedFuture(Optional.empty()) : reserveAttachment(owner, binding, mediaId, messageId);
    }

    private CompletableFuture<Optional<MediaAttachment>> reserveAttachment(UUID owner, UiScope scope, UUID mediaId, UUID messageId) {
        return submit(() -> {
            var entry = pending(owner, mediaId, scope).orElse(null);
            if (entry == null || !allowed(() -> access.mayUpload(owner, entry.attachment().kind()))) return Optional.empty();
            return scopeLive(owner, scope) ? store.reserve(owner, mediaId, messageId) : Optional.empty();
        });
    }

    public CompletableFuture<Boolean> activateAttachment(UUID mediaId, UUID messageId) {
        return submit(() -> store.activate(mediaId, messageId));
    }

    /** A failed publication before activation may release the upload for another attempt. */
    public CompletableFuture<Void> releaseAttachment(UUID mediaId, UUID messageId) {
        return submit(() -> {
            store.release(mediaId, messageId);
            return null;
        });
    }

    public CompletableFuture<Void> restoreUiDraft(List<UUID> attachments, UUID messageId) {
        return submit(() -> {
            for (UUID id : attachments) store.restoreDraft(id, messageId);
            return null;
        });
    }

    public CompletableFuture<Void> removeMessage(UUID messageId) {
        return submit(() -> {
            store.removeMessage(messageId);
            return null;
        });
    }

    /** Administrative recovery hook for trusted callers; authorize the operator before invoking it. */
    public CompletableFuture<Eviction> evictOwner(UUID owner) {
        Objects.requireNonNull(owner);
        return submit(() -> {
            List<Transfer> revoked;
            synchronized (ticketLock) {
                tickets.values().removeIf(ticket -> owner.equals(ticket.player()));
                requests.remove(owner);
                uiScopes.remove(owner);
                revoked = transfers.values().stream().filter(transfer -> owner.equals(transfer.player())).toList();
                revoked.forEach(transfer -> transfer.cancelled().set(true));
            }
            revoked.forEach(transfer -> transfer.exchange().close());
            int packsRemoved = stickers.evictOwner(owner);
            int attachmentsRemoved = store.evictOwner(owner);
            return new Eviction(attachmentsRemoved, packsRemoved);
        });
    }

    public CompletableFuture<Boolean> cancelUpload(UUID player, UUID mediaId) {
        return submit(() -> {
            boolean revoked;
            Transfer transfer;
            synchronized (ticketLock) {
                revoked = tickets.values().removeIf(ticket -> ticket.operation() == Operation.UPLOAD
                        && ticket.id().equals(mediaId) && ticket.player().equals(player));
                transfer = transfers.get(mediaId);
            }
            if (transfer != null && transfer.player().equals(player)) {
                synchronized (transfer) {
                    transfer.cancelled().set(true);
                }
                transfer.exchange().close();
            }
            return store.cancel(player, mediaId) || revoked || transfer != null && transfer.player().equals(player);
        });
    }

    public CompletableFuture<List<StickerPacks.Pack>> stickerCatalog(UUID viewer) {
        return stickerCatalog(viewer, 1).thenApply(StickerCatalogPage::packs);
    }

    public CompletableFuture<StickerCatalogPage> stickerCatalog(UUID viewer, int page) {
        Objects.requireNonNull(viewer);
        if (page < 1) return CompletableFuture.failedFuture(new IllegalArgumentException("Sticker catalog page must be positive"));
        if (!available()) return CompletableFuture.failedFuture(new IllegalStateException("Media service unavailable"));
        if (!beginStickerCatalog(viewer)) return CompletableFuture.completedFuture(StickerCatalogPage.rejected(page));
        return submit(() -> stickerCatalogPage(viewer, page)).whenComplete((result, error) -> endStickerCatalog(viewer));
    }

    public CompletableFuture<Optional<Grant>> issueStickerPreview(UUID viewer, String packId, String stickerId) {
        return submit(() -> {
            if (!httpAvailable()) return Optional.empty();
            var asset = usableSticker(viewer, packId, stickerId).orElse(null);
            if (asset == null) return Optional.empty();
            return issue(Ticket.preview(viewer, asset.sticker().media().id(), packId, stickerId, expiry()));
        });
    }

    public CompletableFuture<Optional<MediaAttachment>> stageServerSticker(UUID player, String packId, String stickerId) {
        return stageSticker(player, null, packId, stickerId);
    }

    public CompletableFuture<Optional<MediaAttachment>> stageUiSticker(UUID player, UiScope scope, String packId, String stickerId) {
        UiScope binding = boundScope(player, Objects.requireNonNull(scope));
        return binding == null ? CompletableFuture.completedFuture(Optional.empty()) : stageSticker(player, binding, packId, stickerId);
    }

    private CompletableFuture<Optional<MediaAttachment>> stageSticker(UUID player, UiScope scope, String packId, String stickerId) {
        return submit(() -> {
            synchronized (ticketLock) {
                if (!scopeLive(player, scope) || !admit(player, Instant.now())) return Optional.empty();
            }
            var asset = usableSticker(player, packId, stickerId).orElse(null);
            if (asset == null || !allowed(() -> access.mayUpload(player, MediaKind.STICKER))) return Optional.empty();
            byte[] content = verifiedBytes(asset.path(), asset.sticker().media());
            var slot = store.begin(UUID.randomUUID(), player, content.length).orElse(null);
            if (slot == null) return Optional.empty();
            try {
                Files.write(slot.path(), content, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
                MediaAttachment metadata = asset.sticker().media();
                MediaAttachment copy = new MediaAttachment(slot.id(), MediaKind.STICKER, metadata.mimeType(), metadata.size(),
                        metadata.width(), metadata.height(), metadata.frames(), metadata.durationMillis(), metadata.sha256(),
                        Instant.now().plus(settings.pendingTtl()));
                if (!scopeLive(player, scope)) return Optional.empty();
                store.complete(slot, copy, new MediaStore.StickerSource(packId, stickerId, asset.owner(), metadata.id()), scope);
                return Optional.of(copy);
            } finally {
                store.fail(slot);
            }
        });
    }

    public CompletableFuture<StickerPacks.Pack> publishStickerPack(UUID player, StickerPacks.PackDraft pack) {
        return submit(() -> {
            if (!allowed(() -> access.mayUpload(player, MediaKind.STICKER))) throw new IOException("Sticker publication denied");
            return stickers.publish(player, pack);
        });
    }

    public CompletableFuture<Boolean> removeStickerPack(UUID owner, String packId) {
        return submit(() -> stickers.remove(owner, packId));
    }

    /** Administrative operation. Its caller is responsible for authenticating the moderator. */
    public CompletableFuture<Boolean> blockSticker(String packOrStickerId, boolean blocked) {
        return submit(() -> stickers.block(packOrStickerId, blocked));
    }

    public CompletableFuture<Void> reloadStickers() {
        return submit(() -> {
            stickers.reload();
            return null;
        });
    }

    public CompletableFuture<StickerPacks.StickerProfile> stickerProfile(UUID player) {
        return submit(() -> stickers.profile(player));
    }

    public CompletableFuture<StickerPacks.StickerProfile> installStickerPack(UUID player, String packId, boolean add) {
        return submit(() -> {
            if (add) {
                var pack = stickers.pack(packId).orElse(null);
                if (pack == null || !allowed(() -> access.mayUseSticker(player, pack))) return stickers.profile(player);
            }
            return stickers.profile(player, profile -> new StickerPacks.StickerProfile(
                    StickerPacks.moveFirst(profile.installed(), packId, add, 64), profile.favorites(), profile.recent()));
        });
    }

    public CompletableFuture<StickerPacks.StickerProfile> favoriteSticker(UUID player, String packId, String stickerId, boolean add) {
        return submit(() -> {
            if (add && usableSticker(player, packId, stickerId).isEmpty()) return stickers.profile(player);
            return stickers.profile(player, profile -> new StickerPacks.StickerProfile(profile.installed(),
                    StickerPacks.moveFirst(profile.favorites(), packId + "/" + stickerId, add, 64), profile.recent()));
        });
    }

    public CompletableFuture<StickerPacks.StickerProfile> recordStickerUsed(UUID player, String packId, String stickerId) {
        return submit(() -> {
            if (usableSticker(player, packId, stickerId).isEmpty()) return stickers.profile(player);
            return stickers.profile(player, profile -> new StickerPacks.StickerProfile(profile.installed(), profile.favorites(),
                    StickerPacks.moveFirst(profile.recent(), packId + "/" + stickerId, true, 30)));
        });
    }

    private Optional<MediaStore.Entry> pending(UUID player, UUID id, UiScope scope) {
        if (!scopeLive(player, scope)) return Optional.empty();
        return store.pending(player, id).filter(entry -> Objects.equals(scope, entry.uiScope()))
                .filter(entry -> allowedStickerReference(player, entry));
    }

    private boolean scopeLive(UUID player, UiScope scope) {
        return scope == null || requestedScope(player, scope) != null;
    }

    private UiScope boundScope(UUID player, UiScope requested) {
        return uiScopes.getOrDefault(player, Map.of()).get(requested);
    }

    private UiScope requestedScope(UUID player, UiScope binding) {
        for (var active : uiScopes.getOrDefault(player, Map.of()).entrySet()) {
            if (active.getValue().equals(binding)) return active.getKey();
        }
        return null;
    }

    private void revokeUiTransfers(UUID player, UiScope scope) {
        synchronized (ticketLock) {
            tickets.values().removeIf(ticket -> player.equals(ticket.player()) && scope.equals(ticket.uiScope()));
        }
        transfers.values().stream().filter(transfer -> player.equals(transfer.player()) && scope.equals(transfer.uiScope())).forEach(transfer -> {
            transfer.cancelled().set(true);
            try {
                clock.execute(transfer.exchange()::close);
            } catch (RejectedExecutionException ignored) {
                // The HTTP listener is already shutting down.
            }
        });
    }

    private Optional<StickerPacks.Asset> usableSticker(UUID player, String packId, String stickerId) {
        var pack = stickers.pack(packId).orElse(null);
        if (pack == null || !allowed(() -> access.mayUseSticker(player, pack))) return Optional.empty();
        return stickers.asset(packId, stickerId);
    }

    private Optional<MediaStore.Entry> readable(UUID player, UUID id) {
        return readable(player, id, null);
    }

    private Optional<MediaStore.Entry> readable(UUID player, UUID id, UiScope binding) {
        UiScope requested = binding == null ? null : requestedScope(player, binding);
        if (binding != null && requested == null) return Optional.empty();
        var entry = store.active(id).orElse(null);
        if (entry == null || !allowedStickerReference(player, entry)) return Optional.empty();
        boolean canRead = requested == null ? allowed(() -> access.mayRead(player, entry.messageId(), entry.attachment()))
                : allowed(() -> access.mayReadUi(player, requested, entry.messageId(), entry.attachment()));
        if (!canRead || !scopeLive(player, binding)) return Optional.empty();
        return store.active(id).filter(current -> current.equals(entry));
    }

    private boolean allowedStickerReference(UUID player, MediaStore.Entry entry) {
        var source = entry.stickerSource();
        if (source == null) return true;
        var asset = usableSticker(player, source.packId(), source.stickerId()).orElse(null);
        if (asset == null || !sameSticker(entry.attachment(), asset.sticker().media())) return false;
        return source.mediaId() == null || source.mediaId().equals(asset.sticker().media().id())
                && Objects.equals(source.owner(), asset.owner());
    }

    private static boolean sameSticker(MediaAttachment stored, MediaAttachment current) {
        return stored.kind() == current.kind() && stored.mimeType().equals(current.mimeType())
                && stored.size() == current.size() && stored.width() == current.width() && stored.height() == current.height()
                && stored.frames() == current.frames() && stored.durationMillis() == current.durationMillis()
                && stored.sha256().equals(current.sha256());
    }

    private StickerCatalogPage stickerCatalogPage(UUID viewer, int page) {
        long offset = (long) (page - 1) * STICKER_CATALOG_PAGE_PACKS;
        StickerPacks.CatalogPage catalog = stickers.snapshot(offset, STICKER_CATALOG_PAGE_PACKS);
        int pages = (catalog.totalPacks() + STICKER_CATALOG_PAGE_PACKS - 1) / STICKER_CATALOG_PAGE_PACKS;
        List<StickerPacks.Pack> candidates = catalog.packs();
        Set<String> permitted = allowedStickerPacks(viewer, candidates);
        return new StickerCatalogPage(candidates.stream().filter(pack -> permitted.contains(pack.id())).toList(), page, pages, true);
    }

    private boolean beginStickerCatalog(UUID viewer) {
        synchronized (ticketLock) {
            Instant now = Instant.now();
            trim(now);
            if (closed.get() || stickerCatalogRequests.contains(viewer) || !admit(viewer, now)) return false;
            stickerCatalogRequests.add(viewer);
            return true;
        }
    }

    private void endStickerCatalog(UUID viewer) {
        synchronized (ticketLock) {
            stickerCatalogRequests.remove(viewer);
        }
    }

    private Instant expiry() {
        return Instant.now().plus(settings.grantTtl());
    }

    private Optional<Grant> issue(Ticket ticket) {
        synchronized (ticketLock) {
            Instant now = Instant.now();
            trim(now);
            if (closed.get() || !scopeLive(ticket.player(), ticket.uiScope()) || tickets.size() >= settings.maxTickets()
                    || !admit(ticket.player(), now)) return Optional.empty();
            byte[] secret = new byte[32];
            random.nextBytes(secret);
            String bearer = Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
            tickets.put(hash(bearer), ticket);
            return Optional.of(new Grant(ticket.id(), settings.publicBase().resolve(HTTP_PATH + ticket.id()), bearer, ticket.expiresAt()));
        }
    }

    private boolean admit(UUID player, Instant now) {
        Rate rate = requests.get(player);
        if (rate == null) {
            if (requests.size() >= settings.maxTickets()) return false;
            rate = new Rate(now.plusSeconds(RATE_WINDOW_SECONDS), 0);
        } else if (!rate.expiresAt().isAfter(now)) {
            rate = new Rate(now.plusSeconds(RATE_WINDOW_SECONDS), 0);
        }
        if (rate.count() >= settings.requestsPerMinute()) return false;
        requests.put(player, new Rate(rate.expiresAt(), rate.count() + 1));
        return true;
    }

    private void trim(Instant now) {
        tickets.values().removeIf(ticket -> !ticket.expiresAt().isAfter(now));
        requests.values().removeIf(rate -> !rate.expiresAt().isAfter(now));
    }

    private void clean() {
        if (!available()) return;
        synchronized (ticketLock) {
            trim(Instant.now());
        }
        submit(() -> {
            store.expire(Instant.now(), stickers::catalogExists);
            return null;
        }).exceptionally(error -> {
            if (!closed.get()) logger.log(Level.WARNING, "Could not expire ExpertChat media", error);
            return null;
        });
    }

    private void handle(HttpExchange exchange) {
        var headers = exchange.getResponseHeaders();
        headers.set("Cache-Control", "no-store, private");
        headers.set("X-Content-Type-Options", "nosniff");
        headers.set("Content-Security-Policy", "default-src 'none'; sandbox");
        headers.set("Connection", "close");
        Transfer transfer = null;
        Ticket ticket = null;
        try (exchange) {
            long deadline = System.nanoTime() + settings.requestTimeout().toNanos();
            var timeout = clock.schedule(exchange::close, settings.requestTimeout().toMillis(), TimeUnit.MILLISECONDS);
            try {
                UUID id = requestId(exchange);
                if (id == null) {
                    status(exchange, 404);
                    return;
                }
                String method = exchange.getRequestMethod();
                if (!method.equals("POST") && !method.equals("GET")) {
                    headers.set("Allow", "GET, POST");
                    status(exchange, 405);
                    return;
                }
                List<String> authorization = exchange.getRequestHeaders().get("Authorization");
                if (authorization == null || authorization.size() != 1) {
                    status(exchange, 401);
                    return;
                }
                String auth = authorization.getFirst();
                if (auth.length() != TOKEN_PREFIX.length() + 43 || !auth.startsWith(TOKEN_PREFIX)) {
                    status(exchange, 401);
                    return;
                }
                synchronized (ticketLock) {
                    String key = hash(auth.substring(TOKEN_PREFIX.length()));
                    Ticket candidate = tickets.get(key);
                    if (candidate != null && id.equals(candidate.id()) && candidate.expiresAt().isAfter(Instant.now())
                            && scopeLive(candidate.player(), candidate.uiScope())
                            && method.equals(candidate.operation() == Operation.UPLOAD ? "POST" : "GET")) {
                        ticket = candidate;
                        if (ticket.uses().decrementAndGet() == 0) tickets.remove(key);
                        if (ticket.operation() == Operation.UPLOAD) {
                            transfer = new Transfer(ticket.player(), new AtomicBoolean(), exchange, deadline, ticket.uiScope());
                            transfers.put(ticket.id(), transfer);
                        }
                    }
                }
                if (ticket == null || !httpAvailable()) {
                    status(exchange, 401);
                    return;
                }
                switch (ticket.operation()) {
                    case UPLOAD -> upload(exchange, ticket, transfer);
                    case DOWNLOAD, DRAFT_PREVIEW -> download(exchange, ticket);
                    case PREVIEW -> preview(exchange, ticket);
                }
            } catch (IOException ex) {
                if (exchange.getResponseCode() < 0) status(exchange, 500);
                throw ex;
            } finally {
                timeout.cancel(false);
            }
        } catch (IOException | RejectedExecutionException ex) {
            logger.log(Level.FINE, "ExpertChat HTTP transfer ended", ex);
        } finally {
            if (ticket != null && transfer != null) transfers.remove(ticket.id(), transfer);
        }
    }

    private void upload(HttpExchange exchange, Ticket ticket, Transfer transfer) throws IOException {
        if (ticket.kinds().stream().noneMatch(kind -> allowed(() -> access.mayUpload(ticket.player(), kind))) || transfer.stopped()) {
            status(exchange, 403);
            return;
        }
        List<String> lengths = exchange.getRequestHeaders().get("Content-Length");
        if (lengths == null || lengths.size() != 1 || exchange.getRequestHeaders().containsKey("Transfer-Encoding")) {
            status(exchange, 411);
            return;
        }
        long length;
        try {
            length = Long.parseLong(lengths.getFirst());
        } catch (NumberFormatException ex) {
            status(exchange, 400);
            return;
        }
        boolean file = ticket.kinds().equals(Set.of(MediaKind.FILE));
        if (length < (file ? 1 : 12) || length > ticket.maximumBytes()) {
            status(exchange, 413);
            return;
        }
        String fileName = "";
        if (file) {
            fileName = uploadedFileName(exchange);
            if (fileName == null) {
                status(exchange, 422);
                return;
            }
        }
        var slot = store.begin(ticket.id(), ticket.player(), length).orElse(null);
        if (slot == null) {
            status(exchange, 429);
            return;
        }
        try {
            try (OutputStream output = Files.newOutputStream(slot.path(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                copy(exchange.getRequestBody(), output, length, transfer);
            }
            if (transfer.stopped() || closed.get()) {
                status(exchange, 410);
                return;
            }
            MediaAttachment attachment;
            try {
                MediaKind kind = file ? MediaKind.FILE : uploadKind(ticket, slot.path());
                if (!ticket.kinds().contains(kind)) {
                    status(exchange, 403);
                    return;
                }
                attachment = inspector.inspect(slot.path(), ticket.id(), kind, Instant.now().plus(settings.pendingTtl()), fileName);
            } catch (IOException ex) {
                status(exchange, 422);
                return;
            }
            if (!allowed(() -> access.mayUpload(ticket.player(), attachment.kind()))) {
                status(exchange, 403);
                return;
            }
            boolean cancelled;
            synchronized (transfer) {
                cancelled = transfer.stopped() || closed.get() || !scopeLive(ticket.player(), ticket.uiScope());
                if (!cancelled) store.complete(slot, attachment, null, ticket.uiScope());
            }
            if (cancelled) status(exchange, 410);
            else receipt(exchange, attachment.id());
        } finally {
            store.fail(slot);
        }
    }

    private static String uploadedFileName(HttpExchange exchange) {
        List<String> names = exchange.getRequestHeaders().get("X-Bridge-File-Name");
        if (names == null || names.size() != 1 || names.getFirst().length() > 640
                || !"application/octet-stream".equalsIgnoreCase(exchange.getRequestHeaders().getFirst("Content-Type"))) return null;
        try {
            byte[] bytes = java.util.Base64.getUrlDecoder().decode(names.getFirst());
            String decoded = StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString();
            return MediaAttachment.validFileName(decoded) ? decoded : null;
        } catch (IllegalArgumentException | java.nio.charset.CharacterCodingException invalid) {
            return null;
        }
    }

    private void download(HttpExchange exchange, Ticket ticket) throws IOException {
        var entry = downloadEntry(ticket).orElse(null);
        if (entry == null) {
            status(exchange, 404);
            return;
        }
        serve(exchange, store.path(ticket.id()), entry.attachment(), () -> ticket.expiresAt().isAfter(Instant.now())
                && downloadEntry(ticket).isPresent());
    }

    private Optional<MediaStore.Entry> downloadEntry(Ticket ticket) {
        return ticket.operation() == Operation.DRAFT_PREVIEW ? pending(ticket.player(), ticket.id(), ticket.uiScope())
                : readable(ticket.player(), ticket.id(), ticket.uiScope());
    }

    private static MediaKind uploadKind(Ticket ticket, Path path) throws IOException {
        if (ticket.uiScope() == null) return ticket.kinds().iterator().next();
        try (InputStream input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            byte[] header = input.readNBytes(12);
            if (MediaInspector.fourCC(header, 0, "GIF8")) return MediaKind.GIF;
            if (MediaInspector.fourCC(header, 0, "OggS") || MediaInspector.fourCC(header, 8, "WAVE"))
                return MediaKind.VOICE;
            return MediaKind.IMAGE;
        }
    }

    private void preview(HttpExchange exchange, Ticket ticket) throws IOException {
        var asset = usableSticker(ticket.player(), ticket.pack(), ticket.sticker()).orElse(null);
        if (asset == null || !ticket.id().equals(asset.sticker().media().id())) {
            status(exchange, 404);
            return;
        }
        serve(exchange, asset.path(), asset.sticker().media(), () -> usableSticker(ticket.player(), ticket.pack(), ticket.sticker())
                .filter(next -> next.sticker().media().equals(asset.sticker().media())).isPresent());
    }

    private void serve(HttpExchange exchange, Path path, MediaAttachment attachment, Supplier<Boolean> authorize) throws IOException {
        byte[] content;
        try {
            content = verifiedBytes(path, attachment);
        } catch (IOException ex) {
            status(exchange, 404);
            return;
        }
        if (!authorize.get()) {
            status(exchange, 404);
            return;
        }
        exchange.getResponseHeaders().set("Content-Type", attachment.mimeType());
        exchange.getResponseHeaders().set("Content-Disposition", "attachment");
        exchange.sendResponseHeaders(200, attachment.size());
        exchange.getResponseBody().write(content);
    }

    private byte[] verifiedBytes(Path path, MediaAttachment attachment) throws IOException {
        if (attachment.size() <= 0 || attachment.size() > settings.maxFileBytes() || !MediaStore.regular(path)) {
            throw new IOException("Attachment is not available");
        }
        try (InputStream input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes((int) attachment.size() + 1);
            if (bytes.length == attachment.size() && HEX.formatHex(digest(bytes)).equals(attachment.sha256())) return bytes;
        }
        throw new IOException("Attachment file changed");
    }

    private static void copy(InputStream input, OutputStream output, long remaining, Transfer transfer) throws IOException {
        byte[] buffer = new byte[8192];
        while (remaining > 0) {
            if (transfer.stopped()) throw new IOException("Upload cancelled");
            int read = input.read(buffer, 0, (int) Math.min(remaining, buffer.length));
            if (read < 0) throw new IOException("Upload interrupted");
            output.write(buffer, 0, read);
            remaining -= read;
        }
    }

    private static UUID requestId(HttpExchange exchange) {
        URI uri = exchange.getRequestURI();
        String path = uri.getRawPath();
        if (uri.getRawQuery() != null || path == null || !path.startsWith(HTTP_PATH) || path.length() != HTTP_PATH.length() + 36) return null;
        try {
            UUID id = UUID.fromString(path.substring(HTTP_PATH.length()));
            return path.equals(HTTP_PATH + id) ? id : null;
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private static void status(HttpExchange exchange, int code) throws IOException {
        exchange.sendResponseHeaders(code, -1);
    }

    private static void receipt(HttpExchange exchange, UUID id) throws IOException {
        byte[] response = id.toString().getBytes(StandardCharsets.US_ASCII);
        exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=us-ascii");
        exchange.sendResponseHeaders(201, response.length);
        exchange.getResponseBody().write(response);
    }

    private static String hash(String secret) {
        return HEX.formatHex(digest(secret.getBytes(StandardCharsets.US_ASCII)));
    }

    private static byte[] digest(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("Missing SHA-256", ex);
        }
    }

    private boolean allowed(Supplier<CompletionStage<Boolean>> check) {
        if (closed.get()) return false;
        try {
            return Boolean.TRUE.equals(check.get().toCompletableFuture().get(2, TimeUnit.SECONDS));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception ex) {
            logger.log(Level.FINE, "ExpertChat media access check rejected", ex);
            return false;
        }
    }

    private Set<String> allowedStickerPacks(UUID viewer, List<StickerPacks.Pack> packs) {
        if (closed.get() || packs.isEmpty()) return Set.of();
        try {
            Set<String> permitted = access.mayUseStickerPacks(viewer, packs).toCompletableFuture().get(2, TimeUnit.SECONDS);
            return permitted == null ? Set.of() : Set.copyOf(permitted);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return Set.of();
        } catch (Exception ex) {
            logger.log(Level.FINE, "ExpertChat sticker catalog access check rejected", ex);
            return Set.of();
        }
    }

    private <T> CompletableFuture<T> submit(IoTask<T> action) {
        return submit(true, action);
    }

    private <T> CompletableFuture<T> submit(boolean requireReady, IoTask<T> action) {
        CompletableFuture<T> result = new CompletableFuture<>();
        if (closed.get() || requireReady && !ready) return CompletableFuture.failedFuture(new IllegalStateException("Media service unavailable"));
        try {
            queue.execute(new StoreTask<>(action, result));
        } catch (RejectedExecutionException ex) {
            result.completeExceptionally(ex);
        }
        return result;
    }

    @Override
    public synchronized void close() {
        if (!closed.compareAndSet(false, true)) return;
        ready = false;
        uiScopes.clear();
        synchronized (ticketLock) {
            tickets.clear();
            requests.clear();
            stickerCatalogRequests.clear();
            transfers.values().forEach(transfer -> transfer.cancelled().set(true));
        }
        var listener = http;
        http = null;
        if (listener != null) listener.stop(0);
        clock.shutdownNow();
        httpWorkers.shutdownNow();
        for (Runnable pending : queue.shutdownNow()) {
            if (pending instanceof StoreTask<?> task) task.result().completeExceptionally(new IllegalStateException("Media service stopped"));
        }
    }

    private static ExecutorService pool(String name, int workers, int capacity) {
        return new ThreadPoolExecutor(workers, workers, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(capacity), threadFactory(name));
    }

    private static ThreadFactory threadFactory(String name) {
        AtomicInteger sequence = new AtomicInteger(1);
        return runnable -> {
            Thread thread = new Thread(runnable, name + "-" + sequence.getAndIncrement());
            thread.setDaemon(true);
            return thread;
        };
    }

    public record Grant(UUID mediaId, URI url, String bearer, Instant expiresAt) {
        @Override
        public String toString() {
            return "Grant[mediaId=" + mediaId + ", expiresAt=" + expiresAt + "]";
        }
    }

    public record UiScope(UUID session, String scope) {
        public UiScope {
            Objects.requireNonNull(session);
            if (scope == null || !scope.matches("[A-Za-z0-9_~-][A-Za-z0-9_.~-]{0,95}")) {
                throw new IllegalArgumentException("Invalid media UI scope");
            }
        }
    }

    public record Upload(Set<MediaKind> kinds, int maximumBytes, Grant grant) {
        public Upload { kinds = Set.copyOf(kinds); }
    }

    public record Delivery(MediaAttachment attachment, Grant grant) { }

    public record StickerCatalogPage(List<StickerPacks.Pack> packs, int page, int pages, boolean admitted) {
        public StickerCatalogPage {
            packs = List.copyOf(packs);
            if (page < 1 || pages < 0) throw new IllegalArgumentException("Invalid sticker catalog page");
        }

        private static StickerCatalogPage rejected(int page) {
            return new StickerCatalogPage(List.of(), page, 0, false);
        }
    }

    public record Eviction(int attachments, int packs) { }

    /** Callbacks are invoked on media workers. Complete after any required Bukkit work on the correct scheduler. */
    public interface Access {
        CompletionStage<Boolean> mayUpload(UUID player, MediaKind kind);
        CompletionStage<Boolean> mayRead(UUID player, UUID messageId, MediaAttachment attachment);

        default CompletionStage<Boolean> mayReadUi(UUID player, UiScope scope, UUID messageId, MediaAttachment attachment) {
            return mayRead(player, messageId, attachment);
        }

        default CompletionStage<Boolean> mayUseSticker(UUID player, StickerPacks.Pack pack) {
            return CompletableFuture.completedFuture(pack.permission().isEmpty());
        }

        default CompletionStage<Set<String>> mayUseStickerPacks(UUID player, List<StickerPacks.Pack> packs) {
            List<CompletableFuture<Boolean>> checks = packs.stream()
                    .map(pack -> mayUseSticker(player, pack).toCompletableFuture()).toList();
            return CompletableFuture.allOf(checks.toArray(CompletableFuture[]::new)).thenApply(ignored -> {
                Set<String> permitted = new HashSet<>();
                for (int index = 0; index < packs.size(); index++) {
                    if (Boolean.TRUE.equals(checks.get(index).join())) permitted.add(packs.get(index).id());
                }
                return Set.copyOf(permitted);
            });
        }
    }

    private enum Operation { UPLOAD, DOWNLOAD, PREVIEW, DRAFT_PREVIEW }
    private record Ticket(UUID player, UUID id, Set<MediaKind> kinds, int maximumBytes, Operation operation,
                          String pack, String sticker, UiScope uiScope, Instant expiresAt, AtomicInteger uses) {
        static Ticket upload(UUID player, UUID id, Set<MediaKind> kinds, int limit, UiScope scope, Instant expiresAt) {
            return new Ticket(player, id, kinds, limit, Operation.UPLOAD, null, null, scope, expiresAt, new AtomicInteger(1));
        }

        static Ticket download(UUID player, UUID id, UiScope scope, int uses, Instant expiresAt) {
            return new Ticket(player, id, Set.of(), 0, Operation.DOWNLOAD, null, null, scope, expiresAt, new AtomicInteger(uses));
        }

        static Ticket preview(UUID player, UUID id, String pack, String sticker, Instant expiresAt) {
            return new Ticket(player, id, Set.of(), 0, Operation.PREVIEW, pack, sticker, null, expiresAt, new AtomicInteger(1));
        }

        static Ticket draftPreview(UUID owner, UUID id, UiScope scope, Instant expiresAt) {
            return new Ticket(owner, id, Set.of(), 0, Operation.DRAFT_PREVIEW, null, null, scope, expiresAt, new AtomicInteger(3));
        }
    }
    private record Rate(Instant expiresAt, int count) { }
    private record Transfer(UUID player, AtomicBoolean cancelled, HttpExchange exchange, long deadline, UiScope uiScope) {
        boolean stopped() {
            return cancelled.get() || System.nanoTime() - deadline >= 0;
        }
    }

    @FunctionalInterface
    private interface IoTask<T> {
        T run() throws IOException;
    }

    private record StoreTask<T>(IoTask<T> action, CompletableFuture<T> result) implements Runnable {
        @Override
        public void run() {
            try {
                result.complete(action.run());
            } catch (IOException | RuntimeException ex) {
                result.completeExceptionally(ex);
            }
        }
    }
}
