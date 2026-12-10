package com.shaolin.magnettv;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 全局状态与跨线程调度中心（v2.0 三通道融合版）：
 * 统一调度：1. 本地 64MB 内存满血 BT；2. 电脑浏览器零安装本地视频流式直推；3. 云盘/局域网 HTTP 直链。
 */
public final class AppController {

    public interface PlayerCommandListener {
        void onRemoteTogglePlayPause();
        void onRemoteSeekTo(long positionMs);
        void onRemoteSeekDelta(long deltaMs);
        void onRemoteSelectFile(int fileId);
        void onRemoteStopAndExit();
    }

    private static AppController instance;

    public static synchronized AppController get(Context context) {
        if (instance == null) {
            instance = new AppController(context.getApplicationContext());
        }
        return instance;
    }

    private final Context appContext;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ClashDaemon clashDaemon;
    private final TorrServerDaemon daemon;
    private final PcFileStreamBridge pcBridge;
    private final LanWebServer webServer;

    private WeakReference<Activity> activeActivityRef = new WeakReference<Activity>(null);
    private WeakReference<PlayerCommandListener> playerListenerRef = new WeakReference<PlayerCommandListener>(null);

    private volatile String stateLabel = "空闲待命";
    private volatile String currentTitle = "当前未在播放";
    private volatile String activeHash = "";
    private volatile int selectedFileId = -1;
    private volatile long positionMs = 0L;
    private volatile long durationMs = 0L;
    private volatile long downloadSpeedBps = 0L;
    private volatile int activePeers = 0;
    private volatile int totalPeers = 0;
    private volatile long cacheUsedBytes = 0L;
    private volatile List<TorrentApiClient.TorrentFileItem> currentFiles = Collections.emptyList();

    private AppController(Context appContext) {
        this.appContext = appContext;
        NetworkUtils.deleteDirContents(appContext.getCacheDir());
        this.clashDaemon = new ClashDaemon(appContext);
        this.daemon = new TorrServerDaemon(appContext);
        this.pcBridge = new PcFileStreamBridge();
        this.webServer = new LanWebServer(appContext, this);
    }

    public ClashDaemon getClashDaemon() {
        return clashDaemon;
    }

    public TorrServerDaemon getDaemon() {
        return daemon;
    }

    public PcFileStreamBridge getPcBridge() {
        return pcBridge;
    }

    public void startBackgroundServicesAsync(final Runnable onUpdated) {
        webServer.start();
        TorrentApiClient.refreshDynamicIpTrackersAsync();
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                if (clashDaemon.isEnabled()) {
                    clashDaemon.startIfEnabled();
                }
                daemon.applyProxyTunnel(clashDaemon.isActiveForBt(), clashDaemon.getProxyMode());
                if (onUpdated != null) {
                    mainHandler.post(onUpdated);
                }
            }
        }, "init-services");
        t.setDaemon(true);
        t.start();
    }

    public void setActiveActivity(Activity activity) {
        this.activeActivityRef = new WeakReference<Activity>(activity);
    }

    public void setPlayerListener(PlayerCommandListener listener) {
        this.playerListenerRef = new WeakReference<PlayerCommandListener>(listener);
    }

    public void updatePlaybackTelemetry(String stateLabel, String title, long posMs, long durMs) {
        this.stateLabel = stateLabel;
        if (title != null && !title.isEmpty()) {
            this.currentTitle = title;
        }
        this.positionMs = Math.max(0L, posMs);
        this.durationMs = Math.max(0L, durMs);
    }

    public void updateTorrentTelemetry(String hash, int fileId, long speedBps, int activePeers,
                                       int totalPeers, long cacheBytes,
                                       List<TorrentApiClient.TorrentFileItem> files) {
        if (hash != null) this.activeHash = hash;
        if (fileId > 0) this.selectedFileId = fileId;
        this.downloadSpeedBps = Math.max(0L, speedBps);
        this.activePeers = Math.max(0, activePeers);
        this.totalPeers = Math.max(0, totalPeers);
        this.cacheUsedBytes = Math.max(0L, cacheBytes);
        if (files != null) {
            this.currentFiles = new ArrayList<TorrentApiClient.TorrentFileItem>(files);
        }
    }

    public void resetTelemetryIdle() {
        this.stateLabel = "空闲待命";
        this.currentTitle = "当前未在播放";
        this.activeHash = "";
        this.selectedFileId = -1;
        this.positionMs = 0L;
        this.durationMs = 0L;
        this.downloadSpeedBps = 0L;
        this.activePeers = 0;
        this.totalPeers = 0;
        this.cacheUsedBytes = 0L;
        this.currentFiles = Collections.emptyList();
    }

    public void requestPlayFromAnyThread(final String rawUrl, final int fileIndex) {
        requestPlayWithTitleFromAnyThread(rawUrl, fileIndex, "");
    }

    public void requestPlayWithTitleFromAnyThread(final String rawUrl, final int fileIndex, final String customTitle) {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                Activity fg = activeActivityRef.get();
                Context launcher = fg != null ? fg : appContext;
                Intent intent = new Intent(launcher, PlayerActivity.class);
                intent.putExtra(PlayerActivity.EXTRA_RAW_URL, rawUrl);
                intent.putExtra(PlayerActivity.EXTRA_FILE_INDEX, fileIndex);
                if (customTitle != null && !customTitle.isEmpty()) {
                    intent.putExtra(PlayerActivity.EXTRA_CUSTOM_TITLE, customTitle);
                }
                if (fg == null) {
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                }
                launcher.startActivity(intent);
            }
        });
    }

    public void dispatchRemoteControl(final String action, final JSONObject payload) {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                PlayerCommandListener listener = playerListenerRef.get();
                if ("stop".equals(action)) {
                    pcBridge.clearSession();
                    if (listener != null) {
                        listener.onRemoteStopAndExit();
                    } else {
                        purgeMemoryAsync(null);
                    }
                    return;
                }
                if (listener == null) return;
                if ("toggle".equals(action)) {
                    listener.onRemoteTogglePlayPause();
                } else if ("seek".equals(action)) {
                    listener.onRemoteSeekTo(payload.optLong("positionMs", 0L));
                } else if ("seekDelta".equals(action)) {
                    listener.onRemoteSeekDelta(payload.optLong("deltaMs", 0L));
                } else if ("selectFile".equals(action)) {
                    int idx = payload.optInt("index", -1);
                    if (idx > 0) listener.onRemoteSelectFile(idx);
                }
            }
        });
    }

    public void purgeMemoryAsync(final Runnable onDoneMainThread) {
        pcBridge.clearSession();
        resetTelemetryIdle();
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                TorrentApiClient.removeAllTorrents();
                long[] mem = getSystemRamMb();
                if (mem[0] > 0 && mem[0] < 380) {
                    daemon.softRestartReclaimRam();
                }
                System.gc();
                if (onDoneMainThread != null) {
                    mainHandler.post(onDoneMainThread);
                }
            }
        }, "purge-ram");
        t.setDaemon(true);
        t.start();
    }

    public long[] getSystemRamMb() {
        try {
            ActivityManager am = (ActivityManager) appContext.getSystemService(Context.ACTIVITY_SERVICE);
            ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
            if (am != null) {
                am.getMemoryInfo(mi);
                return new long[]{mi.availMem / (1024L * 1024L), mi.totalMem / (1024L * 1024L)};
            }
        } catch (Exception ignored) {
        }
        return new long[]{0L, 0L};
    }

    public String buildStatusJson() {
        try {
            long[] ram = getSystemRamMb();
            long pcSpeed = pcBridge.getRecentSpeedBps();
            long effectiveSpeed = pcSpeed > 0L ? pcSpeed : downloadSpeedBps;

            JSONObject obj = new JSONObject();
            obj.put("engineReady", daemon.isReady());
            obj.put("stateLabel", stateLabel);
            obj.put("title", currentTitle);
            obj.put("hash", activeHash);
            obj.put("selectedFileId", selectedFileId);
            obj.put("positionMs", positionMs);
            obj.put("durationMs", durationMs);
            obj.put("downloadSpeedBps", effectiveSpeed);
            obj.put("activePeers", activePeers);
            obj.put("totalPeers", totalPeers);
            obj.put("cacheUsedBytes", cacheUsedBytes);
            obj.put("cacheLimitBytes", TorrServerDaemon.RAM_CACHE_BYTES);
            obj.put("availRamMb", ram[0]);
            obj.put("totalRamMb", ram[1]);
            obj.put("connectionsLimit", daemon.getConnectionsLimit());
            obj.put("enableIpv6", daemon.isEnableIpv6());
            obj.put("forceEncrypt", daemon.isForceEncrypt());
            obj.put("uploadLimitKb", daemon.getUploadLimitKb());
            obj.put("detectedGlobalIpv6", NetworkUtils.hasGlobalIpv6());
            obj.put("clashEnabled", clashDaemon.isEnabled());
            obj.put("clashRunning", clashDaemon.isRunning());
            obj.put("clashNode", clashDaemon.getSelectedNode());
            obj.put("clashMode", clashDaemon.getProxyMode());
            obj.put("clashStatus", clashDaemon.getStatusMessage());
            obj.put("btProxyAttached", daemon.isProxyTunnelAttached());

            JSONArray arr = new JSONArray();
            List<TorrentApiClient.TorrentFileItem> snapshot = currentFiles;
            for (TorrentApiClient.TorrentFileItem f : snapshot) {
                JSONObject fObj = new JSONObject();
                fObj.put("id", f.id);
                fObj.put("name", f.displayName);
                fObj.put("length", f.length);
                arr.put(fObj);
            }
            obj.put("files", arr);
            return obj.toString();
        } catch (Exception e) {
            return "{}";
        }
    }
}
