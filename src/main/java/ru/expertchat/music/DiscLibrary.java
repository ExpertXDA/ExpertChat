package ru.expertchat.music;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** Server-local import into the fixed PCM format used by the multimedia API. */
final class DiscLibrary {
    static final int FRAME_BYTES = 640;
    private static final long FILE_LIMIT = 48L * 1024 * 1024;
    private static final long PCM_LIMIT = 10L * 60 * 16_000 * 2;
    private static final Map<String, String> FORMATS = Map.of("mp3", "mp3", "wav", "wav", "ogg", "ogg", "flac", "flac");
    private static final Pattern NAME = Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9_.-]{0,62}");
    private final Path library;
    private final String ffmpeg;

    DiscLibrary(Path library, String ffmpeg) {
        this.library = library.toAbsolutePath().normalize();
        this.ffmpeg = ffmpeg;
    }

    Path track(String id) { return library.resolve(validName(id).toLowerCase(Locale.ROOT) + ".pcm"); }

    long frames(String id) throws IOException {
        var path = track(id);
        if (!Files.isRegularFile(path) || Files.isSymbolicLink(path)) throw new IOException("Track missing");
        long length = Files.size(path);
        if (length < FRAME_BYTES || length > PCM_LIMIT || length % FRAME_BYTES != 0) throw new IOException("Invalid track");
        return length / FRAME_BYTES;
    }

    void convert(String id, String filename) throws IOException, InterruptedException {
        var destination = track(id);
        if (Files.exists(destination)) throw new IOException("Track already exists");
        String inputName = validName(filename);
        int dot = inputName.lastIndexOf('.');
        String format = dot < 0 ? null : FORMATS.get(inputName.substring(dot + 1).toLowerCase(Locale.ROOT));
        if (format == null) throw new IOException("Supported formats: MP3, WAV, OGG, FLAC");
        var inbox = library.resolve("inbox");
        Files.createDirectories(inbox);
        validateQuota();
        var input = inbox.resolve(inputName);
        if (Files.isSymbolicLink(inbox) || Files.isSymbolicLink(input) || !Files.isRegularFile(input)
                || !input.toRealPath().getParent().equals(inbox.toRealPath()) || Files.size(input) > FILE_LIMIT)
            throw new IOException("Input must be an audio file of up to 48 MiB in music/inbox");
        var pending = Files.createTempFile(library, ".import-", ".pcm");
        Process decoder = null;
        try {
            decoder = new ProcessBuilder(ffmpeg, "-nostdin", "-hide_banner", "-loglevel", "error", "-y",
                    "-protocol_whitelist", "file,pipe", "-f", format, "-i", input.toString(), "-map", "0:a:0", "-vn",
                    "-ac", "1", "-ar", "16000", "-t", "601", "-f", "s16le", pending.toString())
                    .redirectError(ProcessBuilder.Redirect.DISCARD).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            if (!decoder.waitFor(90, TimeUnit.SECONDS) || decoder.exitValue() != 0) throw new IOException("Audio conversion failed");
            long bytes = Files.size(pending);
            if (bytes < FRAME_BYTES || bytes > PCM_LIMIT) throw new IOException("Track must be between 20 ms and 10 minutes");
            try (var channel = java.nio.channels.FileChannel.open(pending, java.nio.file.StandardOpenOption.WRITE)) {
                channel.truncate(bytes - bytes % FRAME_BYTES);
            }
            Files.move(pending, destination, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            if (decoder != null && decoder.isAlive()) decoder.destroyForcibly();
            Files.deleteIfExists(pending);
        }
    }

    private void validateQuota() throws IOException {
        long bytes = 0;
        int tracks = 0;
        try (var files = Files.newDirectoryStream(library, "*.pcm")) {
            for (var file : files) {
                if (!Files.isRegularFile(file) || Files.isSymbolicLink(file)) continue;
                bytes += Files.size(file);
                tracks++;
                if (tracks >= 128 || bytes + PCM_LIMIT > 512L * 1024 * 1024) throw new IOException("Audio library quota reached");
            }
        }
    }

    private static String validName(String value) {
        if (!NAME.matcher(value).matches() || value.contains("..")) throw new IllegalArgumentException("Invalid track name");
        return value;
    }
}
