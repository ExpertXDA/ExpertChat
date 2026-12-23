package ru.expertchat.media;

import com.twelvemonkeys.imageio.plugins.webp.WebPImageReaderSpi;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.UUID;
import java.util.zip.CRC32;

final class MediaInspector {
    private static final long PNG_SIGNATURE = 0x89504E470D0A1A0AL;
    private final MediaSettings settings;

    MediaInspector(MediaSettings settings) {
        this.settings = settings;
    }

    MediaAttachment inspect(Path path, UUID id, MediaKind kind, Instant expiresAt) throws IOException {
        return inspect(path, id, kind, expiresAt, "");
    }

    MediaAttachment inspect(Path path, UUID id, MediaKind kind, Instant expiresAt, String fileName) throws IOException {
        long length = Files.size(path);
        require(length >= (kind == MediaKind.FILE ? 1 : 12) && length <= settings.maxFileBytes(), "Attachment size outside limits");
        byte[] data;
        try (InputStream input = Files.newInputStream(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            data = input.readNBytes(settings.maxFileBytes() + 1);
        }
        require(data.length == length, "Attachment changed while being read");
        if (kind == MediaKind.FILE) {
            require(MediaAttachment.validFileName(fileName), "Invalid attachment name");
            return new MediaAttachment(id, kind, "application/octet-stream", length, 0, 0, 0, 0,
                    digest(data), expiresAt, fileName);
        }
        if (kind == MediaKind.VOICE) {
            if (fourCC(data, 0, "RIFF") && fourCC(data, 8, "WAVE")) {
                long duration = pcmDuration(data);
                return new MediaAttachment(id, kind, "audio/wav", length, 0, 0, 0, duration, digest(data), expiresAt);
            }
            long duration = OggOpus.inspect(data, settings.maxAudioMillis());
            return new MediaAttachment(id, kind, "audio/ogg", length, 0, 0, 0, duration, digest(data), expiresAt);
        }

        Image image;
        if (fourCC(data, 0, "GIF8")) {
            require(kind == MediaKind.GIF || kind == MediaKind.STICKER, "GIF has a separate attachment type");
            image = gif(data);
        } else {
            require(kind == MediaKind.IMAGE || kind == MediaKind.STICKER, "Expected a GIF");
            if (java.nio.ByteBuffer.wrap(data).getLong() == PNG_SIGNATURE) {
                image = png(data);
            } else if (u8(data, 0) == 0xff && u8(data, 1) == 0xd8 && u8(data, 2) == 0xff) {
                require(u8(data, data.length - 2) == 0xff && u8(data, data.length - 1) == 0xd9, "Incomplete JPEG");
                image = new Image("jpeg", "image/jpeg", 1, 0, 0);
            } else if (fourCC(data, 0, "RIFF") && fourCC(data, 8, "WEBP")) {
                image = webp(data);
                require(kind == MediaKind.STICKER || image.frames() == 1, "Animated WebP is a sticker format");
            } else {
                throw invalid("Unsupported image format");
            }
        }

        Image verified = imageIo(data, image);
        return new MediaAttachment(id, kind, verified.mimeType(), length, verified.width(), verified.height(),
                verified.frames(), 0, digest(data), expiresAt);
    }

    private long pcmDuration(byte[] data) throws IOException {
        var wav = java.nio.ByteBuffer.wrap(data).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        require(data.length > 44 && (data.length & 1) == 0, "Invalid voice note PCM length");
        int rate = wav.getInt(24);
        require((rate == 16_000 || rate == 44_100 || rate == 48_000) && wav.getInt(4) == data.length - 8
                && fourCC(data, 12, "fmt ") && wav.getInt(16) == 16 && wav.getShort(20) == 1
                && wav.getShort(22) == 1 && wav.getInt(28) == rate * 2
                && wav.getShort(32) == 2 && wav.getShort(34) == 16 && fourCC(data, 36, "data")
                && wav.getInt(40) == data.length - 44, "Invalid voice note PCM format");
        long duration = Math.ceilDiv((data.length - 44) * 500L, rate);
        require(duration <= Math.min(10_000, settings.maxAudioMillis()), "Voice note duration exceeds limits");
        return duration;
    }

    private Image imageIo(byte[] data, Image image) throws IOException {
        try (MemoryCacheImageInputStream input = new MemoryCacheImageInputStream(new ByteArrayInputStream(data))) {
            ImageReader reader = reader(image);
            try {
                reader.setInput(input, false, true);
                int width = image.width() == 0 ? reader.getWidth(0) : image.width();
                int height = image.height() == 0 ? reader.getHeight(0) : image.height();
                dimensions(width, height, image.frames());
                require(reader.getNumImages(true) == image.frames(), "Frame count mismatch");
                for (int i = 0; i < image.frames(); i++) {
                    int frameWidth = reader.getWidth(i);
                    int frameHeight = reader.getHeight(i);
                    dimensions(frameWidth, frameHeight, 1);
                    require(frameWidth <= width && frameHeight <= height, "Frame is outside the canvas");
                    reader.read(i).flush();
                }
                return new Image(image.format(), image.mimeType(), image.frames(), width, height);
            } finally {
                reader.dispose();
            }
        } catch (RuntimeException ex) {
            throw invalid("Image could not be decoded");
        }
    }

    private ImageReader reader(Image image) throws IOException {
        if (image.format().equals("webp")) {
            return new WebPImageReaderSpi().createReaderInstance();
        }
        Iterator<ImageReader> readers = ImageIO.getImageReadersByFormatName(image.format());
        while (readers.hasNext()) {
            ImageReader reader = readers.next();
            if (reader.getClass().getModule() == ImageReader.class.getModule()) {
                return reader;
            }
            reader.dispose();
        }
        throw invalid("No supported decoder");
    }

    private Image png(byte[] data) throws IOException {
        require(data.length >= 45 && bigInt(data, 8) == 13 && fourCC(data, 12, "IHDR"), "Invalid PNG header");
        int width = bigInt(data, 16);
        int height = bigInt(data, 20);
        dimensions(width, height, 1);
        boolean pixels = false;
        int offset = 8;
        CRC32 crc = new CRC32();
        while (offset <= data.length - 12) {
            int length = bigInt(data, offset);
            int tag = offset + 4;
            require(length >= 0 && length <= data.length - offset - 12, "Invalid PNG chunk length");
            require(!fourCC(data, tag, "acTL") && !fourCC(data, tag, "fcTL") && !fourCC(data, tag, "fdAT"), "Animated PNG is unsupported");
            crc.reset();
            crc.update(data, tag, 4 + length);
            require((int) crc.getValue() == bigInt(data, tag + 4 + length), "Invalid PNG chunk checksum");
            offset += 12 + length;
            if (fourCC(data, tag, "IDAT")) pixels = true;
            if (fourCC(data, tag, "IEND")) {
                require(length == 0 && pixels && offset == data.length, "Invalid PNG trailer");
                return new Image("png", "image/png", 1, width, height);
            }
        }
        throw invalid("Incomplete PNG");
    }

    private Image gif(byte[] data) throws IOException {
        require(data.length >= 14 && u8(data, 5) == 'a' && (u8(data, 4) == '7' || u8(data, 4) == '9'), "Invalid GIF header");
        int width = le16(data, 6);
        int height = le16(data, 8);
        dimensions(width, height, 1);
        int cursor = 13 + gifColorTable(u8(data, 10));
        int frames = 0;
        while (cursor < data.length) {
            int type = u8(data, cursor++);
            if (type == 0x3b) {
                require(cursor == data.length && frames > 0, "Unexpected GIF trailer");
                return new Image("gif", "image/gif", frames, width, height);
            }
            if (type == 0x21) {
                require(cursor < data.length, "Incomplete GIF extension");
                cursor = gifBlocks(data, cursor + 1);
                continue;
            }
            require(type == 0x2c && cursor + 9 < data.length, "Invalid GIF frame");
            int left = le16(data, cursor);
            int top = le16(data, cursor + 2);
            int frameWidth = le16(data, cursor + 4);
            int frameHeight = le16(data, cursor + 6);
            require(frameWidth > 0 && frameHeight > 0 && left + frameWidth <= width && top + frameHeight <= height,
                    "GIF frame is outside its canvas");
            dimensions(width, height, ++frames);
            cursor += 9 + gifColorTable(u8(data, cursor + 8));
            require(cursor < data.length && u8(data, cursor) >= 2 && u8(data, cursor) <= 8, "Invalid GIF LZW data");
            cursor = gifBlocks(data, cursor + 1);
        }
        throw invalid("Incomplete GIF");
    }

    private static int gifColorTable(int flags) {
        return (flags & 0x80) == 0 ? 0 : 3 * (2 << (flags & 7));
    }

    private static int gifBlocks(byte[] data, int cursor) throws IOException {
        while (cursor < data.length) {
            int length = u8(data, cursor++);
            if (length == 0) return cursor;
            cursor += length;
        }
        throw invalid("Incomplete GIF data");
    }

    private Image webp(byte[] data) throws IOException {
        require(le32(data, 4) == data.length - 8L, "Invalid WebP container length");
        int width = 0;
        int height = 0;
        int frames = 0;
        boolean animated = false;
        boolean animationHeader = false;
        int cursor = 12;
        while (cursor < data.length) {
            Chunk chunk = chunk(data, cursor, data.length);
            if (fourCC(data, cursor, "VP8X")) {
                require(cursor == 12 && chunk.length() == 10, "Invalid WebP extended header");
                require((u8(data, chunk.start()) & 0xc1) == 0 && le24(data, chunk.start() + 1) == 0, "Reserved WebP flags are set");
                animated = (u8(data, chunk.start()) & 2) != 0;
                width = 1 + le24(data, chunk.start() + 4);
                height = 1 + le24(data, chunk.start() + 7);
                dimensions(width, height, 1);
            } else if (fourCC(data, cursor, "ANIM")) {
                require(animated && !animationHeader && chunk.length() == 6, "Invalid WebP animation header");
                animationHeader = true;
            } else if (fourCC(data, cursor, "ANMF")) {
                require(animated && animationHeader && chunk.length() >= 24, "Invalid WebP animation frame");
                webpFrame(data, chunk, width, height);
                dimensions(width, height, ++frames);
            } else if (fourCC(data, cursor, "VP8 ") || fourCC(data, cursor, "VP8L")) {
                require(!animated && frames == 0, "Unexpected WebP bitstream");
                int[] raster = webpRaster(data, chunk, fourCC(data, cursor, "VP8L"));
                require(width == 0 || (width == raster[0] && height == raster[1]), "WebP raster does not match the canvas");
                width = raster[0];
                height = raster[1];
                dimensions(width, height, ++frames);
            }
            cursor = chunk.next();
        }
        require(frames > 0, "WebP lacks an image bitstream");
        return new Image("webp", "image/webp", frames, width, height);
    }

    private static void webpFrame(byte[] data, Chunk frame, int canvasWidth, int canvasHeight) throws IOException {
        int left = 2 * le24(data, frame.start());
        int top = 2 * le24(data, frame.start() + 3);
        int width = 1 + le24(data, frame.start() + 6);
        int height = 1 + le24(data, frame.start() + 9);
        require(left + width <= canvasWidth && top + height <= canvasHeight, "WebP frame is outside its canvas");
        boolean rasterSeen = false;
        int cursor = frame.start() + 16;
        int end = frame.start() + frame.length();
        while (cursor < end) {
            Chunk chunk = chunk(data, cursor, end);
            if (fourCC(data, cursor, "VP8 ") || fourCC(data, cursor, "VP8L")) {
                int[] raster = webpRaster(data, chunk, fourCC(data, cursor, "VP8L"));
                require(!rasterSeen && raster[0] == width && raster[1] == height, "Invalid WebP frame raster size");
                rasterSeen = true;
            }
            cursor = chunk.next();
        }
        require(rasterSeen, "WebP frame lacks a bitstream");
    }

    private static int[] webpRaster(byte[] data, Chunk chunk, boolean lossless) throws IOException {
        int start = chunk.start();
        if (lossless) {
            require(chunk.length() > 5 && u8(data, start) == 0x2f, "Invalid VP8L header");
            long flags = le32(data, start + 1);
            require((flags >>> 29) == 0, "Invalid VP8L version");
            return new int[]{1 + (int) (flags & 0x3fff), 1 + (int) ((flags >>> 14) & 0x3fff)};
        }
        require(chunk.length() > 10 && (u8(data, start) & 1) == 0 && le24(data, start + 3) == 0x2a019d, "Invalid VP8 header");
        return new int[]{le16(data, start + 6) & 0x3fff, le16(data, start + 8) & 0x3fff};
    }

    private static Chunk chunk(byte[] data, int offset, int end) throws IOException {
        require(offset <= end - 8, "Incomplete WebP chunk");
        int start = offset + 8;
        long length = le32(data, offset + 4);
        long next = start + length + (length & 1);
        require(next <= end, "Incomplete WebP chunk data");
        require((length & 1) == 0 || data[(int) next - 1] == 0, "Invalid WebP padding");
        return new Chunk(start, (int) length, (int) next);
    }

    private void dimensions(int width, int height, int frames) throws IOException {
        require(width > 0 && height > 0 && width <= settings.maxWidth() && height <= settings.maxHeight(), "Image dimensions exceed limits");
        require(frames > 0 && frames <= settings.maxFrames() && (long) width * height * frames <= settings.maxAnimationPixels(), "Image frame budget exceeded");
    }

    static int u8(byte[] data, int offset) {
        return Byte.toUnsignedInt(data[offset]);
    }

    static int le16(byte[] data, int offset) {
        return u8(data, offset) | u8(data, offset + 1) << 8;
    }

    static int le24(byte[] data, int offset) {
        return le16(data, offset) | u8(data, offset + 2) << 16;
    }

    static long le32(byte[] data, int offset) {
        return (long) le24(data, offset) | (long) u8(data, offset + 3) << 24;
    }

    private static int bigInt(byte[] data, int offset) {
        return java.nio.ByteBuffer.wrap(data, offset, Integer.BYTES).getInt();
    }

    static boolean fourCC(byte[] data, int offset, String code) {
        if (offset > data.length - code.length()) return false;
        for (int i = 0; i < code.length(); i++) {
            if (data[offset + i] != code.charAt(i)) return false;
        }
        return true;
    }

    private static String digest(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    static void require(boolean valid, String explanation) throws IOException {
        if (!valid) throw invalid(explanation);
    }

    private static IOException invalid(String explanation) {
        return new IOException(explanation);
    }

    private record Image(String format, String mimeType, int frames, int width, int height) { }
    private record Chunk(int start, int length, int next) { }
}
