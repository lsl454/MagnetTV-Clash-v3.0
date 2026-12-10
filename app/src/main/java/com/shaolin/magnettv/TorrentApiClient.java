package com.shaolin.magnettv;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * v1.1 提速版客户端：
 * 1. 内置 IP 直连 + 国内可达高频 HTTP/HTTPS/UDP Tracker，并支持启动后后台同步最新 IP Tracker 清单；
 * 2. 解析出 40 位 InfoHash 后，直接用纯净 Hash 构造流地址并异步触发 preload 抢拉片头分片；
 * 3. 智能剔除广告短片，退出播放时一键清空所有活跃种子归还 64MB 内存。
 */
public final class TorrentApiClient {

    // 精选高频 Tracker（含 IP 直连与 HTTP/HTTPS/UDP 多协议互补，防止单一 UDP 或域名被运营商污染）
    private static final String[] BUILTIN_TRACKERS = new String[]{
            "http://1337.abcvg.info:80/announce",
            "https://tracker.tamersunion.org:443/announce",
            "https://tracker.renfei.net:443/announce",
            "https://tracker.gbitt.info:443/announce",
            "http://tracker.gbitt.info:80/announce",
            "http://tracker.opentrackr.org:1337/announce",
            "udp://tracker.opentrackr.org:1337/announce",
            "udp://open.stealth.si:80/announce",
            "udp://exodus.desync.com:6969/announce",
            "udp://tracker.torrent.eu.org:451/announce",
            "udp://tracker.openbittorrent.com:6969/announce",
            "http://tracker.openbittorrent.com:80/announce",
            "udp://opentracker.io:6969/announce",
            "udp://open.demonii.com:1337/announce",
            "udp://explodie.org:6969/announce",
            "http://open.acgnxtracker.com:80/announce",
            "https://tracker.bt4g.com:443/announce"
    };

    private static volatile List<String> dynamicIpTrackers = Collections.emptyList();

    private static final String[] VIDEO_EXTS = new String[]{
            ".mkv", ".mp4", ".avi", ".ts", ".m2ts", ".mov", ".webm", ".flv", ".wmv", ".rmvb", ".mpg", ".mpeg"
    };

    public static final class TorrentFileItem {
        public final int id;
        public final String path;
        public final String displayName;
        public final long length;

        public TorrentFileItem(int id, String path, long length) {
            this.id = id;
            this.path = path != null ? path : ("video_" + id + ".mp4");
            int slash = this.path.lastIndexOf('/');
            this.displayName = slash >= 0 && slash < this.path.length() - 1
                    ? this.path.substring(slash + 1) : this.path;
            this.length = length;
        }
    }

    public static final class TorrentLiveStat {
        public String hash = "";
        public String title = "";
        public long downloadSpeedBps = 0L;
        public int activePeers = 0;
        public int totalPeers = 0;
        public long cacheUsedBytes = 0L;
        public final List<TorrentFileItem> files = new ArrayList<TorrentFileItem>();
    }

    private TorrentApiClient() {}

    public static String getBuiltinTrackersNewline() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < BUILTIN_TRACKERS.length; i++) {
            if (i > 0) sb.append('\n');
            sb.append(BUILTIN_TRACKERS[i]);
        }
        List<String> dyn = dynamicIpTrackers;
        for (String t : dyn) {
            sb.append('\n').append(t);
        }
        return sb.toString();
    }

    /**
     * 后台静默拉取每日更新的免 DNS 污染纯 IP Tracker 清单（3 秒超时，失败自动回退内置清单）
     */
    public static void refreshDynamicIpTrackersAsync() {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                String[] mirrors = new String[]{
                        "https://cdn.jsdelivr.net/gh/ngosang/trackerslist@master/trackers_best_ip.txt",
                        "https://fastly.jsdelivr.net/gh/XIU2/TrackersListCollection@master/best.txt"
                };
                for (String m : mirrors) {
                    try {
                        String txt = httpGet(m, 3500);
                        if (txt != null && txt.contains("announce")) {
                            List<String> parsed = new ArrayList<String>();
                            String[] lines = txt.split("\n");
                            for (String line : lines) {
                                String tr = line.trim();
                                if ((tr.startsWith("udp://") || tr.startsWith("http://") || tr.startsWith("https://"))
                                        && parsed.size() < 25) {
                                    parsed.add(tr);
                                }
                            }
                            if (!parsed.isEmpty()) {
                                dynamicIpTrackers = parsed;
                                return;
                            }
                        }
                    } catch (Exception ignored) {
                    }
                }
            }
        }, "sync-ip-trackers");
        t.setDaemon(true);
        t.start();
    }

    public static boolean isDirectHttpStream(String rawInput) {
        if (rawInput == null) return false;
        String s = rawInput.trim().toLowerCase(Locale.US);
        if (!s.startsWith("http://") && !s.startsWith("https://")) return false;
        int q = s.indexOf('?');
        String clean = q >= 0 ? s.substring(0, q) : s;
        return !clean.endsWith(".torrent");
    }

    /**
     * 标准化磁力链接并注入多协议 + 纯 IP Tracker（即便原磁力自带冷门 Tracker 也补充优选 Tracker）
     */
    public static String normalizeMagnetOrLink(String rawInput) {
        if (rawInput == null) return "";
        String trimmed = rawInput.trim();
        if (trimmed.isEmpty()) return "";

        if (trimmed.matches("^[0-9a-fA-F]{40}$") || trimmed.matches("^[A-Za-z2-7]{32}$")) {
            trimmed = "magnet:?xt=urn:btih:" + trimmed;
        }

        if (trimmed.toLowerCase(Locale.US).startsWith("magnet:?")) {
            StringBuilder sb = new StringBuilder(trimmed);
            List<String> dyn = dynamicIpTrackers;
            for (String tr : dyn) {
                appendTrackerIfMissing(sb, trimmed, tr);
            }
            for (String tr : BUILTIN_TRACKERS) {
                appendTrackerIfMissing(sb, trimmed, tr);
            }
            return sb.toString();
        }
        return trimmed;
    }

    private static void appendTrackerIfMissing(StringBuilder sb, String existing, String tracker) {
        try {
            String enc = URLEncoder.encode(tracker, "UTF-8");
            if (!existing.contains(enc) && !existing.contains(tracker)) {
                sb.append("&tr=").append(enc);
            }
        } catch (Exception ignored) {
        }
    }

    public static TorrentLiveStat addTorrentNoSave(String normalizedLink, int timeoutMs) throws Exception {
        JSONObject req = new JSONObject();
        req.put("action", "add");
        req.put("link", normalizedLink);
        req.put("save_to_db", false);
        String resp = httpPostJson("http://127.0.0.1:" + TorrServerDaemon.LOCAL_PORT + "/torrents",
                req.toString(), timeoutMs);
        return parseStatusJson(resp);
    }

    public static TorrentLiveStat fetchStatByLink(String hashOrLink) {
        try {
            String enc = URLEncoder.encode(hashOrLink, "UTF-8");
            String url = "http://127.0.0.1:" + TorrServerDaemon.LOCAL_PORT + "/stream/fname?link=" + enc + "&stat";
            String resp = httpGet(url, 3500);
            TorrentLiveStat st = parseStatusJson(resp);
            if (st != null && !st.hash.isEmpty()) {
                long filled = fetchCacheFilledBytes(st.hash);
                if (filled > 0L) {
                    st.cacheUsedBytes = filled;
                }
            }
            return st;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 命中视频文件后立即异步触发引擎 preload，抢在 ExoPlayer 建连前全速并发拉取片头与索引块
     */
    public static void triggerPreloadAsync(final String hashOrLink, final int fileId) {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    String enc = URLEncoder.encode(hashOrLink, "UTF-8");
                    String url = "http://127.0.0.1:" + TorrServerDaemon.LOCAL_PORT
                            + "/stream/preload.mkv?link=" + enc + "&index=" + fileId + "&preload";
                    httpGet(url, 15000);
                } catch (Exception ignored) {
                }
            }
        }, "bt-preload");
        t.setDaemon(true);
        t.start();
    }

    private static long fetchCacheFilledBytes(String hash) {
        try {
            JSONObject req = new JSONObject();
            req.put("action", "get");
            req.put("hash", hash);
            String resp = httpPostJson("http://127.0.0.1:" + TorrServerDaemon.LOCAL_PORT + "/cache",
                    req.toString(), 1500);
            if (resp == null || resp.isEmpty()) return 0L;
            JSONObject obj = new JSONObject(resp);
            long filled = obj.optLong("Filled", obj.optLong("filled", 0L));
            if (filled > 0L) return filled;
            JSONObject torr = obj.optJSONObject("Torrent");
            if (torr != null) {
                return torr.optLong("loaded_size", torr.optLong("preloaded_bytes", 0L));
            }
        } catch (Exception ignored) {
        }
        return 0L;
    }

    public static void removeAllTorrents() {
        try {
            JSONObject listReq = new JSONObject();
            listReq.put("action", "list");
            String resp = httpPostJson("http://127.0.0.1:" + TorrServerDaemon.LOCAL_PORT + "/torrents",
                    listReq.toString(), 2000);
            if (resp != null && resp.trim().startsWith("[")) {
                JSONArray arr = new JSONArray(resp);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject item = arr.optJSONObject(i);
                    if (item == null) continue;
                    String hash = item.optString("hash", "");
                    if (!hash.isEmpty()) {
                        dropAndRemoveHash(hash);
                    }
                }
            }
        } catch (Exception ignored) {
        }
    }

    public static void dropAndRemoveHash(String hash) {
        if (hash == null || hash.isEmpty()) return;
        try {
            JSONObject dropReq = new JSONObject();
            dropReq.put("action", "drop");
            dropReq.put("hash", hash);
            httpPostJson("http://127.0.0.1:" + TorrServerDaemon.LOCAL_PORT + "/torrents", dropReq.toString(), 1500);
        } catch (Exception ignored) {
        }
        try {
            JSONObject remReq = new JSONObject();
            remReq.put("action", "rem");
            remReq.put("hash", hash);
            httpPostJson("http://127.0.0.1:" + TorrServerDaemon.LOCAL_PORT + "/torrents", remReq.toString(), 1500);
        } catch (Exception ignored) {
        }
    }

    public static TorrentFileItem chooseBestVideoFile(List<TorrentFileItem> files, int requestedId) {
        if (files == null || files.isEmpty()) return null;
        if (requestedId > 0) {
            for (TorrentFileItem f : files) {
                if (f.id == requestedId) return f;
            }
        }

        List<TorrentFileItem> videos = new ArrayList<TorrentFileItem>();
        long maxVideoLen = 0L;
        for (TorrentFileItem f : files) {
            if (isVideoFilename(f.displayName)) {
                videos.add(f);
                if (f.length > maxVideoLen) maxVideoLen = f.length;
            }
        }

        if (!videos.isEmpty()) {
            long minMainThreshold = maxVideoLen / 4L;
            for (TorrentFileItem v : videos) {
                if (v.length >= minMainThreshold) {
                    return v;
                }
            }
            return videos.get(0);
        }

        TorrentFileItem largest = files.get(0);
        for (TorrentFileItem f : files) {
            if (f.length > largest.length) largest = f;
        }
        return largest;
    }

    public static List<TorrentFileItem> filterPlayableFiles(List<TorrentFileItem> files) {
        List<TorrentFileItem> out = new ArrayList<TorrentFileItem>();
        if (files == null) return out;
        for (TorrentFileItem f : files) {
            if (isVideoFilename(f.displayName) || f.length >= 15L * 1024L * 1024L) {
                out.add(f);
            }
        }
        if (out.isEmpty()) out.addAll(files);
        return out;
    }

    /**
     * 优先用纯净 40 位 InfoHash 构造流地址，避免超长带 Tracker 的磁力链接被二次编码出错
     */
    public static String buildLocalStreamUrl(String hash, String fallbackLink, TorrentFileItem file) {
        try {
            String ext = extractSafeExt(file.displayName);
            String key = (hash != null && !hash.isEmpty()) ? hash : fallbackLink;
            String encKey = URLEncoder.encode(key, "UTF-8");
            return "http://127.0.0.1:" + TorrServerDaemon.LOCAL_PORT
                    + "/stream/video" + ext + "?link=" + encKey + "&index=" + file.id + "&play";
        } catch (Exception e) {
            return "http://127.0.0.1:" + TorrServerDaemon.LOCAL_PORT + "/stream/video.mkv?index=" + file.id + "&play";
        }
    }

    private static String extractSafeExt(String name) {
        if (name == null) return ".mkv";
        String lower = name.toLowerCase(Locale.US);
        for (String ext : VIDEO_EXTS) {
            if (lower.endsWith(ext)) return ext;
        }
        return ".mkv";
    }

    private static boolean isVideoFilename(String name) {
        if (name == null) return false;
        String lower = name.toLowerCase(Locale.US);
        for (String ext : VIDEO_EXTS) {
            if (lower.endsWith(ext)) return true;
        }
        return false;
    }

    private static TorrentLiveStat parseStatusJson(String json) {
        if (json == null || json.trim().isEmpty()) return null;
        try {
            JSONObject obj = new JSONObject(json);
            TorrentLiveStat st = new TorrentLiveStat();
            st.hash = obj.optString("hash", "");
            st.title = obj.optString("title", obj.optString("name", ""));
            st.downloadSpeedBps = (long) obj.optDouble("download_speed", 0.0);
            st.activePeers = obj.optInt("active_peers", 0);
            st.totalPeers = obj.optInt("total_peers", st.activePeers + obj.optInt("pending_peers", 0));
            st.cacheUsedBytes = obj.optLong("loaded_size", obj.optLong("preloaded_bytes", 0L));
            if (st.cacheUsedBytes > TorrServerDaemon.RAM_CACHE_BYTES) {
                st.cacheUsedBytes = TorrServerDaemon.RAM_CACHE_BYTES;
            }

            JSONArray arr = obj.optJSONArray("file_stats");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject fObj = arr.optJSONObject(i);
                    if (fObj == null) continue;
                    int id = fObj.optInt("id", i + 1);
                    String path = fObj.optString("path", "video_" + id + ".mp4");
                    long len = fObj.optLong("length", 0L);
                    st.files.add(new TorrentFileItem(id, path, len));
                }
            }
            return st;
        } catch (Exception e) {
            return null;
        }
    }

    private static String httpGet(String urlStr, int timeoutMs) throws Exception {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(Math.min(timeoutMs, 5000));
            conn.setReadTimeout(timeoutMs);
            int code = conn.getResponseCode();
            InputStream is = code >= 200 && code < 400 ? conn.getInputStream() : conn.getErrorStream();
            return readStreamString(is);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String httpPostJson(String urlStr, String jsonBody, int timeoutMs) throws Exception {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(Math.min(timeoutMs, 5000));
            conn.setReadTimeout(timeoutMs);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            byte[] bodyBytes = jsonBody.getBytes(StandardCharsets.UTF_8);
            OutputStream os = conn.getOutputStream();
            os.write(bodyBytes);
            os.flush();
            os.close();
            int code = conn.getResponseCode();
            InputStream is = code >= 200 && code < 400 ? conn.getInputStream() : conn.getErrorStream();
            return readStreamString(is);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String readStreamString(InputStream is) throws Exception {
        if (is == null) return "";
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = is.read(buf)) != -1) {
            bos.write(buf, 0, n);
        }
        is.close();
        return new String(bos.toByteArray(), StandardCharsets.UTF_8);
    }
}
