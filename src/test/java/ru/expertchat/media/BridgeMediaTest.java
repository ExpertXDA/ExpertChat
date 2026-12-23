package ru.expertchat.media;

import dev.expertbridge.api.AttachmentInput;
import dev.expertbridge.api.MediaView;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.expertchat.bridge.Dev38Media;

import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class BridgeMediaTest {
    @TempDir Path data;

    @Test
    void bridgeCanStageDisplayAndSaveWhileTheServerRechecksAccess() throws Exception {
        int port = freePort();
        UUID player = UUID.randomUUID();
        UUID other = UUID.randomUUID();
        UUID message = UUID.randomUUID();
        AtomicBoolean read = new AtomicBoolean(true);
        var policy = policy(player, read, new AtomicBoolean(true));
        try (var media = start(port, policy); var client = HttpClient.newHttpClient()) {
            byte[] png = image("sparkle.png");
            var ui = new Dev38Media(media, id -> false);
            var scope = new MediaService.UiScope(UUID.randomUUID(), "global");
            var composer = new MediaService.UiScope(UUID.randomUUID(), "composer");
            ui.open(player, scope);
            ui.open(player, composer);
            ui.open(other, scope);

            var input = result(ui.input(player, scope, true, true)).orElseThrow();
            assertEquals(URI.create("https://chat.example.org"), input.origin());
            assertEquals(Set.of(MediaView.Format.PNG, MediaView.Format.JPEG, MediaView.Format.WEBP, MediaView.Format.GIF), input.formats());
            var response = upload(client, port, input.path(), input.bearer(), MediaView.Format.PNG.mime(), png);
            assertEquals(201, response.statusCode());
            assertTrue(response.headers().firstValue("Content-Type").orElseThrow().startsWith("text/plain"));
            String receipt = new String(response.body(), StandardCharsets.US_ASCII);
            assertTrue(AttachmentInput.validId(receipt));
            UUID mediaId = UUID.fromString(receipt);
            assertTrue(result(ui.pending(player, scope, mediaId)));
            assertFalse(result(ui.pending(other, scope, mediaId)));
            assertTrue(result(media.reserveAttachment(player, mediaId, message)).isEmpty());
            assertTrue(result(media.reserveUiAttachment(player, new MediaService.UiScope(scope.session(), "local"), mediaId, message)).isEmpty());
            assertTrue(result(media.reserveUiAttachment(player, scope, mediaId, message)).isPresent());
            assertTrue(result(media.activateAttachment(mediaId, message)));
            assertTrue(result(ui.view(other, scope, mediaId, "Image", false)).isEmpty());

            var view = result(ui.view(player, scope, mediaId, "Image", false)).orElseThrow();
            var ref = view.content();
            assertEquals(mediaId.toString(), ref.id());
            assertEquals(MediaView.Format.PNG, ref.format());
            assertEquals(png.length, ref.bytes());
            assertEquals(96, ref.width());
            assertEquals(96, ref.height());
            assertArrayEquals(png, download(client, port, ref.path(), ref.bearer()).body());
            assertArrayEquals(png, download(client, port, ref.path(), ref.bearer()).body());
            var live = result(ui.view(player, composer, mediaId, "Image", false)).orElseThrow().content();
            read.set(false);
            assertEquals(404, download(client, port, ref.path(), ref.bearer()).statusCode());
            assertArrayEquals(png, download(client, port, live.path(), live.bearer()).body());
            read.set(true);
            ui.close(player, scope);
            assertEquals(401, download(client, port, ref.path(), ref.bearer()).statusCode());
            assertArrayEquals(png, download(client, port, live.path(), live.bearer()).body());
            ui.closeAll(player);
            assertEquals(401, download(client, port, live.path(), live.bearer()).statusCode());
        }
    }

    @Test
    void stageAndLeaseCannotEscapeTheScopeOrFormatPolicy() throws Exception {
        int port = freePort();
        UUID player = UUID.randomUUID();
        var allowGif = new AtomicBoolean(false);
        try (var media = start(port, policy(player, new AtomicBoolean(true), allowGif)); var client = HttpClient.newHttpClient()) {
            byte[] gifBytes = image("pulse.gif");
            byte[] png = image("sparkle.png");
            var ui = new Dev38Media(media, id -> false);
            var scope = new MediaService.UiScope(UUID.randomUUID(), "global");
            assertTrue(result(ui.input(player, scope, true, true)).isEmpty());
            ui.open(player, scope);

            var imageOnly = result(ui.input(player, scope, true, true)).orElseThrow();
            assertFalse(imageOnly.formats().contains(MediaView.Format.GIF));
            assertEquals(403, upload(client, port, imageOnly.path(), imageOnly.bearer(), "image/png", gifBytes).statusCode());
            allowGif.set(true);
            var input = result(ui.input(player, scope, true, true)).orElseThrow();
            var response = upload(client, port, input.path(), input.bearer(), "image/png", gifBytes);
            assertEquals(201, response.statusCode());
            UUID id = UUID.fromString(new String(response.body(), StandardCharsets.US_ASCII));
            assertEquals(MediaKind.GIF, result(media.pendingUiAttachment(player, scope, id)).orElseThrow().kind());

            var old = result(ui.input(player, scope, true, false)).orElseThrow();
            ui.close(player, scope);
            ui.open(player, new MediaService.UiScope(scope.session(), "local"));
            assertEquals(401, upload(client, port, old.path(), old.bearer(), "image/png", png).statusCode());
            assertFalse(result(ui.pending(player, scope, id)));
            ui.open(player, scope);
            assertFalse(result(ui.pending(player, scope, id)));

            var legacy = result(media.issueUpload(player, MediaKind.IMAGE)).orElseThrow();
            assertEquals(201, upload(client, port, legacy.url().getRawPath(), legacy.bearer(), "image/png", png).statusCode());
            UUID message = UUID.randomUUID();
            assertTrue(result(media.reserveAttachment(player, legacy.mediaId(), message)).isPresent());
            assertTrue(result(media.activateAttachment(legacy.mediaId(), message)));
            var fetch = result(media.issueDownload(player, legacy.mediaId())).orElseThrow();
            assertArrayEquals(png, download(client, port, fetch.url().getRawPath(), fetch.bearer()).body());
            assertEquals(401, download(client, port, fetch.url().getRawPath(), fetch.bearer()).statusCode());
        }
    }

    @Test
    void existingPublishedPhotoSurvivesItsOldExpiryAndIsRemovedWithItsMessage() throws Exception {
        UUID player = UUID.randomUUID();
        UUID message = UUID.randomUUID();
        var access = policy(player, new AtomicBoolean(true), new AtomicBoolean(true));
        byte[] png = image("sparkle.png");
        UUID id;
        int uploadPort = freePort();
        try (var media = start(uploadPort, access); var client = HttpClient.newHttpClient()) {
            var grant = result(media.issueUpload(player, MediaKind.IMAGE)).orElseThrow();
            id = grant.mediaId();
            assertEquals(201, upload(client, uploadPort, grant.url().getRawPath(), grant.bearer(), "image/png", png).statusCode());
            assertTrue(result(media.reserveAttachment(player, id, message)).isPresent());
            assertTrue(result(media.activateAttachment(id, message)));
        }

        Path record = data.resolve("media").resolve("attachments").resolve(id + ".properties");
        var metadata = new Properties();
        try (var input = Files.newInputStream(record)) { metadata.load(input); }
        metadata.setProperty("expires", "1");
        try (var output = Files.newOutputStream(record)) { metadata.store(output, null); }

        int downloadPort = freePort();
        try (var media = start(downloadPort, access); var client = HttpClient.newHttpClient()) {
            var grant = result(media.issueDownload(player, id)).orElseThrow();
            assertArrayEquals(png, download(client, downloadPort, grant.url().getRawPath(), grant.bearer()).body());
            result(media.removeMessage(message));
            assertTrue(result(media.issueDownload(player, id)).isEmpty());
            assertFalse(Files.exists(record));
        }
    }

    @Test
    void fileNameAndBytesSurviveRestartAndRevokedReadersCannotDownload() throws Exception {
        UUID author = UUID.randomUUID();
        UUID message = UUID.randomUUID();
        var scope = new MediaService.UiScope(UUID.randomUUID(), "global");
        var read = new AtomicBoolean(true);
        var access = policy(author, read, new AtomicBoolean(true));
        byte[] content = "Aurora\n".getBytes(StandardCharsets.UTF_8);
        String title = "Список блоков.txt";
        UUID id;
        int first = freePort();
        try (var media = start(first, access); var client = HttpClient.newHttpClient()) {
            media.openUiScope(author, scope);
            var invalid = result(media.issueUiUpload(author, scope, Set.of(MediaKind.FILE), 100)).orElseThrow().grant();
            assertEquals(422, uploadFile(client, first, invalid, "../escape.txt", content).statusCode());
            var grant = result(media.issueUiUpload(author, scope, Set.of(MediaKind.FILE), 100)).orElseThrow().grant();
            assertEquals(201, uploadFile(client, first, grant, title, content).statusCode());
            id = grant.mediaId();
            assertEquals(title, result(media.reserveUiAttachment(author, scope, id, message)).orElseThrow().fileName());
            assertTrue(result(media.activateAttachment(id, message)));
        }
        int second = freePort();
        try (var media = start(second, access); var client = HttpClient.newHttpClient()) {
            media.openUiScope(author, scope);
            var delivery = result(media.issueUiDownload(author, scope, id, file -> file.kind() == MediaKind.FILE)).orElseThrow();
            assertEquals(title, delivery.attachment().fileName());
            var grant = delivery.grant();
            var download = download(client, second, grant.url().getRawPath(), grant.bearer());
            assertEquals("application/octet-stream", download.headers().firstValue("Content-Type").orElseThrow());
            assertEquals("attachment", download.headers().firstValue("Content-Disposition").orElseThrow());
            assertArrayEquals(content, download.body());
            read.set(false);
            assertEquals(404, download(client, second, grant.url().getRawPath(), grant.bearer()).statusCode());
        }
    }

    private static HttpResponse<byte[]> uploadFile(HttpClient client, int port, MediaService.Grant grant,
                                                    String name, byte[] content) throws Exception {
        String encoded = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(name.getBytes(StandardCharsets.UTF_8));
        var request = HttpRequest.newBuilder(address(port, grant.url().getRawPath()))
                .header("Authorization", "Bearer " + grant.bearer()).header("Content-Type", MediaView.Format.FILE.mime())
                .header(MediaView.FILE_NAME_HEADER, encoded).POST(HttpRequest.BodyPublishers.ofByteArray(content)).build();
        return client.send(request, HttpResponse.BodyHandlers.ofByteArray());
    }

    private MediaService start(int port, MediaService.Access access) throws Exception {
        var yaml = new YamlConfiguration();
        yaml.set("enabled", true);
        yaml.set("http.port", port);
        yaml.set("http.public-base", "https://chat.example.org/");
        var media = new MediaService(data, MediaSettings.from(yaml), access, Logger.getLogger("ExpertChatMediaTest"));
        result(media.start());
        assertTrue(media.httpAvailable());
        return media;
    }

    private static MediaService.Access policy(UUID publisher, AtomicBoolean read, AtomicBoolean allowGif) {
        return new MediaService.Access() {
            @Override public CompletionStage<Boolean> mayUpload(UUID player, MediaKind kind) {
                return CompletableFuture.completedFuture(publisher.equals(player) && (kind != MediaKind.GIF || allowGif.get()));
            }

            @Override public CompletionStage<Boolean> mayRead(UUID player, UUID message, MediaAttachment attachment) {
                return CompletableFuture.completedFuture(publisher.equals(player) && read.get());
            }

            @Override public CompletionStage<Boolean> mayReadUi(UUID player, MediaService.UiScope scope, UUID message, MediaAttachment attachment) {
                if (scope.scope().equals("composer")) return CompletableFuture.completedFuture(publisher.equals(player));
                return mayRead(player, message, attachment);
            }
        };
    }

    private static int freePort() throws Exception {
        try (var socket = new ServerSocket(0)) { return socket.getLocalPort(); }
    }

    private static byte[] image(String resource) throws Exception {
        try (var input = Objects.requireNonNull(BridgeMediaTest.class.getResourceAsStream("/stickers/expert/" + resource))) {
            return input.readAllBytes();
        }
    }

    private static <T> T result(CompletableFuture<T> future) throws Exception {
        return future.get(5, TimeUnit.SECONDS);
    }

    private static HttpResponse<byte[]> upload(HttpClient http, int port, String path, String bearer, String mime, byte[] bytes) throws Exception {
        var body = HttpRequest.BodyPublishers.fromPublisher(HttpRequest.BodyPublishers.ofByteArray(bytes), bytes.length);
        var request = HttpRequest.newBuilder(address(port, path)).header("Authorization", "Bearer " + bearer)
                .header("Content-Type", mime).header("Accept", "text/plain").POST(body).build();
        return http.send(request, HttpResponse.BodyHandlers.ofByteArray());
    }

    private static HttpResponse<byte[]> download(HttpClient http, int port, String path, String bearer) throws Exception {
        var request = HttpRequest.newBuilder(address(port, path)).header("Authorization", "Bearer " + bearer).GET().build();
        return http.send(request, HttpResponse.BodyHandlers.ofByteArray());
    }

    private static URI address(int port, String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }
}
