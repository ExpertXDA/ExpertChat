package ru.expertchat.voice;

import java.util.UUID;

enum DisabledVoiceProvider implements VoiceProvider {
    INSTANCE;

    @Override
    public boolean available() {
        return false;
    }

    @Override
    public VoiceState state(UUID player) {
        return VoiceState.OFFLINE;
    }

    @Override
    public UUID openGroup() {
        return null;
    }

    @Override
    public boolean join(UUID player, UUID group) {
        return false;
    }

    @Override
    public boolean restore(UUID player, UUID callGroup, UUID previousGroup, boolean canRestorePrevious, boolean reconnecting) {
        return false;
    }

    @Override
    public boolean closeGroup(UUID group) {
        return true;
    }
}
