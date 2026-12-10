package com.shaolin.magnettv;

import org.json.JSONObject;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 电脑浏览器本地视频「免 U 盘、零落盘」流式直推桥接器：
 * 当遇到国内公网 BT 死种（仅迅雷/网盘可下）时，用户在电脑下载后直接把视频拖进 :8899 网页，
 * 电视 ExoPlayer 发起 HTTP 206 Range 请求 -> 本桥接器按需向电脑浏览器拉取 1MB 内存切片（双缓冲流水线预取）->
 * 实时写入播放器解码，支持 20GB+ MKV/MP4 秒开与任意进度条拖动，电视闪存占用严格为 0 字节。
 */
public final class PcFileStreamBridge {

    private static final int CHUNK_SIZE = 1024 * 1024; // 每次切片 1MB，双流水线仅占 2MB 内存

    private static final class ChunkTask {
        final long reqId;
        final String sessionId;
        final long offset;
        final int length;
        final CountDownLatch latch = new CountDownLatch(1);
        volatile byte[] data = null;
        volatile boolean cancelled = false;

        ChunkTask(long reqId, String sessionId, long offset, int length) {
            this.reqId = reqId;
            this.sessionId = sessionId;
            this.offset = offset;
            this.length = length;
        }
    }

    private volatile String activeSessionId = "";
    private volatile String activeFileName = "";
    private volatile long activeFileSize = 0L;
    private volatile long recentSpeedBps = 0L;
    private volatile long bytesWindowAcc = 0L;
    private volatile long windowStartMs = System.currentTimeMillis();

    private final AtomicLong reqIdGen = new AtomicLong(1L);
    private final LinkedBlockingQueue<ChunkTask> taskQueue = new LinkedBlockingQueue<ChunkTask>(16);
    private final ConcurrentHashMap<Long, ChunkTask> inflight = new ConcurrentHashMap<Long, ChunkTask>();

    public synchronized void registerSession(String sessionId, String fileName, long fileSize) {
        cancelAllPending();
        this.activeSessionId = sessionId != null ? sessionId : "";
        this.activeFileName = fileName != null ? fileName : "pc_video.mkv";
        this.activeFileSize = Math.max(0L, fileSize);
        this.recentSpeedBps = 0L;
        this.bytesWindowAcc = 0L;
        this.windowStartMs = System.currentTimeMillis();
    }

    public synchronized void clearSession() {
        this.activeSessionId = "";
        this.activeFileName = "";
        this.activeFileSize = 0L;
        this.recentSpeedBps = 0L;
        cancelAllPending();
    }

    public boolean isSessionActive(String sid) {
        return sid != null && !sid.isEmpty() && sid.equals(activeSessionId) && activeFileSize > 0L;
    }

    public String getActiveFileName() {
        return activeFileName;
    }

    public long getRecentSpeedBps() {
        long now = System.currentTimeMillis();
        if (now - windowStartMs > 3000L) {
            return 0L;
        }
        return recentSpeedBps;
    }

    private void cancelAllPending() {
        for (ChunkTask t : inflight.values()) {
            t.cancelled = true;
            t.latch.countDown();
        }
        inflight.clear();
        ChunkTask q;
        while ((q = taskQueue.poll()) != null) {
            q.cancelled = true;
            q.latch.countDown();
        }
    }

    /**
     * 电脑浏览器长轮询领取下一个 1MB 文件切片任务
     */
    public String pollNextTaskJson(String sessionId, long timeoutMs) {
        try {
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (System.currentTimeMillis() < deadline) {
                if (!isSessionActive(sessionId)) {
                    JSONObject dead = new JSONObject();
                    dead.put("hasTask", false);
                    dead.put("closed", true);
                    return dead.toString();
                }
                long wait = Math.max(50L, deadline - System.currentTimeMillis());
                ChunkTask task = taskQueue.poll(Math.min(wait, 1500L), TimeUnit.MILLISECONDS);
                if (task == null) {
                    continue;
                }
                if (task.cancelled || !sessionId.equals(task.sessionId)) {
                    inflight.remove(task.reqId);
                    continue;
                }
                JSONObject obj = new JSONObject();
                obj.put("hasTask", true);
                obj.put("reqId", task.reqId);
                obj.put("offset", task.offset);
                obj.put("length", task.length);
                return obj.toString();
            }
        } catch (Exception ignored) {
        }
        return "{\"hasTask\":false}";
    }

    /**
     * 电脑浏览器上传切片二进制字节，唤醒正在等待的 ExoPlayer 流线程
     */
    public boolean fulfillChunk(long reqId, byte[] rawBytes) {
        ChunkTask task = inflight.remove(reqId);
        if (task == null || task.cancelled) {
            return false;
        }
        task.data = rawBytes;
        task.latch.countDown();

        if (rawBytes != null) {
            long now = System.currentTimeMillis();
            synchronized (this) {
                bytesWindowAcc += rawBytes.length;
                long elapsed = now - windowStartMs;
                if (elapsed >= 800L) {
                    recentSpeedBps = (bytesWindowAcc * 1000L) / Math.max(1L, elapsed);
                    bytesWindowAcc = 0L;
                    windowStartMs = now;
                }
            }
        }
        return true;
    }

    private ChunkTask enqueueChunk(String sessionId, long offset, int length) throws InterruptedException {
        long id = reqIdGen.getAndIncrement();
        ChunkTask task = new ChunkTask(id, sessionId, offset, length);
        inflight.put(id, task);
        if (!taskQueue.offer(task, 10, TimeUnit.SECONDS)) {
            inflight.remove(id);
            return null;
        }
        return task;
    }

    private void cancelTask(ChunkTask task) {
        if (task == null) return;
        task.cancelled = true;
        inflight.remove(task.reqId);
        task.latch.countDown();
    }

    /**
     * 响应本地 ExoPlayer 的 HTTP GET (含 Range: bytes=start-end)，采用双块流水线零拷贝输出
     */
    public void streamToExoPlayer(String sessionId, String rangeHeader, OutputStream out) throws Exception {
        if (!isSessionActive(sessionId)) {
            String notFound = "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n";
            out.write(notFound.getBytes(StandardCharsets.UTF_8));
            out.flush();
            return;
        }

        final long fileSize = this.activeFileSize;
        long start = 0L;
        long end = fileSize - 1L;
        boolean isPartial = false;

        if (rangeHeader != null && rangeHeader.toLowerCase(Locale.US).startsWith("bytes=")) {
            isPartial = true;
            String spec = rangeHeader.substring(6).trim();
            int dash = spec.indexOf('-');
            if (dash >= 0) {
                String sPart = spec.substring(0, dash).trim();
                String ePart = spec.substring(dash + 1).trim();
                if (!sPart.isEmpty()) {
                    start = Long.parseLong(sPart);
                }
                if (!ePart.isEmpty()) {
                    end = Math.min(fileSize - 1L, Long.parseLong(ePart));
                }
            }
        }

        if (start < 0L || start >= fileSize || start > end) {
            String badRange = "HTTP/1.1 416 Requested Range Not Satisfiable\r\n"
                    + "Content-Range: bytes */" + fileSize + "\r\n"
                    + "Content-Length: 0\r\nConnection: close\r\n\r\n";
            out.write(badRange.getBytes(StandardCharsets.UTF_8));
            out.flush();
            return;
        }

        long contentLength = end - start + 1L;
        String mime = guessVideoMime(this.activeFileName);
        StringBuilder hdr = new StringBuilder();
        hdr.append(isPartial ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n");
        hdr.append("Content-Type: ").append(mime).append("\r\n");
        hdr.append("Accept-Ranges: bytes\r\n");
        if (isPartial) {
            hdr.append("Content-Range: bytes ").append(start).append('-').append(end).append('/').append(fileSize).append("\r\n");
        }
        hdr.append("Content-Length: ").append(contentLength).append("\r\n");
        hdr.append("Cache-Control: no-store\r\n");
        hdr.append("Connection: close\r\n\r\n");
        out.write(hdr.toString().getBytes(StandardCharsets.UTF_8));
        out.flush();

        ChunkTask current = null;
        ChunkTask next = null;
        try {
            int firstLen = (int) Math.min((long) CHUNK_SIZE, end - start + 1L);
            current = enqueueChunk(sessionId, start, firstLen);
            long nextOffset = start + firstLen;
            if (current != null && nextOffset <= end) {
                int secondLen = (int) Math.min((long) CHUNK_SIZE, end - nextOffset + 1L);
                next = enqueueChunk(sessionId, nextOffset, secondLen);
            }

            while (current != null) {
                boolean ok = current.latch.await(18, TimeUnit.SECONDS);
                inflight.remove(current.reqId);
                if (!ok || current.cancelled || current.data == null || !isSessionActive(sessionId)) {
                    break;
                }
                out.write(current.data);
                out.flush();

                if (next != null) {
                    long afterNext = next.offset + next.length;
                    current = next;
                    if (afterNext <= end) {
                        int len = (int) Math.min((long) CHUNK_SIZE, end - afterNext + 1L);
                        next = enqueueChunk(sessionId, afterNext, len);
                    } else {
                        next = null;
                    }
                } else {
                    current = null;
                }
            }
        } finally {
            cancelTask(current);
            cancelTask(next);
        }
    }

    private static String guessVideoMime(String name) {
        if (name == null) return "application/octet-stream";
        String lower = name.toLowerCase(Locale.US);
        if (lower.endsWith(".mp4") || lower.endsWith(".m4v") || lower.endsWith(".mov")) return "video/mp4";
        if (lower.endsWith(".mkv")) return "video/x-matroska";
        if (lower.endsWith(".webm")) return "video/webm";
        if (lower.endsWith(".ts") || lower.endsWith(".m2ts")) return "video/mp2t";
        if (lower.endsWith(".avi")) return "video/x-msvideo";
        if (lower.endsWith(".flv")) return "video/x-flv";
        return "application/octet-stream";
    }
}
