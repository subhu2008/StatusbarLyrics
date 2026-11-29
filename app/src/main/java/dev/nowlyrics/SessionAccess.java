package dev.nowlyrics;

import android.content.ComponentName;
import android.content.SharedPreferences;
import android.media.session.MediaController;
import android.media.session.MediaSession;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.service.notification.NotificationListenerService;
import android.util.Log;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import dev.nowlyrics.LyricsData.Line;
import dev.nowlyrics.LyricsData.Track;

public final class SessionAccess extends NotificationListenerService {
    private static final long RESYNC_MS = 250;
    private static final long IDLE_MS = 1000;
    private static final long LOOKUP_RETRY_MS = 15_000;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService network = Executors.newSingleThreadExecutor();
    private final PlaybackClock playbackClock = new PlaybackClock();
    private final MediaSessionManager.OnActiveSessionsChangedListener sessionsChanged = this::observeSessions;
    private final MediaController.Callback playbackChanged = new MediaController.Callback() {
        @Override public void onMetadataChanged(android.media.MediaMetadata metadata) {
            update();
        }

        @Override public void onPlaybackStateChanged(PlaybackState state) {
            update();
        }

        @Override public void onSessionDestroyed() {
            if (manager != null) {
                try {
                    observeSessions(manager.getActiveSessions(new ComponentName(SessionAccess.this, SessionAccess.class)));
                } catch (SecurityException denied) {
                    disconnect();
                }
            }
        }
    };

    private final Runnable tick = this::update;
    private MediaSessionManager manager;
    private final Map<MediaSession.Token, MediaController> observed = new LinkedHashMap<>();
    private Track track;
    private List<Line> lines = Collections.emptyList();
    private int generation;
    private boolean lookupRequested;
    private long lookupRetryAt;
    private boolean destroyed;
    private final SharedPreferences.OnSharedPreferenceChangeListener prefsChanged =
            (prefs, key) -> handler.post(() -> {
                if (Prefs.KEY_LYRIC_SOURCE.equals(key)) {
                    generation++;
                    lines = Collections.emptyList();
                    lookupRequested = false;
                    lookupRetryAt = 0;
                    StatusLyricProvider.publish(this, "");
                }
                update();
            });

    @Override public void onListenerConnected() {
        if (manager != null) return;
        Prefs.get(this).registerOnSharedPreferenceChangeListener(prefsChanged);
        MediaSessionManager sessions = getSystemService(MediaSessionManager.class);
        ComponentName listener = new ComponentName(this, SessionAccess.class);
        try {
            sessions.addOnActiveSessionsChangedListener(sessionsChanged, listener, handler);
            manager = sessions;
            observeSessions(sessions.getActiveSessions(listener));
        } catch (SecurityException denied) {
            disconnect();
        }
    }

    @Override public void onListenerDisconnected() {
        disconnect();
    }

    @Override public void onDestroy() {
        destroyed = true;
        handler.removeCallbacks(tick);
        disconnect();
        network.shutdownNow();
        super.onDestroy();
    }

    private void disconnect() {
        Prefs.get(this).unregisterOnSharedPreferenceChangeListener(prefsChanged);
        if (manager != null) manager.removeOnActiveSessionsChangedListener(sessionsChanged);
        manager = null;
        observeSessions(Collections.emptyList());
    }

    private void observeSessions(List<MediaController> sessions) {
        Map<MediaSession.Token, MediaController> next = new LinkedHashMap<>();
        if (manager != null && sessions != null) {
            for (MediaController candidate : sessions) {
                MediaSession.Token token = candidate.getSessionToken();
                if (next.containsKey(token)) continue;
                MediaController existing = observed.remove(token);
                if (existing == null) {
                    candidate.registerCallback(playbackChanged, handler);
                    existing = candidate;
                }
                next.put(token, existing);
            }
        }
        for (MediaController removed : observed.values()) removed.unregisterCallback(playbackChanged);
        observed.clear();
        observed.putAll(next);
        update();
    }

    static MediaController preferredSession(Iterable<MediaController> sessions) {
        MediaController paused = null;
        for (MediaController candidate : sessions) {
            PlaybackState state = candidate.getPlaybackState();
            if (state == null || LyricsData.track(candidate.getMetadata(), candidate.getPackageName()) == null) continue;
            if (state.getState() == PlaybackState.STATE_PLAYING) return candidate;
            if (paused == null && (state.getState() == PlaybackState.STATE_PAUSED
                    || state.getState() == PlaybackState.STATE_BUFFERING
                    || state.getState() == PlaybackState.STATE_CONNECTING)) {
                paused = candidate;
            }
        }
        return paused;
    }

    private void update() {
        handler.removeCallbacks(tick);
        if (destroyed) return;
        if (!Prefs.isStatusBarActive(this)) {
            track = null;
            generation++;
            lines = Collections.emptyList();
            lookupRequested = false;
            lookupRetryAt = 0;
            playbackClock.reset();
            StatusLyricProvider.publish(this, "");
            return;
        }
        long delay = IDLE_MS;
        try {
            delay = updateStatusLine();
        } catch (RuntimeException error) {
            // A broken controller or provider must not kill the ticker; otherwise
            // the status bar stays on one line until a media callback wakes it.
            Log.w("NowLyrics", "Status bar lyric update failed", error);
        }
        if (!destroyed) handler.postDelayed(tick, Math.max(25, delay));
    }

    private long updateStatusLine() {
        MediaController controller = preferredSession(observed.values());
        Track current = controller == null ? null
                : LyricsData.track(controller.getMetadata(), controller.getPackageName());
        PlaybackState state = controller == null ? null : controller.getPlaybackState();
        boolean playing = state != null && state.getState() == PlaybackState.STATE_PLAYING;
        if (!Objects.equals(track, current)) {
            track = current;
            generation++;
            lines = Collections.emptyList();
            lookupRequested = false;
            lookupRetryAt = 0;
        }
        if (current != null && !lookupRequested && SystemClock.elapsedRealtime() >= lookupRetryAt) {
            lookupRequested = true;
            int request = generation;
            network.execute(() -> {
                List<Line> result = LyricsData.lookup(this, current, false).lines();
                handler.post(() -> {
                    if (request != generation) return;
                    lines = result;
                    if (result.isEmpty()) {
                        lookupRequested = false;
                        lookupRetryAt = SystemClock.elapsedRealtime() + LOOKUP_RETRY_MS;
                    }
                    update();
                });
            });
        }
        long position = playbackClock.position(state, current, SystemClock.elapsedRealtime());
        int index = playing ? LyricsData.lineAt(lines, position) : -1;
        StatusLyricProvider.publish(this, index < 0 ? "" : lines.get(index).text());

        if (controller == null || current == null) return IDLE_MS;
        long delay = IDLE_MS;
        if (playing) {
            delay = RESYNC_MS;
            int next = index + 1;
            if (position >= 0 && next < lines.size()) {
                long untilNext = (long) Math.ceil((lines.get(next).time() - position)
                        / LyricsData.speed(state));
                delay = Math.max(25, Math.min(untilNext, RESYNC_MS));
            }
        }
        return delay;
    }
}
