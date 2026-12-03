package ru.expertchat.voice;

import java.time.Instant;
import java.util.Set;
import java.util.UUID;

public record CallHistoryEntry(UUID id, Kind kind, UUID organizer, Set<UUID> participants, UUID invitee,
                               Instant startedAt, Instant endedAt, Outcome outcome) {
    public CallHistoryEntry {
        participants = Set.copyOf(participants);
    }

    public enum Kind { PERSONAL, GROUP }

    public enum Outcome { COMPLETED, MISSED, DECLINED, CANCELLED, DISCONNECTED, FAILED }
}
