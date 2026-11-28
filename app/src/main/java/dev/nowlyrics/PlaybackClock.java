package dev.nowlyrics;

import android.media.session.PlaybackState;

/**
 * Monotonic playback position estimator.
 *
 * <p>Media apps do not update {@link PlaybackState} consistently. Some leave
 * {@link PlaybackState#getLastPositionUpdateTime()} at zero, some refresh the
 * timestamp without moving the position, and some move the position without
 * refreshing the timestamp. Treating a stale timestamp as the sample time made
 * the estimate jump minutes ahead, which left the status bar stuck on the last
 * line. This clock instead treats each reported position as current, keeps a
 * local anchor, and advances it while the player is playing.
 */
final class PlaybackClock {
    private static final long RESET_THRESHOLD_MS = 1000;

    private LyricsData.Track track;
    private long anchorPosition = -1;
    private long anchorAt = -1;
    private float anchorSpeed = 1f;
    private int lastState = PlaybackState.STATE_NONE;
    private long lastRaw = Long.MIN_VALUE;
    private boolean initialized;
    private boolean playingAnchor;

    long position(PlaybackState state, LyricsData.Track current, long now) {
        if (current == null || state == null) {
            reset();
            return -1;
        }
        if (!current.equals(track)) {
            reset();
            track = current;
        }

        long raw = state.getPosition();
        int stateCode = state.getState();
        float speed = LyricsData.speed(state);
        boolean advancing = stateCode == PlaybackState.STATE_PLAYING;

        if (!initialized) {
            if (raw < 0) return -1;
            initialized = true;
            anchor(raw, now, speed);
            playingAnchor = advancing;
            remember(raw, stateCode);
            return extrapolate(now);
        }

        boolean stateChanged = stateCode != lastState;
        boolean positionChanged = raw != lastRaw;

        if (raw >= 0) {
            if (stateChanged) {
                boolean wasAdvancing = lastState == PlaybackState.STATE_PLAYING;
                boolean wasTransient = isTransientPause(lastState);
                long expected = wasAdvancing ? extrapolate(now) : anchorPosition;
                boolean enteringTransient = wasAdvancing && isTransientPause(stateCode);
                boolean leavingTransient = wasTransient && advancing;
                if (playingAnchor && (enteringTransient || leavingTransient) && expected >= 0
                        && Math.abs(raw - expected) > RESET_THRESHOLD_MS) {
                    // Buffering/connecting usually reports a stale position. Keep the
                    // line where it was instead of jumping backwards and freezing.
                    anchor(expected, now, speed);
                } else {
                    anchor(raw, now, speed);
                }
            } else if (positionChanged) {
                long expected = advancing ? extrapolate(now) : anchorPosition;
                if (Math.abs(raw - expected) > RESET_THRESHOLD_MS) {
                    // A seek, a stall, or a long-delayed report: trust the player.
                    anchor(raw, now, speed);
                }
            }
            if (speed != anchorSpeed) {
                anchor(extrapolate(now), now, speed);
            }
        }
        remember(raw, stateCode);

        if (advancing) {
            playingAnchor = true;
        } else if (stateChanged && !isTransientPause(stateCode)) {
            playingAnchor = false;
        }

        if (!advancing) {
            // Do not let a long pause or buffer turn into playback progress when
            // the player resumes; the next state change re-anchors explicitly.
            anchorAt = now;
            return anchorPosition;
        }
        if (raw < 0 && stateChanged) {
            // Resume with no position yet: continue from the frozen anchor instead
            // of counting the paused time as playback progress.
            anchorAt = now;
            return anchorPosition;
        }
        return extrapolate(now);
    }

    private void anchor(long position, long at, float speed) {
        anchorPosition = Math.max(0, position);
        anchorAt = Math.max(0, at);
        anchorSpeed = speed > 0f ? speed : 1f;
    }

    private long extrapolate(long now) {
        if (anchorPosition < 0 || anchorAt < 0) return -1;
        return anchorPosition + (long) (Math.max(0, now - anchorAt) * anchorSpeed);
    }

    private static boolean isTransientPause(int stateCode) {
        return stateCode == PlaybackState.STATE_BUFFERING
                || stateCode == PlaybackState.STATE_CONNECTING;
    }

    private void remember(long raw, int stateCode) {
        lastRaw = raw;
        lastState = stateCode;
    }

    void reset() {
        track = null;
        anchorPosition = -1;
        anchorAt = -1;
        anchorSpeed = 1f;
        lastState = PlaybackState.STATE_NONE;
        lastRaw = Long.MIN_VALUE;
        initialized = false;
        playingAnchor = false;
    }
}
