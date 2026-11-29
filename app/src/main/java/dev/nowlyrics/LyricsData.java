package dev.nowlyrics;

import android.media.MediaMetadata;
import android.media.session.PlaybackState;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class LyricsData {
    private static final String NETEASE = "https://music.163.com/api/";
    private static final String KUGOU = "https://krcs.kugou.com/";
    private static final String KUGOU_LYRICS = "https://lyrics.kugou.com/download";
    private static final String YOUTUBE_MUSIC = "https://music.youtube.com/youtubei/v1/";
    private static final String YOUTUBE_SONGS = "EgWKAQIIAWoMEA4QChADEAQQCRAF";
    private static final String YOUTUBE_MOBILE_CLIENT = "7.21.50";
    private static final String YOUTUBE_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
            + "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36";
    private static final long MAX_DURATION_DIFF_MS = 8000;
    static final String AUTO_LABEL = "Auto (LRCLIB, NetEase, Kugou, YouTube Music)";
    private static final Pattern TIME = Pattern.compile("\\[(\\d+):(\\d{2})(?:[.:](\\d{1,3}))?\\]");
    private static final Pattern OFFSET = Pattern.compile("(?im)^\\[offset:([+-]?\\d+)\\]");
    record Track(String title, String artist, String album, long duration, String id, String packageName) {}
    record Line(long time, String text) {}
    record YtCandidate(String videoId, String title, String artist, String album, long duration) {}

    record Result(List<Line> lines, String match, String message) {}

    enum Source {
        AUTO("auto", "Auto"),
        LRCLIB("lrclib", "LRCLIB"),
        NETEASE("netease", "NetEase"),
        KUGOU("kugou", "Kugou"),
        YOUTUBE("youtube", "YouTube Music");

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

    static Track track(MediaMetadata metadata, String packageName) {
        Track current = metadata == null ? null : new Track(
                value(metadata, MediaMetadata.METADATA_KEY_TITLE, MediaMetadata.METADATA_KEY_DISPLAY_TITLE),
                value(metadata, MediaMetadata.METADATA_KEY_ARTIST, MediaMetadata.METADATA_KEY_ALBUM_ARTIST),
                value(metadata, MediaMetadata.METADATA_KEY_ALBUM),
                metadata.getLong(MediaMetadata.METADATA_KEY_DURATION),
                value(metadata, MediaMetadata.METADATA_KEY_MEDIA_ID),
                packageName == null ? "" : packageName);
        if (current != null && current.title().isEmpty()) current = null;
        return current;
    }

    static float speed(PlaybackState state) {
        float speed = state == null ? 0f : state.getPlaybackSpeed();
        return speed > 0f ? speed : 1f;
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
        if (source == Source.YOUTUBE) return lookupYouTubeMusic(current);

        ArrayList<Source> order = new ArrayList<>();
        // Prefer YouTube Music's own timed lyrics when the track is playing there.
        if (youTubeVideoId(current) != null) order.add(Source.YOUTUBE);
        order.add(Source.LRCLIB);
        order.add(Source.NETEASE);
        order.add(Source.KUGOU);
        if (!order.contains(Source.YOUTUBE)) order.add(Source.YOUTUBE);

        StringBuilder attempts = new StringBuilder();
        Result last = null;
        for (Source candidate : order) {
            last = lookupSource(current, candidate);
            if (!last.lines().isEmpty()) {
                return attempts.length() == 0 ? last
                        : new Result(last.lines(), last.match(), attempts + " · " + last.message());
            }
            if (attempts.length() > 0) attempts.append(" · ");
            attempts.append(last.message());
        }
        return new Result(Collections.emptyList(), last == null ? "" : last.match(), attempts.toString());
    }

    private static Result lookupSource(Track current, Source source) {
        if (source == Source.LRCLIB) return lookupLrclib(current, 3500);
        if (source == Source.NETEASE) return lookupNetEase(current);
        if (source == Source.KUGOU) return lookupKugou(current);
        return lookupYouTubeMusic(current);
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

    private static Result lookupYouTubeMusic(Track current) {
        List<Line> result = Collections.emptyList();
        String found = "", message = "";
        try {
            String videoId = youTubeVideoId(current);
            if (videoId == null) {
                JSONObject search = youTubeSearch(current);
                if (search == null) {
                    message = "No search results";
                } else {
                    YtCandidate best = bestYouTubeCandidate(current, youTubeSearchItems(search));
                    if (best == null) {
                        message = "No matching track";
                    } else {
                        videoId = best.videoId();
                        found = best.title() + " · " + best.artist() + " · " + videoId;
                    }
                }
            } else {
                found = current.title() + " · " + current.artist() + " · " + videoId;
            }
            if (videoId != null) {
                String browseId = youTubeLyricsBrowseId(videoId);
                if (browseId == null) {
                    message = "No lyrics for this track";
                } else {
                    JSONObject page = youTubeBrowse(browseId);
                    if (page == null) {
                        message = "No lyrics page";
                    } else {
                        result = youTubeTimedLines(page);
                        message = result.isEmpty() ? "No timed lyrics" : "Synced lyrics";
                    }
                }
            }
        } catch (Exception error) {
            message = "Lookup failed: " + error.getClass().getSimpleName() + " · " + error.getMessage();
        }
        return new Result(result, found, "YouTube Music · " + message);
    }

    private static String youTubeVideoId(Track current) {
        String packageName = current.packageName() == null ? "" : current.packageName();
        if (!packageName.equals("com.google.android.apps.youtube.music")
                && !packageName.equals("com.google.android.youtube")) return null;
        String id = current.id() == null ? "" : current.id().trim();
        return id.matches("[A-Za-z0-9_-]{11}") ? id : null;
    }

    private static JSONObject youTubeSearch(Track current) throws Exception {
        JSONObject body = new JSONObject();
        body.put("query", (current.title() + " " + current.artist()).trim());
        body.put("params", YOUTUBE_SONGS);
        body.put("context", youTubeContext("WEB_REMIX", youTubeWebVersion()));
        return post(YOUTUBE_MUSIC + "search?prettyPrint=false", body, 3000);
    }

    private static JSONObject youTubeContext(String clientName, String clientVersion) throws Exception {
        JSONObject client = new JSONObject();
        client.put("clientName", clientName);
        client.put("clientVersion", clientVersion);
        client.put("hl", "en");
        client.put("gl", "US");
        if ("ANDROID_MUSIC".equals(clientName)) client.put("androidSdkVersion", 34);
        JSONObject context = new JSONObject();
        context.put("client", client);
        return context;
    }

    private static String youTubeWebVersion() {
        java.text.SimpleDateFormat format = new java.text.SimpleDateFormat("yyyyMMdd", Locale.US);
        format.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
        return "1." + format.format(new java.util.Date()) + ".01.00";
    }

    private static List<JSONObject> youTubeSearchItems(JSONObject response) {
        ArrayList<JSONObject> items = new ArrayList<>();
        JSONObject contents = response.optJSONObject("contents");
        if (contents == null) return items;
        JSONObject tabbed = contents.optJSONObject("tabbedSearchResultsRenderer");
        if (tabbed == null) {
            collectYouTubeShelfItems(contents, items);
            return items;
        }
        JSONArray tabs = tabbed.optJSONArray("tabs");
        for (int i = 0; tabs != null && i < tabs.length(); i++) {
            JSONObject tab = tabs.optJSONObject(i);
            JSONObject renderer = tab == null ? null : tab.optJSONObject("tabRenderer");
            JSONObject content = renderer == null ? null : renderer.optJSONObject("content");
            collectYouTubeShelfItems(content, items);
        }
        return items;
    }

    private static void collectYouTubeShelfItems(JSONObject content, List<JSONObject> items) {
        if (content == null) return;
        JSONObject sectionList = content.optJSONObject("sectionListRenderer");
        JSONArray sections = sectionList == null ? null : sectionList.optJSONArray("contents");
        for (int i = 0; sections != null && i < sections.length(); i++) {
            JSONObject section = sections.optJSONObject(i);
            JSONObject shelf = section == null ? null : section.optJSONObject("musicShelfRenderer");
            JSONArray contents = shelf == null ? null : shelf.optJSONArray("contents");
            for (int j = 0; contents != null && j < contents.length(); j++) {
                JSONObject item = contents.optJSONObject(j);
                if (item != null) items.add(item);
            }
        }
    }

    private static YtCandidate bestYouTubeCandidate(Track current, List<JSONObject> items) {
        YtCandidate best = null;
        long bestScore = Long.MAX_VALUE;
        String album = normalize(current.album());
        for (JSONObject item : items) {
            YtCandidate candidate = youTubeCandidate(item);
            if (candidate == null || candidate.videoId().isEmpty()
                    || !titleMatches(current.title(), candidate.title())
                    || !artistMatches(current.artist(), candidate.artist())) continue;
            long difference = current.duration() > 0 && candidate.duration() > 0
                    ? Math.abs(current.duration() - candidate.duration()) : 0;
            if (difference > MAX_DURATION_DIFF_MS) continue;
            long score = difference;
            if (hasEditionSuffix(candidate.title()) && !hasEditionSuffix(current.title())) score += 5000;
            if (!baseTitle(candidate.title()).equals(baseTitle(current.title()))) score += 1000;
            if (!album.isEmpty() && !album.equals(normalize(candidate.album()))) score += 1000;
            if (score < bestScore) {
                best = candidate;
                bestScore = score;
            }
        }
        return best;
    }

    private static YtCandidate youTubeCandidate(JSONObject item) {
        JSONObject renderer = item.optJSONObject("musicResponsiveListItemRenderer");
        if (renderer != null) {
            JSONArray flex = renderer.optJSONArray("flexColumns");
            JSONArray titleRuns = youTubeFlexRuns(flex, 0);
            JSONArray detailRuns = youTubeFlexRuns(flex, 1);
            String title = youTubeRunsText(titleRuns);
            String artist = "", album = "";
            long duration = 0;
            for (int i = 0; detailRuns != null && i < detailRuns.length(); i++) {
                JSONObject run = detailRuns.optJSONObject(i);
                if (run == null) continue;
                String text = run.optString("text");
                String pageType = youTubePageType(run);
                if ("MUSIC_PAGE_TYPE_ARTIST".equals(pageType)) {
                    artist = appendName(artist, text);
                } else if ("MUSIC_PAGE_TYPE_ALBUM".equals(pageType)) {
                    album = appendName(album, text);
                } else if (duration == 0 && text.matches("\\d{1,2}:\\d{2}(?::\\d{2})?")) {
                    duration = parseClock(text);
                }
            }
            String videoId = youTubeVideoIdFromRuns(titleRuns);
            if (videoId.isEmpty()) {
                JSONObject playlist = renderer.optJSONObject("playlistItemData");
                videoId = playlist == null ? "" : playlist.optString("videoId");
            }
            return new YtCandidate(videoId, title, artist, album, duration);
        }

        JSONObject two = item.optJSONObject("musicTwoColumnItemRenderer");
        if (two != null) {
            String title = youTubeRunsText(youTubeRuns(two.optJSONObject("title")));
            JSONArray subtitle = youTubeRuns(two.optJSONObject("subtitle"));
            String artist = "";
            long duration = 0;
            for (int i = 0; subtitle != null && i < subtitle.length(); i++) {
                JSONObject run = subtitle.optJSONObject(i);
                if (run == null) continue;
                String text = run.optString("text");
                if (duration == 0 && text.matches("\\d{1,2}:\\d{2}(?::\\d{2})?")) {
                    duration = parseClock(text);
                } else if (artist.isEmpty() && !text.contains("plays") && !text.equals(" • ")) {
                    artist = text;
                }
            }
            JSONObject navigation = two.optJSONObject("navigationEndpoint");
            JSONObject watch = navigation == null ? null : navigation.optJSONObject("watchEndpoint");
            String videoId = watch == null ? "" : watch.optString("videoId");
            return new YtCandidate(videoId, title, artist, "", duration);
        }
        return null;
    }

    private static JSONArray youTubeFlexRuns(JSONArray flex, int index) {
        JSONObject column = flex == null ? null : flex.optJSONObject(index);
        JSONObject renderer = column == null ? null
                : column.optJSONObject("musicResponsiveListItemFlexColumnRenderer");
        JSONObject text = renderer == null ? null : renderer.optJSONObject("text");
        return text == null ? null : text.optJSONArray("runs");
    }

    private static JSONArray youTubeRuns(JSONObject text) {
        return text == null ? null : text.optJSONArray("runs");
    }

    private static String youTubeRunsText(JSONArray runs) {
        StringBuilder text = new StringBuilder();
        for (int i = 0; runs != null && i < runs.length(); i++) {
            JSONObject run = runs.optJSONObject(i);
            if (run != null) text.append(run.optString("text"));
        }
        return text.toString().trim();
    }

    private static String youTubePageType(JSONObject node) {
        if (node == null) return "";
        String direct = youTubePageTypeFromBrowse(node);
        if (!direct.isEmpty()) return direct;
        JSONObject browse = node.optJSONObject("browseEndpoint");
        if (browse != null) return youTubePageTypeFromBrowse(browse);
        JSONObject navigation = node.optJSONObject("navigationEndpoint");
        browse = navigation == null ? null : navigation.optJSONObject("browseEndpoint");
        return youTubePageTypeFromBrowse(browse);
    }

    private static String youTubePageTypeFromBrowse(JSONObject browse) {
        if (browse == null) return "";
        JSONObject configs = browse.optJSONObject("browseEndpointContextSupportedConfigs");
        JSONObject music = configs == null ? null
                : configs.optJSONObject("browseEndpointContextMusicConfig");
        return music == null ? "" : music.optString("pageType");
    }

    private static String youTubeVideoIdFromRuns(JSONArray runs) {
        for (int i = 0; runs != null && i < runs.length(); i++) {
            JSONObject run = runs.optJSONObject(i);
            JSONObject navigation = run == null ? null : run.optJSONObject("navigationEndpoint");
            JSONObject watch = navigation == null ? null : navigation.optJSONObject("watchEndpoint");
            if (watch != null && !watch.optString("videoId").isEmpty()) return watch.optString("videoId");
        }
        return "";
    }

    private static String appendName(String current, String value) {
        String text = value == null ? "" : value.trim();
        if (text.isEmpty()) return current;
        return current.isEmpty() ? text : current + " " + text;
    }

    private static long parseClock(String value) {
        String[] parts = value == null ? new String[0] : value.trim().split(":");
        if (parts.length < 2 || parts.length > 3) return 0;
        long seconds = 0;
        try {
            for (String part : parts) seconds = seconds * 60 + Long.parseLong(part);
        } catch (NumberFormatException ignored) {
            return 0;
        }
        return seconds * 1000;
    }

    private static String youTubeLyricsBrowseId(String videoId) throws Exception {
        JSONObject body = new JSONObject();
        body.put("videoId", videoId);
        body.put("context", youTubeContext("WEB_REMIX", youTubeWebVersion()));
        JSONObject response = post(YOUTUBE_MUSIC + "next?prettyPrint=false", body, 3000);
        if (response == null) return null;
        String fallback = "";
        for (JSONObject tab : collectObjects(response, "tabRenderer")) {
            JSONObject endpoint = tab.optJSONObject("endpoint");
            JSONObject browse = endpoint == null ? null : endpoint.optJSONObject("browseEndpoint");
            if (browse == null) continue;
            String id = browse.optString("browseId");
            if ("MUSIC_PAGE_TYPE_TRACK_LYRICS".equals(youTubePageType(browse))) {
                if (!tab.optBoolean("unselectable", false) && !id.isEmpty()) return id;
                continue;
            }
            if (fallback.isEmpty() && id.startsWith("MPLYt")) fallback = id;
        }
        return fallback.isEmpty() ? null : fallback;
    }

    private static JSONObject youTubeBrowse(String browseId) throws Exception {
        JSONObject body = new JSONObject();
        body.put("browseId", browseId);
        body.put("context", youTubeContext("ANDROID_MUSIC", YOUTUBE_MOBILE_CLIENT));
        return post(YOUTUBE_MUSIC + "browse?prettyPrint=false", body, 3000,
                "X-YouTube-Client-Name", "21",
                "X-YouTube-Client-Version", YOUTUBE_MOBILE_CLIENT);
    }

    private static List<Line> youTubeTimedLines(JSONObject page) {
        JSONArray rows = findArray(page, "timedLyricsData");
        if (rows == null) return Collections.emptyList();
        ArrayList<Line> lines = new ArrayList<>();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null) continue;
            // Plain lyrics have no cueRange; skip them so Auto can try a timed source.
            JSONObject cue = row.optJSONObject("cueRange");
            if (cue == null) continue;
            long start = parseMilliseconds(cue.opt("startTimeMilliseconds"));
            if (start < 0) continue;
            String text = row.optString("lyricLine", "").trim();
            if (text.isEmpty() || isInstrumentalMarker(text)) continue;
            lines.add(new Line(start, text));
        }
        lines.sort(Comparator.comparingLong(Line::time));
        return lines;
    }

    private static boolean isInstrumentalMarker(String text) {
        return text.replaceAll("[\\s\\p{Punct}♪♫♬🎵🎶]", "").isEmpty();
    }

    private static long parseMilliseconds(Object value) {
        if (value instanceof Number) return ((Number) value).longValue();
        if (value instanceof String) {
            try {
                return Long.parseLong((String) value);
            } catch (NumberFormatException ignored) {
                return -1;
            }
        }
        return -1;
    }

    private static JSONArray findArray(Object node, String key) {
        if (node instanceof JSONObject) {
            JSONObject object = (JSONObject) node;
            JSONArray direct = object.optJSONArray(key);
            if (direct != null && direct.length() > 0) return direct;
            for (Iterator<String> keys = object.keys(); keys.hasNext();) {
                JSONArray found = findArray(object.opt(keys.next()), key);
                if (found != null) return found;
            }
        } else if (node instanceof JSONArray) {
            JSONArray array = (JSONArray) node;
            for (int i = 0; i < array.length(); i++) {
                JSONArray found = findArray(array.opt(i), key);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static List<JSONObject> collectObjects(Object node, String key) {
        ArrayList<JSONObject> objects = new ArrayList<>();
        collectObjects(node, key, objects);
        return objects;
    }

    private static void collectObjects(Object node, String key, List<JSONObject> objects) {
        if (node instanceof JSONObject) {
            JSONObject object = (JSONObject) node;
            JSONObject direct = object.optJSONObject(key);
            if (direct != null) objects.add(direct);
            for (Iterator<String> keys = object.keys(); keys.hasNext();) {
                String name = keys.next();
                if (name.equals(key)) continue;
                collectObjects(object.opt(name), key, objects);
            }
        } else if (node instanceof JSONArray) {
            JSONArray array = (JSONArray) node;
            for (int i = 0; i < array.length(); i++) {
                collectObjects(array.opt(i), key, objects);
            }
        }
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
            return readJson(connection);
        } finally {
            connection.disconnect();
        }
    }

    private static JSONObject post(String url, JSONObject body, int timeoutMs, String... headers)
            throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        try {
            connection.setConnectTimeout(timeoutMs);
            connection.setReadTimeout(timeoutMs);
            connection.setRequestMethod("POST");
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            connection.setRequestProperty("Accept", "*/*");
            connection.setRequestProperty("Origin", "https://music.youtube.com");
            connection.setRequestProperty("Referer", "https://music.youtube.com/");
            connection.setRequestProperty("User-Agent", YOUTUBE_UA);
            for (int i = 0; i + 1 < headers.length; i += 2) {
                connection.setRequestProperty(headers[i], headers[i + 1]);
            }
            byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
            connection.setFixedLengthStreamingMode(payload.length);
            try (OutputStream out = connection.getOutputStream()) {
                out.write(payload);
            }
            return readJson(connection);
        } finally {
            connection.disconnect();
        }
    }

    private static JSONObject readJson(HttpURLConnection connection) throws Exception {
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
