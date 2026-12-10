package com.shaolin.magnettv;

import android.content.Context;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * v1.1 家宽穿透提速版引擎守护：
 * 1. 保持 UseDisk=false + 64MB 纯内存环形缓存池（0 视频落盘）；
 * 2. 将单种子并发连接上限从 25 提升至 110，突破大种子群（400+ 节点）只连十几个节点的瓶颈；
 * 3. 开启微量上传（限速 200KB/s，DisableUpload=false），解除其他 BT 客户端的 Tit-for-Tat 反吸血 Choke；
 * 4. 开启 ResponsiveMode=true（无需等整块大分片校验完即可边收 16KB 边播）、PreloadCache=2%、ReaderReadAHead=95%；
 * 5. 开启 UPnP 端口映射与局域网节点发现 (LPD)，并按网卡真实情况智能启停公网 IPv6；
 * 6. 保留 <200KB 的热 DHT 路由表目录，避免每次切片重新冷启动 DHT。
 */
public final class TorrServerDaemon {

    public static final int LOCAL_PORT = 18090;
    public static final long RAM_CACHE_BYTES = 64L * 1024L * 1024L; // 64MB 环形缓存池

    private static final String TRACKERS_MIRROR_URL =
            "https://cdn.jsdelivr.net/gh/ngosang/trackerslist@master/trackers_best_ip.txt";

    private final Context appContext;
    private Process process;
    private volatile boolean ready = false;
    private volatile String lastError = "";

    // 可在 :8899 网页端实时热更新的网络参数
    private volatile int connectionsLimit = 110;
    private volatile boolean enableIpv6;
    private volatile boolean forceEncrypt = false;
    private volatile int uploadLimitKb = 200;
    private volatile String activeProxyUrl = "";
    private volatile String activeProxyMode = "full";

    public TorrServerDaemon(Context context) {
        this.appContext = context.getApplicationContext();
        this.enableIpv6 = NetworkUtils.hasGlobalIpv6();
    }

    public boolean isReady() {
        return ready && isProcessAlive();
    }

    public String getLastError() {
        return lastError;
    }

    public int getConnectionsLimit() { return connectionsLimit; }
    public boolean isEnableIpv6() { return enableIpv6; }
    public boolean isForceEncrypt() { return forceEncrypt; }
    public int getUploadLimitKb() { return uploadLimitKb; }

    private boolean isProcessAlive() {
        if (process == null) return false;
        try {
            process.exitValue();
            return false;
        } catch (IllegalThreadStateException running) {
            return true;
        }
    }

    private File getDhtRuntimeDir() {
        File dir = new File(appContext.getFilesDir(), "ts_dht_runtime");
        if (!dir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        return dir;
    }

    public synchronized boolean ensureStarted() {
        if (isReady() && pingEcho()) {
            return true;
        }
        stopDaemonProcessOnly();

        // 每次启动检测一次当前网络是否有真实公网 IPv6
        this.enableIpv6 = NetworkUtils.hasGlobalIpv6();

        File nativeDir = new File(appContext.getApplicationInfo().nativeLibraryDir);
        File binFile = new File(nativeDir, "libtorrserver.so");
        if (!binFile.exists()) {
            lastError = "未找到引擎二进制: " + binFile.getAbsolutePath();
            return false;
        }
        if (!binFile.canExecute()) {
            //noinspection ResultOfMethodCallIgnored
            binFile.setExecutable(true, true);
        }

        // 保留 ts_dht_runtime 下极小的 DHT 节点缓存防冷启动，仅防止异常文件膨胀（超过 2MB 则自动重置）
        File runtimeDir = getDhtRuntimeDir();
        if (NetworkUtils.getDirSizeBytes(runtimeDir) > 2L * 1024L * 1024L) {
            NetworkUtils.deleteDirContents(runtimeDir);
        }

        writeSettingsFile(new File(runtimeDir, "settings.json"));

        try {
            java.util.List<String> cmdArgs = new java.util.ArrayList<String>();
            cmdArgs.add(binFile.getAbsolutePath());
            cmdArgs.add("--ip");
            cmdArgs.add("127.0.0.1");
            cmdArgs.add("--port");
            cmdArgs.add(String.valueOf(LOCAL_PORT));
            cmdArgs.add("--path");
            cmdArgs.add(runtimeDir.getAbsolutePath());
            if (activeProxyUrl != null && !activeProxyUrl.isEmpty()) {
                cmdArgs.add("--proxyurl");
                cmdArgs.add(activeProxyUrl);
                cmdArgs.add("--proxymode");
                cmdArgs.add(activeProxyMode != null && !activeProxyMode.isEmpty() ? activeProxyMode : "full");
            }
            ProcessBuilder pb = new ProcessBuilder(cmdArgs);
            pb.directory(runtimeDir);
            pb.redirectErrorStream(true);
            pb.environment().put("GOMEMLIMIT", "155MiB");
            pb.environment().put("GOGC", "50");
            pb.environment().put("GODEBUG", "madvdontneed=1");

            process = pb.start();
            final Process procRef = process;
            Thread logDrainer = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        BufferedReader br = new BufferedReader(
                                new InputStreamReader(procRef.getInputStream(), StandardCharsets.UTF_8));
                        while (br.readLine() != null) {
                            // 排空输出管道防死锁，不写任何磁盘日志
                        }
                    } catch (Exception ignored) {
                    }
                }
            }, "ts-stdout-drain");
            logDrainer.setDaemon(true);
            logDrainer.start();

            for (int i = 0; i < 45; i++) {
                if (pingEcho()) {
                    pushSettingsViaApi();
                    ready = true;
                    lastError = "";
                    return true;
                }
                if (!isProcessAlive()) {
                    lastError = "引擎进程提前退出";
                    break;
                }
                Thread.sleep(200);
            }
        } catch (Exception e) {
            lastError = "启动引擎异常: " + e.getMessage();
        }
        return false;
    }

    public synchronized void stopDaemonProcessOnly() {
        ready = false;
        if (process != null) {
            try {
                process.destroy();
            } catch (Exception ignored) {
            }
            process = null;
        }
    }

    /**
     * 重启引擎进程释放全部 64MB 物理内存页，同时保留热 DHT 路由表
     */
    public synchronized void softRestartReclaimRam() {
        stopDaemonProcessOnly();
        NetworkUtils.deleteDirContents(appContext.getCacheDir());
        ensureStarted();
    }

    /**
     * 用户手动点击“彻底重置”时，连同配置与临时目录一并清零重建
     */
    public synchronized void hardResetMemory() {
        stopDaemonProcessOnly();
        NetworkUtils.deleteDirContents(appContext.getCacheDir());
        NetworkUtils.deleteDirContents(getDhtRuntimeDir());
        ensureStarted();
    }

    /**
     * 供 :8899 网页端实时热调优网络穿透参数，无需重启 App
     */
    /**
     * 当 Clash 代理开关或代理范围 (full / tracker / peers) 变更时，热重启 BT 引擎挂载/卸载本地 SOCKS5H 隧道
     */
    public synchronized boolean applyProxyTunnel(boolean useClash, String proxyMode) {
        String desiredUrl = useClash ? ("socks5h://127.0.0.1:" + ClashDaemon.MIXED_PORT) : "";
        String desiredMode = (proxyMode != null && !proxyMode.isEmpty()) ? proxyMode : "full";
        boolean changed = !desiredUrl.equals(this.activeProxyUrl) || !desiredMode.equals(this.activeProxyMode);
        this.activeProxyUrl = desiredUrl;
        this.activeProxyMode = desiredMode;
        if (changed || !isReady()) {
            stopDaemonProcessOnly();
            return ensureStarted();
        }
        return true;
    }

    public boolean isProxyTunnelAttached() {
        return activeProxyUrl != null && !activeProxyUrl.isEmpty();
    }

    public synchronized boolean applyLiveTuning(int connLimit, boolean ipv6, boolean encrypt, int upKb) {
        this.connectionsLimit = Math.max(25, Math.min(200, connLimit));
        this.enableIpv6 = ipv6;
        this.forceEncrypt = encrypt;
        this.uploadLimitKb = Math.max(0, Math.min(2048, upKb));
        writeSettingsFile(new File(getDhtRuntimeDir(), "settings.json"));
        return pushSettingsViaApi();
    }

    private JSONObject buildBtSetsJson() throws Exception {
        JSONObject s = new JSONObject();
        s.put("CacheSize", RAM_CACHE_BYTES);
        s.put("ReaderReadAHead", 95);
        s.put("PreloadCache", 2);
        s.put("UseDisk", false);
        s.put("TorrentsSavePath", "");
        s.put("RemoveCacheOnDrop", true);
        s.put("ResponsiveMode", true);
        s.put("ForceEncrypt", forceEncrypt);
        s.put("RetrackersMode", 1);
        s.put("TrackersListURL", TRACKERS_MIRROR_URL);
        s.put("DefaultTrackers", TorrentApiClient.getBuiltinTrackersNewline());
        s.put("TorrentDisconnectTimeout", 30);
        s.put("EnableDebug", false);
        s.put("EnableDLNA", false);
        s.put("EnableRutorSearch", false);
        s.put("EnableIPv6", enableIpv6);
        s.put("EnableLPD", true);
        s.put("DisableTCP", false);
        s.put("DisableUTP", false);
        s.put("DisableUPNP", false);
        s.put("DisableDHT", false);
        s.put("DisablePEX", false);
        s.put("DisableUpload", uploadLimitKb <= 0);
        s.put("DownloadRateLimit", 0);
        s.put("UploadRateLimit", Math.max(50, uploadLimitKb));
        s.put("ConnectionsLimit", connectionsLimit);
        s.put("PeersListenPort", 0);
        return s;
    }

    private void writeSettingsFile(File file) {
        FileOutputStream fos = null;
        try {
            JSONObject root = new JSONObject();
            root.put("BitTorr", buildBtSetsJson());
            fos = new FileOutputStream(file);
            fos.write(root.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
        } finally {
            if (fos != null) {
                try { fos.close(); } catch (Exception ignored) {}
            }
        }
    }

    private boolean pushSettingsViaApi() {
        HttpURLConnection conn = null;
        try {
            JSONObject req = new JSONObject();
            req.put("action", "set");
            req.put("sets", buildBtSetsJson());
            byte[] bytes = req.toString().getBytes(StandardCharsets.UTF_8);

            URL url = new URL("http://127.0.0.1:" + LOCAL_PORT + "/settings");
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(2500);
            conn.setReadTimeout(2500);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            OutputStream os = conn.getOutputStream();
            os.write(bytes);
            os.flush();
            os.close();
            int code = conn.getResponseCode();
            return code >= 200 && code < 300;
        } catch (Exception e) {
            return false;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    public boolean pingEcho() {
        HttpURLConnection conn = null;
        try {
            URL url = new URL("http://127.0.0.1:" + LOCAL_PORT + "/echo");
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(1000);
            conn.setReadTimeout(1000);
            return conn.getResponseCode() == 200;
        } catch (Exception e) {
            return false;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }
}
