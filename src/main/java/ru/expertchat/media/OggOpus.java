package ru.expertchat.media;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import static ru.expertchat.media.MediaInspector.fourCC;
import static ru.expertchat.media.MediaInspector.le16;
import static ru.expertchat.media.MediaInspector.le32;
import static ru.expertchat.media.MediaInspector.require;
import static ru.expertchat.media.MediaInspector.u8;

/** Checks a single mono/stereo Ogg Opus stream using RFC 7845 and RFC 6716 framing. */
final class OggOpus {
    private static final int MAX_PACKET_BYTES = 61_440;
    private static final int[] CRC = new int[256];

    static {
        for (int i = 0; i < CRC.length; i++) {
            int value = i << 24;
            for (int bit = 0; bit < 8; bit++) {
                value = (value << 1) ^ (value < 0 ? 0x04c11db7 : 0);
            }
            CRC[i] = value;
        }
    }

    static long inspect(byte[] data, long maxMillis) throws IOException {
        ByteArrayOutputStream packet = new ByteArrayOutputStream();
        int cursor = 0;
        int sequence = 0;
        long serial = -1;
        int headers = 0;
        int preSkip = 0;
        boolean eos = false;
        long samples = 0;
        long granule = 0;
        long maxSamples = maxMillis * 48;
        while (cursor < data.length) {
            require(!eos && cursor <= data.length - 27 && fourCC(data, cursor, "OggS") && u8(data, cursor + 4) == 0,
                    "Invalid Ogg page");
            int flags = u8(data, cursor + 5);
            require((flags & ~7) == 0 && ((flags & 2) != 0) == (sequence == 0)
                    && ((flags & 1) != 0) == (packet.size() > 0), "Invalid Ogg page flags");
            eos = (flags & 4) != 0;
            if (sequence == 0) serial = le32(data, cursor + 14);
            require(serial == le32(data, cursor + 14) && sequence++ == le32(data, cursor + 18), "Invalid Ogg stream or page number");

            int count = u8(data, cursor + 26);
            int start = cursor + 27 + count;
            require(count != 0 && start <= data.length, "Invalid Ogg segment table");
            int end = start;
            for (int segment = 0; segment < count; segment++) end += u8(data, cursor + 27 + segment);
            require(end <= data.length && crc(data, cursor, end) == (int) le32(data, cursor + 22), "Invalid Ogg page checksum");

            long lastPacketSamples = 0;
            for (int segment = 0; segment < count; segment++) {
                int length = u8(data, cursor + 27 + segment);
                require(packet.size() <= MAX_PACKET_BYTES - length, "Ogg packet too large");
                packet.write(data, start, length);
                start += length;
                if (length == 255) continue;
                byte[] complete = packet.toByteArray();
                packet.reset();
                if (headers == 0) {
                    require(sequence == 1 && count == 1 && !eos, "Invalid Opus identification page");
                    preSkip = identification(complete);
                    headers++;
                } else if (headers == 1) {
                    comments(complete);
                    require(segment == count - 1, "Opus comments must end a page");
                    headers++;
                } else {
                    lastPacketSamples = packetDuration(complete);
                    samples += lastPacketSamples;
                    require(samples <= maxSamples + preSkip + 5760, "Voice recording exceeds duration limit");
                }
            }

            long pageGranule = ByteBuffer.wrap(data, cursor + 6, 8).order(ByteOrder.LITTLE_ENDIAN).getLong();
            if (lastPacketSamples != 0) {
                long minimum = eos ? Math.max(granule, samples - lastPacketSamples) : samples;
                require(pageGranule >= minimum && pageGranule <= samples, "Inconsistent Ogg granule position");
                granule = pageGranule;
            } else {
                require((pageGranule == -1 || (samples == 0 && pageGranule == 0)) && !eos, "Invalid Ogg continuation page");
            }
            cursor = end;
        }

        long audioSamples = granule - preSkip;
        require(eos && headers == 2 && packet.size() == 0 && audioSamples > 0 && audioSamples <= maxSamples, "Incomplete or oversized Opus audio");
        return (audioSamples + 47) / 48;
    }

    private static int identification(byte[] packet) throws IOException {
        require(packet.length == 19 && fourCC(packet, 0, "OpusHead") && u8(packet, 8) == 1
                && (u8(packet, 9) == 1 || u8(packet, 9) == 2) && u8(packet, 18) == 0,
                "Only mono/stereo Ogg Opus is supported");
        return le16(packet, 10);
    }

    private static void comments(byte[] packet) throws IOException {
        require(packet.length >= 16 && fourCC(packet, 0, "OpusTags"), "Invalid Opus comments");
        long length = le32(packet, 8);
        require(length <= packet.length - 16, "Invalid Opus tags vendor length");
        int cursor = 12 + (int) length;
        long comments = le32(packet, cursor);
        cursor += 4;
        require(comments <= (packet.length - cursor) / 4, "Invalid Opus tags field count");
        for (int i = 0; i < comments; i++) {
            require(cursor <= packet.length - 4, "Incomplete Opus comment");
            long field = le32(packet, cursor);
            cursor += 4;
            require(field <= packet.length - cursor, "Incomplete Opus comment data");
            cursor += (int) field;
        }
    }

    private static long packetDuration(byte[] packet) throws IOException {
        require(packet.length > 0, "Empty Opus packet");
        int toc = u8(packet, 0);
        int config = toc >>> 3;
        int samplesPerFrame;
        if (config < 12) {
            samplesPerFrame = (config & 3) == 3 ? 2880 : (480 << (config & 3));
        } else if (config < 16) {
            samplesPerFrame = 480 << (config & 1);
        } else {
            samplesPerFrame = 120 << (config & 3);
        }

        int mode = toc & 3;
        if (mode == 0) {
            require(packet.length - 1 <= 1275, "Invalid single Opus frame");
            return samplesPerFrame;
        }
        if (mode == 1) {
            require((packet.length & 1) == 1 && (packet.length - 1) / 2 <= 1275, "Invalid Opus CBR packet");
            return 2L * samplesPerFrame;
        }
        if (mode == 2) {
            int length = frameLength(packet, 1, packet.length);
            int header = u8(packet, 1) < 252 ? 2 : 3;
            require(header + length <= packet.length && packet.length - header - length <= 1275, "Invalid Opus VBR pair");
            return 2L * samplesPerFrame;
        }

        require(packet.length > 1, "Incomplete Opus packet");
        int frameControl = u8(packet, 1);
        int frames = frameControl & 0x3f;
        long duration = (long) frames * samplesPerFrame;
        require(duration > 0 && duration <= 5760, "Invalid Opus frame duration");
        int cursor = 2;
        int limit = packet.length;
        if ((frameControl & 0x40) != 0) {
            int padding;
            do {
                require(cursor < limit, "Incomplete Opus padding");
                padding = u8(packet, cursor++);
                limit -= (padding == 255 ? 254 : padding);
            } while (padding == 255);
        }
        require(cursor <= limit, "Invalid Opus padding length");
        if ((frameControl & 0x80) != 0) {
            int framesLength = 0;
            for (int i = 1; i < frames; i++) {
                framesLength += frameLength(packet, cursor, limit);
                cursor += u8(packet, cursor) < 252 ? 1 : 2;
            }
            require(framesLength <= limit - cursor && limit - cursor - framesLength <= 1275, "Invalid Opus VBR packet");
        } else {
            require((limit - cursor) % frames == 0 && (limit - cursor) / frames <= 1275, "Invalid Opus CBR frame lengths");
        }
        return duration;
    }

    private static int frameLength(byte[] packet, int offset, int limit) throws IOException {
        require(offset < limit, "Incomplete Opus frame length");
        int first = u8(packet, offset);
        if (first < 252) return first;
        require(offset + 1 < limit, "Incomplete long Opus frame length");
        return first + 4 * u8(packet, offset + 1);
    }

    private static int crc(byte[] data, int start, int end) {
        int value = 0;
        for (int offset = start; offset < end; offset++) {
            int octet = offset >= start + 22 && offset < start + 26 ? 0 : u8(data, offset);
            value = value << 8 ^ CRC[(value >>> 24) ^ octet];
        }
        return value;
    }
}
