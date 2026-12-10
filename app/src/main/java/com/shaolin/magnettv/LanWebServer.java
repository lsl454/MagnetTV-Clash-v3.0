package com.shaolin.magnettv;

import android.content.Context;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 电视端 0.0.0.0:8899 局域网综合投屏与流桥接服务器：
 * 承载：1. 电脑/手机网页控制台；2. 磁力与直链推送；3. 电脑浏览器本地大视频 HTTP 206 Range 零落盘直推。
 */
public final class LanWebServer {

    public static final int WEB_PORT = 8899;

    private final Context appContext;
    private final AppController controller;
    private ServerSocket serverSocket;
    private ExecutorService pool;
    private volatile boolean running = false;
    private String cachedHtml = null;

    public LanWebServer(Context context, AppController controller) {
        this.appContext = context.getApplicationContext();
        this.controller = controller;
    }

    public synchronized void start() {
        if (running && serverSocket != null && !serverSocket.isClosed()) {
            return;
        }
        stop();
        running = true;
        pool = Executors.newCachedThreadPool();
        Thread acceptThread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    serverSocket = new ServerSocket();
                    serverSocket.setReuseAddress(true);
                    serverSocket.bind(new InetSocketAddress("0.0.0.0", WEB_PORT));
                    while (running && !serverSocket.isClosed()) {
                        final Socket client = serverSocket.accept();
                        pool.execute(new Runnable() {
                            @Override
                            public void run() {
                                handleClient(client);
                            }
                        });
                    }
                } catch (Exception ignored) {
                }
            }
        }, "lan-web-8899");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    public synchronized void stop() {
        running = false;
        if (serverSocket != null) {
            try { serverSocket.close(); } catch (Exception ignored) {}
            serverSocket = null;
        }
        if (pool != null) {
            pool.shutdownNow();
            pool = null;
        }
    }

    private void handleClient(Socket socket) {
        try {
            socket.setSoTimeout(30000);
            socket.setTcpNoDelay(true);
            BufferedInputStream in = new BufferedInputStream(socket.getInputStream(), 65536);
            OutputStream out = socket.getOutputStream();

            ByteArrayOutputStream headerBuf = new ByteArrayOutputStream();
            int state = 0;
            int b;
            while (headerBuf.size() < 16384 && (b = in.read()) != -1) {
                headerBuf.write(b);
                if ((state == 0 || state == 2) && b == '\r') state++;
                else if ((state == 1 || state == 3) && b == '\n') state++;
                else state = 0;
                if (state == 4) break;
            }
            String headerStr = new String(headerBuf.toByteArray(), StandardCharsets.UTF_8);
            String[] lines = headerStr.split("\r\n");
            if (lines.length == 0 || lines[0].isEmpty()) {
                socket.close();
                return;
            }

            String[] reqParts = lines[0].split(" ");
            if (reqParts.length < 2) {
                socket.close();
                return;
            }
            String method = reqParts[0].toUpperCase(Locale.US);
            String rawPath = reqParts[1];
            int qIdx = rawPath.indexOf('?');
            String path = qIdx >= 0 ? rawPath.substring(0, qIdx) : rawPath;
            String queryStr = qIdx >= 0 && qIdx < rawPath.length() - 1 ? rawPath.substring(qIdx + 1) : "";
            Map<String, String> queryParams = parseQueryParams(queryStr);

            int contentLength = 0;
            String rangeHeader = null;
            for (int i = 1; i < lines.length; i++) {
                String lower = lines[i].toLowerCase(Locale.US);
                if (lower.startsWith("content-length:")) {
                    try {
                        contentLength = Integer.parseInt(lines[i].substring(15).trim());
                    } catch (Exception ignored) {}
                } else if (lower.startsWith("range:")) {
                    rangeHeader = lines[i].substring(6).trim();
                }
            }

            if ("OPTIONS".equals(method)) {
                writeResponse(out, "200 OK", "text/plain; charset=utf-8", new byte[0]);
                socket.close();
                return;
            }

            // 1. 本地 ExoPlayer 拉取电脑浏览器直推视频流（HTTP 206 Range）
            if ("GET".equals(method) && path.startsWith("/api/pcfile/stream/")) {
                socket.setSoTimeout(60000);
                String sid = queryParams.get("sid");
                controller.getPcBridge().streamToExoPlayer(sid, rangeHeader, out);
                return;
            }

            // 2. 电脑浏览器上传 1MB 二进制视频切片（原始字节，不做 UTF-8 字符串转换防破坏二进制数据）
            if ("POST".equals(method) && "/api/pcfile/upload".equals(path)) {
                byte[] rawChunk = readExactBytes(in, contentLength, 4 * 1024 * 1024);
                long reqId = 0L;
                try {
                    String rStr = queryParams.get("reqId");
                    if (rStr != null) reqId = Long.parseLong(rStr);
                } catch (Exception ignored) {}
                boolean ok = controller.getPcBridge().fulfillChunk(reqId, rawChunk);
                String resp = ok ? "{\"ok\":true}" : "{\"ok\":false}";
                writeResponse(out, "200 OK", "application/json; charset=utf-8", resp.getBytes(StandardCharsets.UTF_8));
                return;
            }

            // 3. 电脑浏览器长轮询下一个待切片任务
            if ("GET".equals(method) && "/api/pcfile/poll".equals(path)) {
                String sid = queryParams.get("sid");
                String taskJson = controller.getPcBridge().pollNextTaskJson(sid, 12000L);
                writeResponse(out, "200 OK", "application/json; charset=utf-8", taskJson.getBytes(StandardCharsets.UTF_8));
                return;
            }

            // 常规 JSON / HTML 路由
            byte[] bodyBytes = readExactBytes(in, contentLength, 2 * 1024 * 1024);
            String bodyStr = bodyBytes.length > 0 ? new String(bodyBytes, StandardCharsets.UTF_8) : "";

            if ("GET".equals(method) && ("/".equals(path) || "/index.html".equals(path))) {
                byte[] htmlBytes = loadIndexHtml().getBytes(StandardCharsets.UTF_8);
                writeResponse(out, "200 OK", "text/html; charset=utf-8", htmlBytes);
            } else if ("GET".equals(method) && "/api/status".equals(path)) {
                String json = controller.buildStatusJson();
                writeResponse(out, "200 OK", "application/json; charset=utf-8", json.getBytes(StandardCharsets.UTF_8));
            } else if ("POST".equals(method) && "/api/pcfile/register".equals(path)) {
                JSONObject req = new JSONObject(bodyStr.isEmpty() ? "{}" : bodyStr);
                String sid = req.optString("sessionId", String.valueOf(System.currentTimeMillis()));
                String name = req.optString("name", "pc_video.mkv");
                long size = req.optLong("size", 0L);
                JSONObject resp = new JSONObject();
                if (size <= 0L) {
                    resp.put("ok", false);
                    resp.put("error", "文件大小无效");
                } else {
                    controller.getPcBridge().registerSession(sid, name, size);
                    String ext = extractSafeExt(name);
                    String localStreamUrl = "http://127.0.0.1:" + WEB_PORT + "/api/pcfile/stream/video" + ext + "?sid=" + sid;
                    controller.requestPlayWithTitleFromAnyThread(localStreamUrl, 1, "[电脑直推] " + name);
                    resp.put("ok", true);
                    resp.put("sessionId", sid);
                }
                writeResponse(out, "200 OK", "application/json; charset=utf-8", resp.toString().getBytes(StandardCharsets.UTF_8));
            } else if ("POST".equals(method) && "/api/play".equals(path)) {
                JSONObject req = new JSONObject(bodyStr.isEmpty() ? "{}" : bodyStr);
                String url = req.optString("url", "").trim();
                int fileIdx = req.optInt("fileIndex", -1);
                JSONObject resp = new JSONObject();
                if (url.isEmpty()) {
                    resp.put("ok", false);
                    resp.put("error", "链接不能为空");
                } else {
                    controller.getPcBridge().clearSession();
                    controller.requestPlayFromAnyThread(url, fileIdx);
                    resp.put("ok", true);
                }
                writeResponse(out, "200 OK", "application/json; charset=utf-8", resp.toString().getBytes(StandardCharsets.UTF_8));
            } else if ("POST".equals(method) && "/api/control".equals(path)) {
                JSONObject req = new JSONObject(bodyStr.isEmpty() ? "{}" : bodyStr);
                String action = req.optString("action", "");
                controller.dispatchRemoteControl(action, req);
                JSONObject resp = new JSONObject();
                resp.put("ok", true);
                writeResponse(out, "200 OK", "application/json; charset=utf-8", resp.toString().getBytes(StandardCharsets.UTF_8));
            } else if ("POST".equals(method) && "/api/tuning".equals(path)) {
                JSONObject req = new JSONObject(bodyStr.isEmpty() ? "{}" : bodyStr);
                int connLim = req.optInt("connectionsLimit", 110);
                boolean ipv6 = req.optBoolean("enableIpv6", false);
                boolean enc = req.optBoolean("forceEncrypt", false);
                int upKb = req.optInt("uploadLimitKb", 200);
                boolean ok = controller.getDaemon().applyLiveTuning(connLim, ipv6, enc, upKb);
                JSONObject resp = new JSONObject();
                resp.put("ok", ok);
                writeResponse(out, "200 OK", "application/json; charset=utf-8", resp.toString().getBytes(StandardCharsets.UTF_8));
            } else if ("GET".equals(method) && "/api/clash/status".equals(path)) {
                String json = controller.getClashDaemon().buildClashStatusJson().toString();
                writeResponse(out, "200 OK", "application/json; charset=utf-8", json.getBytes(StandardCharsets.UTF_8));
            } else if ("POST".equals(method) && "/api/clash/toggle".equals(path)) {
                JSONObject req = new JSONObject(bodyStr.isEmpty() ? "{}" : bodyStr);
                boolean enable = req.optBoolean("enabled", false);
                String mode = req.optString("proxyMode", "full");
                String subUrl = req.optString("subUrl", "");
                ClashDaemon clash = controller.getClashDaemon();
                boolean clashOk = clash.setConfigAndToggle(enable, mode, subUrl);
                controller.getDaemon().applyProxyTunnel(clash.isActiveForBt(), clash.getProxyMode());
                JSONObject resp = clash.buildClashStatusJson();
                resp.put("ok", !enable || clashOk);
                writeResponse(out, "200 OK", "application/json; charset=utf-8", resp.toString().getBytes(StandardCharsets.UTF_8));
            } else if ("POST".equals(method) && "/api/clash/update-sub".equals(path)) {
                JSONObject req = new JSONObject(bodyStr.isEmpty() ? "{}" : bodyStr);
                String subUrl = req.optString("subUrl", "");
                ClashDaemon clash = controller.getClashDaemon();
                String err = clash.fetchAndSaveSubscription(subUrl);
                if (clash.isEnabled()) {
                    controller.getDaemon().applyProxyTunnel(clash.isActiveForBt(), clash.getProxyMode());
                }
                JSONObject resp = clash.buildClashStatusJson();
                resp.put("ok", err.isEmpty());
                resp.put("error", err);
                writeResponse(out, "200 OK", "application/json; charset=utf-8", resp.toString().getBytes(StandardCharsets.UTF_8));
            } else if ("POST".equals(method) && "/api/clash/import-yaml".equals(path)) {
                JSONObject req = new JSONObject(bodyStr.isEmpty() ? "{}" : bodyStr);
                String yamlContent = req.optString("yaml", "");
                ClashDaemon clash = controller.getClashDaemon();
                String err = clash.importRawYaml(yamlContent);
                if (clash.isEnabled()) {
                    controller.getDaemon().applyProxyTunnel(clash.isActiveForBt(), clash.getProxyMode());
                }
                JSONObject resp = clash.buildClashStatusJson();
                resp.put("ok", err.isEmpty());
                resp.put("error", err);
                writeResponse(out, "200 OK", "application/json; charset=utf-8", resp.toString().getBytes(StandardCharsets.UTF_8));
            } else if ("POST".equals(method) && "/api/clash/select".equals(path)) {
                JSONObject req = new JSONObject(bodyStr.isEmpty() ? "{}" : bodyStr);
                String nodeName = req.optString("name", "");
                ClashDaemon clash = controller.getClashDaemon();
                boolean ok = clash.selectNode(nodeName);
                JSONObject resp = clash.buildClashStatusJson();
                resp.put("ok", ok);
                writeResponse(out, "200 OK", "application/json; charset=utf-8", resp.toString().getBytes(StandardCharsets.UTF_8));
            } else if ("POST".equals(method) && "/api/clash/delay".equals(path)) {
                ClashDaemon clash = controller.getClashDaemon();
                clash.testAllNodeDelays();
                JSONObject resp = clash.buildClashStatusJson();
                resp.put("ok", true);
                writeResponse(out, "200 OK", "application/json; charset=utf-8", resp.toString().getBytes(StandardCharsets.UTF_8));
            } else {
                writeResponse(out, "404 Not Found", "text/plain; charset=utf-8", "Not Found".getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception ignored) {
        } finally {
            try { socket.close(); } catch (Exception ignored) {}
        }
    }

    private static byte[] readExactBytes(InputStream in, int len, int maxAllowed) throws Exception {
        if (len <= 0 || len > maxAllowed) return new byte[0];
        byte[] buf = new byte[len];
        int total = 0;
        while (total < len) {
            int r = in.read(buf, total, len - total);
            if (r == -1) break;
            total += r;
        }
        if (total == len) return buf;
        byte[] trimmed = new byte[total];
        System.arraycopy(buf, 0, trimmed, 0, total);
        return trimmed;
    }

    private static Map<String, String> parseQueryParams(String query) {
        Map<String, String> map = new HashMap<String, String>();
        if (query == null || query.isEmpty()) return map;
        String[] pairs = query.split("&");
        for (String pair : pairs) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                try {
                    String k = URLDecoder.decode(pair.substring(0, eq), "UTF-8");
                    String v = eq < pair.length() - 1 ? URLDecoder.decode(pair.substring(eq + 1), "UTF-8") : "";
                    map.put(k, v);
                } catch (Exception ignored) {}
            }
        }
        return map;
    }

    private static String extractSafeExt(String name) {
        if (name == null) return ".mkv";
        int dot = name.lastIndexOf('.');
        if (dot >= 0 && name.length() - dot <= 6) {
            return name.substring(dot).toLowerCase(Locale.US);
        }
        return ".mkv";
    }

    private void writeResponse(OutputStream out, String status, String contentType, byte[] body) throws Exception {
        String headers = "HTTP/1.1 " + status + "\r\n"
                + "Content-Type: " + contentType + "\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Cache-Control: no-store\r\n"
                + "Access-Control-Allow-Origin: *\r\n"
                + "Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n"
                + "Access-Control-Allow-Headers: Content-Type, Range\r\n"
                + "Connection: close\r\n\r\n";
        out.write(headers.getBytes(StandardCharsets.UTF_8));
        if (body.length > 0) {
            out.write(body);
        }
        out.flush();
    }

    private synchronized String loadIndexHtml() {
        if (cachedHtml != null) return cachedHtml;
        try {
            InputStream is = appContext.getAssets().open("web/index.html");
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = is.read(buf)) != -1) {
                bos.write(buf, 0, n);
            }
            is.close();
            cachedHtml = new String(bos.toByteArray(), StandardCharsets.UTF_8);
            return cachedHtml;
        } catch (Exception e) {
            return "<html><body>Web UI Load Error</body></html>";
        }
    }
}
