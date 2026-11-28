package dev.nowlyrics;

import android.media.MediaMetadata;
import android.media.session.PlaybackState;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class LyricsData {
    private static final String NETEASE = "https://music.163.com/api/";
    private static final String KUGOU = "https://krcs.kugou.com/";
    private static final String KUGOU_LYRICS = "https://lyrics.kugou.com/download";
    private static final long MAX_DURATION_DIFF_MS = 8000;
    static final String AUTO_LABEL = "Auto (LRCLIB → NetEase → Kugou)";
    private static final Pattern TIME = Pattern.compile("\\[(\\d+):(\\d{2})(?:[.:](\\d{1,3}))?\\]");
    private static final Pattern OFFSET = Pattern.compile("(?im)^\\[offset:([+-]?\\d+)\\]");
    record Track(String title, String artist, String album, long duration, String id) {}
    record Line(long time, String text) {}

    record Result(List<Line> lines, String match, String message) {}

    enum Source {
        AUTO("auto", "Auto"),
        LRCLIB("lrclib", "LRCLIB"),
        NETEASE("netease", "NetEase"),
        KUGOU("kugou", "Kugou");

        private final String id;
        private final String label;

        Source(String id, String label) {
            this.id = id;
            this.label = label;
        }

        String id() { return id; }
        String label() { return label; }

        static Source fromId(String id) {
            for (Source source : values()) {
                if (source.id.equals(id)) return source;
            }
            return AUTO;
        }
    }

    static Track track(MediaMetadata metadata) {
        Track current = metadata == null ? null : new Track(
                value(metadata, MediaMetadata.METADATA_KEY_TITLE, MediaMetadata.METADATA_KEY_DISPLAY_TITLE),
                value(metadata, MediaMetadata.METADATA_KEY_ARTIST, MediaMetadata.METADATA_KEY_ALBUM_ARTIST),
                value(metadata, MediaMetadata.METADATA_KEY_ALBUM),
                metadata.getLong(MediaMetadata.METADATA_KEY_DURATION),
                value(metadata, MediaMetadata.METADATA_KEY_MEDIA_ID));
        if (current != null && current.title().isEmpty()) current = null;
        return current;
    }

    static float speed(PlaybackState state) {
        float speed = state == null ? 0f : state.getPlaybackSpeed();
        return speed > 0f ? speed : 1f;
    }

    static long position(PlaybackState state, Track track, long now) {
        long raw = state == null ? -1 : state.getPosition();
        long position = raw;
        if (raw >= 0 && state.getLastPositionUpdateTime() > 0
                && state.getState() == PlaybackState.STATE_PLAYING) {
            position = Math.max(0, raw + (long) ((now - state.getLastPositionUpdateTime())
                    * speed(state)));
        }
        if (track != null && track.duration() > 0) position = Math.min(position, track.duration());
        return position;
    }

    static int lineAt(List<Line> lines, long position) {
        int low = 0, high = lines.size();
        while (low < high) {
            int middle = (low + high) >>> 1;
            if (lines.get(middle).time() <= position) low = middle + 1;
            else high = middle;
        }
        return low - 1;
    }

    static Result lookup(android.content.Context context, Track current, boolean forceRefresh) {
        Source source = Prefs.lyricSource(context);
        return LyricsCache.getOrFetch(context, current, source.id(), forceRefresh,
                () -> lookupRemote(current, source));
    }

    private static Result lookupRemote(Track current, Source source) {
        if (source == Source.LRCLIB) return lookupLrclib(current, 7000);
        if (source == Source.NETEASE) return lookupNetEase(current);
        if (source == Source.KUGOU) return lookupKugou(current);

        StringBuilder attempts = new StringBuilder();
        Result last = null;
        for (Source candidate : new Source[]{Source.LRCLIB, Source.NETEASE, Source.KUGOU}) {
            last = candidate == Source.LRCLIB ? lookupLrclib(current, 3500)
                    : candidate == Source.NETEASE ? lookupNetEase(current) : lookupKugou(current);
            if (!last.lines().isEmpty()) {
                return attempts.length() == 0 ? last
                        : new Result(last.lines(), last.match(), attempts + " · " + last.message());
            }
            if (attempts.length() > 0) attempts.append(" · ");
            attempts.append(last.message());
        }
        return new Result(Collections.emptyList(), last == null ? "" : last.match(), attempts.toString());
    }

    private static Result lookupLrclib(Track current, int timeoutMs) {
        List<Line> result = Collections.emptyList();
        String found = "", message;
        try {
            String query = "https://lrclib.net/api/get?track_name=" + encode(current.title())
                    + "&artist_name=" + encode(current.artist())
                    + (current.album().isEmpty() ? "" : "&album_name=" + encode(current.album()))
                    + (current.duration() < 500 || current.duration() > 3600000 ? "" : "&duration=" + Math.round(current.duration() / 1000.0));
            JSONObject song = fetch(query, timeoutMs);
            if (song == null && !current.album().isEmpty()) {
                song = fetch(query.replace("&album_name=" + encode(current.album()), ""), timeoutMs);
            }
            if (song == null) {
                message = "No match (HTTP 404)";
            } else {
                found = song.optString("trackName") + " / " + song.optString("artistName")
                        + " · " + song.optDouble("duration") + " s · ID " + song.optLong("id");
                result = parse(song.optString("syncedLyrics", ""), current);
                message = result.isEmpty() ? "Match has no synced lyrics" : "Synced lyrics";
            }
        } catch (Exception error) {
            message = "Lookup failed: " + error.getClass().getSimpleName() + " · " + error.getMessage();
        }
        return new Result(result, found, "LRCLIB · " + message);
    }

    private static Result lookupNetEase(Track current) {
        List<Line> result = Collections.emptyList();
        String found = "", message;
        try {
            JSONObject search = fetch(NETEASE + "cloudsearch/pc?type=1&offset=0&limit=10&s="
                    + encode(current.title() + " " + current.artist()), 3000);
            if (search == null) {
                message = "No search results";
            } else if (search.optInt("code") != 200) {
                message = "Search code " + search.optInt("code");
            } else {
                JSONObject data = search.optJSONObject("result");
                JSONArray songs = data == null ? null : data.optJSONArray("songs");
                if (songs == null) {
                    message = "No search results";
                } else {
                    String album = normalize(current.album());
                    JSONObject best = null;
                    long bestScore = Long.MAX_VALUE;
                    for (int i = 0; i < songs.length(); i++) {
                        JSONObject song = songs.optJSONObject(i);
                        if (song == null || song.optLong("id") <= 0
                                || !titleMatches(current.title(), song.optString("name"))) continue;
                        JSONArray artists = song.optJSONArray("ar");
                        if (artists == null) artists = song.optJSONArray("artists");
                        boolean artistFound = current.artist().isEmpty();
                        StringBuilder names = new StringBuilder();
                        for (int j = 0; artists != null && j < artists.length(); j++) {
                            JSONObject entry = artists.optJSONObject(j);
                            String name = entry == null ? "" : entry.optString("name");
                            if (artistMatches(current.artist(), name)) artistFound = true;
                            names.append(normalize(name));
                        }
                        if (!artistFound && !artistMatches(current.artist(), names.toString())) continue;

                        long length = song.optLong("dt", song.optLong("duration"));
                        long difference = current.duration() > 0 && length > 0
                                ? Math.abs(current.duration() - length) : 0;
                        if (difference > MAX_DURATION_DIFF_MS) continue;
                        JSONObject release = song.optJSONObject("al");
                        if (release == null) release = song.optJSONObject("album");
                        boolean albumMatches = release != null
                                && album.equals(normalize(release.optString("name")));
                        String candidateName = song.optString("name");
                        long score = difference;
                        if (hasEditionSuffix(candidateName) && !hasEditionSuffix(current.title())) score += 5000;
                        if (!baseTitle(candidateName).equals(baseTitle(current.title()))) score += 1000;
                        if (!albumMatches) score += 1000;
                        if (score < bestScore) {
                            best = song;
                            bestScore = score;
                        }
                    }
                    if (best == null) {
                        message = "No matching track";
                    } else {
                        long id = best.optLong("id");
                        JSONObject response = fetch(NETEASE
                                + "song/lyric?os=pc&lv=-1&kv=-1&tv=-1&id=" + id, 3000);
                        JSONObject lrc = response == null ? null : response.optJSONObject("lrc");
                        result = lrc == null ? Collections.emptyList() : parse(lrc.optString("lyric"), current);
                        found = best.optString("name") + " · ID " + id;
                        message = result.isEmpty() ? "Match has no synced lyrics" : "Synced lyrics";
                    }
                }
            }
        } catch (Exception error) {
            message = "Lookup failed: " + error.getClass().getSimpleName() + " · " + error.getMessage();
        }
        return new Result(result, found, "NetEase · " + message);
    }

    private static Result lookupKugou(Track current) {
        List<Line> result = Collections.emptyList();
        String found = "", message;
        try {
            JSONObject search = fetch(KUGOU + "search?ver=1&man=yes&client=mobi&keyword="
                    + encode(current.title() + " " + current.artist()), 3000);
            if (search == null) {
                message = "No search results";
            } else if (search.optInt("status") != 200) {
                message = "Search code " + search.optInt("status");
            } else {
                JSONArray candidates = search.optJSONArray("candidates");
                if (candidates == null || candidates.length() == 0) {
                    message = "No search results";
                } else {
                    JSONObject best = null;
                    long bestScore = Long.MAX_VALUE;
                    for (int i = 0; i < candidates.length(); i++) {
                        JSONObject candidate = candidates.optJSONObject(i);
                        if (candidate == null || candidate.optLong("id") <= 0
                                || !titleMatches(current.title(), candidate.optString("song"))
                                || !artistMatches(current.artist(), candidate.optString("singer"))) continue;
                        long length = candidate.optLong("duration");
                        long difference = current.duration() > 0 && length > 0
                                ? Math.abs(current.duration() - length) : 0;
                        if (difference > MAX_DURATION_DIFF_MS) continue;
                        String candidateName = candidate.optString("song");
                        long score = difference;
                        if (hasEditionSuffix(candidateName) && !hasEditionSuffix(current.title())) score += 5000;
                        if (!baseTitle(candidateName).equals(baseTitle(current.title()))) score += 1000;
                        if (score < bestScore) {
                            best = candidate;
                            bestScore = score;
                        }
                    }
                    if (best == null) {
                        message = "No matching track";
                    } else {
                        long id = best.optLong("id");
                        String accesskey = best.optString("accesskey");
                        if (accesskey.isEmpty()) {
                            message = "Match has no lyrics key";
                        } else {
                            JSONObject response = fetch(KUGOU_LYRICS + "?ver=1&client=pc&id=" + id
                                    + "&accesskey=" + encode(accesskey) + "&fmt=lrc&charset=utf8", 3000);
                            String content = response == null ? "" : response.optString("content");
                            String lrc = content.isEmpty() ? ""
                                    : new String(java.util.Base64.getMimeDecoder().decode(content),
                                    StandardCharsets.UTF_8);
                            if (lrc.startsWith("\uFEFF")) lrc = lrc.substring(1);
                            result = parse(lrc, current);
                            found = best.optString("song") + " · " + best.optString("singer")
                                    + " · ID " + id;
                            message = result.isEmpty() ? "Match has no synced lyrics" : "Synced lyrics";
                        }
                    }
                }
            }
        } catch (Exception error) {
            message = "Lookup failed: " + error.getClass().getSimpleName() + " · " + error.getMessage();
        }
        return new Result(result, found, "Kugou · " + message);
    }

    private static boolean titleMatches(String title, String candidate) {
        String wanted = baseTitle(title);
        String found = baseTitle(candidate);
        if (wanted.isEmpty() || found.isEmpty()) return false;
        if (wanted.equals(found)) return true;
        // Tolerate edition suffixes that are not bracketed, e.g. "Yellow - Live".
        return wanted.length() >= 4 && found.length() >= 4
                && (found.contains(wanted) || wanted.contains(found));
    }

    private static String baseTitle(String value) {
        String text = value == null ? "" : value;
        text = text.replaceAll("(?i)\\s*[\\(\\[（【].*?[\\)\\]）】]", " ");
        text = text.replaceAll("(?i)\\s+[-–—]\\s+(live|remaster(ed)?|acoustic|version|edit|mix|mono|stereo)\\b.*$", " ");
        String base = normalize(text);
        return base.isEmpty() ? normalize(value) : base;
    }

    private static boolean hasEditionSuffix(String title) {
        String text = title == null ? "" : title;
        String lower = text.toLowerCase(Locale.ROOT);
        if (lower.matches(".*\\b(live|remix|cover|karaoke|instrumental|acoustic|demo|edit|version|mix)\\b.*")) {
            return true;
        }
        return text.contains("现场") || text.contains("翻唱") || text.contains("伴奏")
                || text.contains("纯音乐") || text.contains("女声版") || text.contains("男声版")
                || text.contains("DJ版") || text.contains("混音") || text.contains("重制");
    }

    private static boolean artistMatches(String artist, String singer) {
        String wanted = normalize(artist);
        String found = normalize(singer);
        if (wanted.isEmpty()) return true;
        if (found.isEmpty()) return false;
        if (wanted.equals(found)) return true;
        if (wanted.length() >= 3 && found.length() >= 3
                && (found.contains(wanted) || wanted.contains(found))) return true;
        for (String part : artist.split("[,&/;、，]|\\s+(?i:feat\\.?|ft\\.?|featuring)\\s+")) {
            String piece = normalize(part);
            if (!piece.isEmpty() && (piece.equals(found)
                    || (piece.length() >= 3 && found.contains(piece))
                    || (found.length() >= 3 && piece.contains(found)))) return true;
        }
        return false;
    }

    private static String normalize(String value) {
        return java.text.Normalizer.normalize(value == null ? "" : value, java.text.Normalizer.Form.NFKC)
                .toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{M}\\p{N}]", "");
    }

    private static JSONObject fetch(String url, int timeoutMs) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        try {
            connection.setConnectTimeout(timeoutMs);
            connection.setReadTimeout(timeoutMs);
            connection.setRequestProperty("User-Agent", "Now Lyrics/1.1 (Android)");
            int code = connection.getResponseCode();
            if (code == 404) return null;
            if (code != 200) throw new java.io.IOException("HTTP " + code);
            try (InputStream stream = connection.getInputStream()) {
                java.io.ByteArrayOutputStream body = new java.io.ByteArrayOutputStream();
                byte[] buffer = new byte[4096];
                int read;
                while ((read = stream.read(buffer)) != -1) body.write(buffer, 0, read);
                return new JSONObject(new String(body.toByteArray(), StandardCharsets.UTF_8));
            }
        } finally {
            connection.disconnect();
        }
    }

    private static List<Line> parse(String lrc) {
        ArrayList<Line> result = new ArrayList<>();
        Matcher offsetTag = OFFSET.matcher(lrc);
        long offset = offsetTag.find() ? Long.parseLong(offsetTag.group(1)) : 0;
        for (String row : lrc.split("\\R")) {
            Matcher tags = TIME.matcher(row);
            String words = TIME.matcher(row).replaceAll("").trim();
            while (tags.find()) {
                String fraction = tags.group(3);
                long millis = fraction == null ? 0 : Long.parseLong((fraction + "00").substring(0, 3));
                long stamp = Long.parseLong(tags.group(1)) * 60000 + Long.parseLong(tags.group(2)) * 1000;
                result.add(new Line(Math.max(0, stamp + millis - offset), words));
            }
        }
        result.sort(Comparator.comparingLong(Line::time));
        return result;
    }

    private static List<Line> parse(String lrc, Track track) {
        List<Line> parsed = parse(lrc);
        if (parsed.isEmpty()) return parsed;
        ArrayList<Line> cleaned = new ArrayList<>(parsed.size());
        for (Line line : parsed) {
            if (isCredit(line.text())) continue;
            if (line.time() < 30000 && isTitleHeader(line.text(), track)) continue;
            cleaned.add(line);
        }
        return cleaned;
    }

    private static boolean isCredit(String text) {
        String trimmed = text == null ? "" : text.trim();
        if (trimmed.isEmpty()) return false;
        String lower = trimmed.toLowerCase(Locale.ROOT);
        for (String label : new String[]{"lyrics", "composed", "written", "produced",
                "arranged", "music", "words", "mixed", "mastered", "recorded",
                "engineered", "performed"}) {
            if (lower.startsWith(label)) {
                String rest = lower.substring(label.length()).trim();
                if (rest.startsWith("by") || rest.startsWith(":") || rest.startsWith("：")) return true;
            }
        }
        for (String label : new String[]{"作词", "作曲", "编曲", "制作人", "监制", "出品",
                "录音", "混音", "母带", "和声", "吉他", "贝斯", "鼓", "键盘", "弦乐",
                "词", "曲", "op", "sp"}) {
            if (lower.startsWith(label)) {
                String rest = trimmed.substring(label.length()).trim();
                if (rest.startsWith(":") || rest.startsWith("：")) return true;
            }
        }
        return false;
    }

    private static boolean isTitleHeader(String text, Track track) {
        String title = baseTitle(track.title());
        String artist = normalize(track.artist());
        if (title.isEmpty()) return false;
        if (!text.contains(" - ") && !text.contains(" – ") && !text.contains(" — ")) return false;
        String line = normalize(text);
        if (!line.contains(title)) return false;
        if (!artist.isEmpty() && !line.contains(artist)) return false;
        return text.length() <= track.title().length() + track.artist().length() + 24;
    }

    private static String value(MediaMetadata data, String... keys) {
        for (String key : keys) {
            String value = data.getString(key);
            if (value != null && !value.isEmpty()) return value;
        }
        return "";
    }

    private static String encode(String text) throws java.io.UnsupportedEncodingException {
        return URLEncoder.encode(text, "UTF-8");
    }

}
