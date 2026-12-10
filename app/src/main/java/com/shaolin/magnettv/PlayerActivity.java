package com.shaolin.magnettv;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.TrackGroup;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.Tracks;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.ui.PlayerView;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 2GB 内存老电视专属低配全屏播放器：
 * 1. 视频走芯片硬解，音频启用 Jellyfin FFmpeg 软解兼容 MKV 的 AC3/EAC3/DTS 音轨；
 * 2. ExoPlayer 自身缓冲区压缩到 12MB，避免与本地 64MB BT 内存池重复占用双倍内存；
 * 3. 支持遥控器【左右键】快退/快进 15 秒、【上键/菜单键】选集/切音轨/切字幕、【返回键】立即销毁种子清空内存池。
 */
public class PlayerActivity extends Activity implements AppController.PlayerCommandListener {

    public static final String EXTRA_RAW_URL = "extra_raw_url";
    public static final String EXTRA_FILE_INDEX = "extra_file_index";
    public static final String EXTRA_CUSTOM_TITLE = "extra_custom_title";

    private AppController controller;
    private ExoPlayer player;
    private PlayerView playerView;
    private LinearLayout loadingOverlay;
    private TextView tvLoadingTitle;
    private TextView tvLoadingStats;
    private LinearLayout topHudBar;
    private TextView tvHudTitle;
    private TextView tvHudTelemetry;
    private Button btnEpisodes;

    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private final AtomicInteger sessionSeq = new AtomicInteger(0);

    private volatile String currentNormalizedLink = "";
    private volatile String currentHash = "";
    private volatile boolean isDirectHttp = false;
    private volatile int currentFileId = -1;
    private volatile String currentDisplayTitle = "";
    private List<TorrentApiClient.TorrentFileItem> playableFiles = new ArrayList<TorrentApiClient.TorrentFileItem>();

    private final Runnable hideHudTask = new Runnable() {
        @Override
        public void run() {
            if (player != null && player.isPlaying()) {
                topHudBar.setVisibility(View.GONE);
            }
        }
    };

    private final Runnable telemetryTicker = new Runnable() {
        @Override
        public void run() {
            updateUiAndPollTelemetry();
            uiHandler.postDelayed(this, 1200);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.activity_player);

        controller = AppController.get(this);
        controller.setActiveActivity(this);
        controller.setPlayerListener(this);

        playerView = findViewById(R.id.player_view);
        loadingOverlay = findViewById(R.id.loading_overlay);
        tvLoadingTitle = findViewById(R.id.tv_loading_title);
        tvLoadingStats = findViewById(R.id.tv_loading_stats);
        topHudBar = findViewById(R.id.top_hud_bar);
        tvHudTitle = findViewById(R.id.tv_hud_title);
        tvHudTelemetry = findViewById(R.id.tv_hud_telemetry);

        btnEpisodes = findViewById(R.id.btn_hud_episodes);
        Button btnAudio = findViewById(R.id.btn_hud_audio);
        Button btnSubtitle = findViewById(R.id.btn_hud_subtitle);
        Button btnStop = findViewById(R.id.btn_hud_stop);

        btnEpisodes.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showEpisodePickerDialog();
            }
        });
        btnAudio.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showTrackPickerDialog(C.TRACK_TYPE_AUDIO, "切换音轨（支持 AC3/DTS 软解）");
            }
        });
        btnSubtitle.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showTrackPickerDialog(C.TRACK_TYPE_TEXT, "切换内封字幕");
            }
        });
        btnStop.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                stopAndExitCleanly();
            }
        });

        initLowRamExoPlayer();
        startSessionFromIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        startSessionFromIntent(intent);
    }

    @Override
    protected void onResume() {
        super.onResume();
        controller.setActiveActivity(this);
        controller.setPlayerListener(this);
        uiHandler.removeCallbacks(telemetryTicker);
        uiHandler.post(telemetryTicker);
    }

    @Override
    protected void onPause() {
        super.onPause();
        uiHandler.removeCallbacks(telemetryTicker);
        if (isFinishing()) {
            releasePlayerAndPurgeTorrent();
        }
    }

    @Override
    protected void onDestroy() {
        releasePlayerAndPurgeTorrent();
        controller.setPlayerListener(null);
        super.onDestroy();
    }

    private void initLowRamExoPlayer() {
        DefaultRenderersFactory renderersFactory = new DefaultRenderersFactory(this)
                .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER)
                .setEnableDecoderFallback(true);

        // 数据已在本地 127.0.0.1 64MB RAM 环形池中，播放器仅保留 12MB 极小缓冲防双倍占内存
        DefaultLoadControl loadControl = new DefaultLoadControl.Builder()
                .setBufferDurationsMs(4000, 12000, 1500, 3000)
                .setTargetBufferBytes(12 * 1024 * 1024)
                .setPrioritizeTimeOverSizeThresholds(false)
                .build();

        // 放宽 HTTP 读取超时至 45 秒，避免拖动进度条等待冷门 BT 分片时误报连接超时
        DefaultHttpDataSource.Factory httpFactory = new DefaultHttpDataSource.Factory()
                .setConnectTimeoutMs(15000)
                .setReadTimeoutMs(45000)
                .setAllowCrossProtocolRedirects(true);

        player = new ExoPlayer.Builder(this, renderersFactory)
                .setMediaSourceFactory(new DefaultMediaSourceFactory(this).setDataSourceFactory(httpFactory))
                .setLoadControl(loadControl)
                .build();

        playerView.setPlayer(player);
        playerView.setControllerShowTimeoutMs(4000);

        player.addListener(new Player.Listener() {
            @Override
            public void onPlaybackStateChanged(int playbackState) {
                if (playbackState == Player.STATE_READY) {
                    loadingOverlay.setVisibility(View.GONE);
                    scheduleHideTopHud();
                } else if (playbackState == Player.STATE_BUFFERING) {
                    loadingOverlay.setVisibility(View.VISIBLE);
                    tvLoadingTitle.setText("正在从 BT 网络拉取当前窗口视频分片...");
                } else if (playbackState == Player.STATE_ENDED) {
                    showTopHud();
                }
            }

            @Override
            public void onPlayerError(PlaybackException error) {
                loadingOverlay.setVisibility(View.VISIBLE);
                tvLoadingTitle.setText("播放遇到错误: " + error.getErrorCodeName());
                tvLoadingStats.setText("可能是冷门死种超时或电视不支持该视频编码，按【返回键】退出并清空内存");
            }
        });
    }

    private void startSessionFromIntent(Intent intent) {
        if (intent == null) return;
        final String rawUrl = intent.getStringExtra(EXTRA_RAW_URL);
        final int requestedFileIdx = intent.getIntExtra(EXTRA_FILE_INDEX, -1);
        final String customTitle = intent.getStringExtra(EXTRA_CUSTOM_TITLE);
        if (rawUrl == null || rawUrl.trim().isEmpty()) {
            finish();
            return;
        }

        final int mySeq = sessionSeq.incrementAndGet();
        if (player != null) {
            player.stop();
            player.clearMediaItems();
        }

        loadingOverlay.setVisibility(View.VISIBLE);
        showTopHud();

        // 支持直接播放局域网 HTTP 视频流（用于超大 4K 原盘由电脑端缓冲的兜底场景）
        if (TorrentApiClient.isDirectHttpStream(rawUrl)) {
            isDirectHttp = true;
            currentNormalizedLink = rawUrl.trim();
            currentHash = "";
            currentFileId = 1;
            playableFiles.clear();
            currentDisplayTitle = (customTitle != null && !customTitle.isEmpty()) ? customTitle : "局域网直推视频流";
            tvHudTitle.setText(currentDisplayTitle);
            tvHudTelemetry.setText("局域网内存切片直推模式 · 电视本地闪存 0 字节占用 · 秒拖进度条");
            tvLoadingTitle.setText("正在连接局域网 HTTP 视频流...");
            tvLoadingStats.setText(currentNormalizedLink);
            btnEpisodes.setVisibility(View.GONE);

            Thread cleanPrev = new Thread(new Runnable() {
                @Override
                public void run() {
                    TorrentApiClient.removeAllTorrents();
                }
            });
            cleanPrev.setDaemon(true);
            cleanPrev.start();

            playStreamUrlOnUi(currentNormalizedLink);
            return;
        }

        isDirectHttp = false;
        currentNormalizedLink = TorrentApiClient.normalizeMagnetOrLink(rawUrl);
        currentDisplayTitle = "正在解析磁力种子...";
        tvHudTitle.setText(currentDisplayTitle);
        tvLoadingTitle.setText("正在连接 DHT 与 Tracker 解析磁力元数据...");
        tvLoadingStats.setText("正在清理旧内存池并建立连接（热门资源约需 3~10 秒）...");
        controller.updatePlaybackTelemetry("解析磁力中", currentDisplayTitle, 0L, 0L);

        // 后台线程：先清空上一部片子的 64MB 内存池，再添加新磁力并等待文件列表
        Thread worker = new Thread(new Runnable() {
            @Override
            public void run() {
                controller.getDaemon().ensureStarted();
                TorrentApiClient.removeAllTorrents();

                // 并发触发 addTorrentNoSave，由轮询或返回结果拿到首个可用 file_stats
                final boolean[] addFinished = new boolean[]{false};
                Thread addThread = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            TorrentApiClient.addTorrentNoSave(currentNormalizedLink, 55000);
                        } catch (Exception ignored) {
                        } finally {
                            addFinished[0] = true;
                        }
                    }
                }, "bt-add");
                addThread.setDaemon(true);
                addThread.start();

                TorrentApiClient.TorrentLiveStat resolved = null;
                for (int attempt = 0; attempt < 60; attempt++) {
                    if (sessionSeq.get() != mySeq) return;
                    TorrentApiClient.TorrentLiveStat st = TorrentApiClient.fetchStatByLink(currentNormalizedLink);
                    if (st != null) {
                        final int ap = st.activePeers;
                        final int tp = st.totalPeers;
                        final long spd = st.downloadSpeedBps;
                        uiHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                if (sessionSeq.get() != mySeq) return;
                                tvLoadingStats.setText(String.format(Locale.US,
                                        "已连接节点: %d / %d  |  速度: %s/s\n64MB 纯内存环形缓冲 · 播过自动释放",
                                        ap, tp, formatSize(spd)));
                            }
                        });
                        if (!st.files.isEmpty()) {
                            resolved = st;
                            break;
                        }
                    }
                    if (addFinished[0] && attempt > 5) {
                        st = TorrentApiClient.fetchStatByLink(currentNormalizedLink);
                        if (st != null && !st.files.isEmpty()) {
                            resolved = st;
                            break;
                        }
                    }
                    try { Thread.sleep(1000); } catch (InterruptedException ignored) { return; }
                }

                if (sessionSeq.get() != mySeq) return;

                if (resolved == null || resolved.files.isEmpty()) {
                    uiHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            if (sessionSeq.get() != mySeq) return;
                            tvLoadingTitle.setText("磁力元数据解析超时（60秒未连上有效做种节点）");
                            tvLoadingStats.setText("该链接可能是死种或内网 UDP 被路由器拦截，请换一个热门磁力重试");
                            controller.updatePlaybackTelemetry("解析超时", "磁力死种或无节点", 0L, 0L);
                        }
                    });
                    return;
                }

                final TorrentApiClient.TorrentLiveStat finalStat = resolved;
                final List<TorrentApiClient.TorrentFileItem> filtered =
                        TorrentApiClient.filterPlayableFiles(finalStat.files);
                final TorrentApiClient.TorrentFileItem chosen =
                        TorrentApiClient.chooseBestVideoFile(filtered, requestedFileIdx);

                if (chosen == null) return;
                final String keyForStream = (finalStat.hash != null && !finalStat.hash.isEmpty()) ? finalStat.hash : currentNormalizedLink;
                TorrentApiClient.triggerPreloadAsync(keyForStream, chosen.id);
                final String streamUrl = TorrentApiClient.buildLocalStreamUrl(finalStat.hash, currentNormalizedLink, chosen);

                uiHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (sessionSeq.get() != mySeq) return;
                        currentHash = finalStat.hash;
                        playableFiles = filtered;
                        currentFileId = chosen.id;
                        currentDisplayTitle = chosen.displayName;
                        tvHudTitle.setText(currentDisplayTitle);
                        btnEpisodes.setVisibility(playableFiles.size() > 1 ? View.VISIBLE : View.GONE);
                        tvLoadingTitle.setText("已命中视频: " + chosen.displayName + " (" + formatSize(chosen.length) + ")");
                        tvLoadingStats.setText("正在预拉取首帧与尾部索引分片到 64MB 内存池...");
                        controller.updateTorrentTelemetry(finalStat.hash, chosen.id,
                                finalStat.downloadSpeedBps, finalStat.activePeers, finalStat.totalPeers,
                                finalStat.cacheUsedBytes, playableFiles);
                        playStreamUrlOnUi(streamUrl);
                    }
                });
            }
        }, "resolve-magnet");
        worker.setDaemon(true);
        worker.start();
    }

    private void playStreamUrlOnUi(String streamUrl) {
        if (player == null) return;
        MediaItem item = MediaItem.fromUri(streamUrl);
        player.setMediaItem(item);
        player.prepare();
        player.play();
    }

    private void updateUiAndPollTelemetry() {
        if (player != null) {
            String stateStr = player.isPlaying() ? "电视播放中"
                    : (loadingOverlay.getVisibility() == View.VISIBLE ? "缓冲分片中" : "已暂停");
            controller.updatePlaybackTelemetry(
                    stateStr,
                    currentDisplayTitle,
                    player.getCurrentPosition(),
                    Math.max(0L, player.getDuration())
            );
        }

        if (isDirectHttp || currentNormalizedLink.isEmpty()) return;

        final String linkSnap = (currentHash != null && !currentHash.isEmpty()) ? currentHash : currentNormalizedLink;
        final int seqSnap = sessionSeq.get();
        Thread poll = new Thread(new Runnable() {
            @Override
            public void run() {
                final TorrentApiClient.TorrentLiveStat st = TorrentApiClient.fetchStatByLink(linkSnap);
                if (st == null || sessionSeq.get() != seqSnap) return;
                controller.updateTorrentTelemetry(st.hash, currentFileId, st.downloadSpeedBps,
                        st.activePeers, st.totalPeers, st.cacheUsedBytes,
                        playableFiles.isEmpty() ? st.files : playableFiles);

                uiHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (sessionSeq.get() != seqSnap) return;
                        String line = String.format(Locale.US,
                                "RAM环形池: %.1f / 64 MB  |  下载: %s/s  |  节点: %d / %d  (播过自动释放)",
                                st.cacheUsedBytes / 1048576.0,
                                formatSize(st.downloadSpeedBps),
                                st.activePeers,
                                st.totalPeers);
                        tvHudTelemetry.setText(line);
                        if (loadingOverlay.getVisibility() == View.VISIBLE && !st.files.isEmpty()) {
                            tvLoadingStats.setText(line);
                        }
                    }
                });
            }
        }, "poll-stat");
        poll.setDaemon(true);
        poll.start();
    }

    private void showEpisodePickerDialog() {
        if (playableFiles == null || playableFiles.size() <= 1) {
            Toast.makeText(this, "当前种子仅含单个视频文件", Toast.LENGTH_SHORT).show();
            return;
        }
        String[] labels = new String[playableFiles.size()];
        int checkedIdx = 0;
        for (int i = 0; i < playableFiles.size(); i++) {
            TorrentApiClient.TorrentFileItem f = playableFiles.get(i);
            labels[i] = f.displayName + "  (" + formatSize(f.length) + ")";
            if (f.id == currentFileId) checkedIdx = i;
        }
        new AlertDialog.Builder(this)
                .setTitle("选择要播放的视频文件")
                .setSingleChoiceItems(labels, checkedIdx, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        dialog.dismiss();
                        TorrentApiClient.TorrentFileItem picked = playableFiles.get(which);
                        switchEpisodeFile(picked);
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void switchEpisodeFile(TorrentApiClient.TorrentFileItem picked) {
        if (picked == null || player == null) return;
        currentFileId = picked.id;
        currentDisplayTitle = picked.displayName;
        tvHudTitle.setText(currentDisplayTitle);
        loadingOverlay.setVisibility(View.VISIBLE);
        tvLoadingTitle.setText("正在切换到: " + picked.displayName);
        String keyForStream = (currentHash != null && !currentHash.isEmpty()) ? currentHash : currentNormalizedLink;
        TorrentApiClient.triggerPreloadAsync(keyForStream, picked.id);
        String streamUrl = TorrentApiClient.buildLocalStreamUrl(currentHash, currentNormalizedLink, picked);
        playStreamUrlOnUi(streamUrl);
    }

    private void showTrackPickerDialog(final int trackType, String dialogTitle) {
        if (player == null) return;
        Tracks tracks = player.getCurrentTracks();
        final List<TrackChoice> choices = new ArrayList<TrackChoice>();
        choices.add(new TrackChoice(null, -1, trackType == C.TRACK_TYPE_TEXT ? "关闭字幕" : "默认音轨"));

        int idx = 1;
        for (Tracks.Group group : tracks.getGroups()) {
            if (group.getType() != trackType) continue;
            TrackGroup mediaGroup = group.getMediaTrackGroup();
            for (int i = 0; i < mediaGroup.length; i++) {
                Format fmt = mediaGroup.getFormat(i);
                String lang = fmt.language != null ? fmt.language : "未知语言";
                String label = fmt.label != null ? fmt.label : ("轨道 " + idx);
                String mime = fmt.sampleMimeType != null ? fmt.sampleMimeType.replace("audio/", "").replace("application/", "") : "";
                String selectedMark = group.isTrackSelected(i) ? " [当前]" : "";
                choices.add(new TrackChoice(mediaGroup, i, label + " (" + lang + " " + mime + ")" + selectedMark));
                idx++;
            }
        }

        if (choices.size() <= 1) {
            Toast.makeText(this, trackType == C.TRACK_TYPE_TEXT ? "未检测到内封字幕轨" : "未检测到多音轨", Toast.LENGTH_SHORT).show();
            return;
        }

        String[] items = new String[choices.size()];
        for (int i = 0; i < choices.size(); i++) {
            items[i] = choices.get(i).title;
        }

        new AlertDialog.Builder(this)
                .setTitle(dialogTitle)
                .setItems(items, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        TrackChoice c = choices.get(which);
                        if (c.group == null) {
                            if (trackType == C.TRACK_TYPE_TEXT) {
                                player.setTrackSelectionParameters(
                                        player.getTrackSelectionParameters()
                                                .buildUpon()
                                                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                                                .build());
                            } else {
                                player.setTrackSelectionParameters(
                                        player.getTrackSelectionParameters()
                                                .buildUpon()
                                                .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                                                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
                                                .build());
                            }
                        } else {
                            player.setTrackSelectionParameters(
                                    player.getTrackSelectionParameters()
                                            .buildUpon()
                                            .setTrackTypeDisabled(trackType, false)
                                            .setOverrideForType(new TrackSelectionOverride(c.group, c.trackIndex))
                                            .build());
                        }
                    }
                })
                .show();
    }

    private static final class TrackChoice {
        final TrackGroup group;
        final int trackIndex;
        final String title;

        TrackChoice(TrackGroup group, int trackIndex, String title) {
            this.group = group;
            this.trackIndex = trackIndex;
            this.title = title;
        }
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            int keyCode = event.getKeyCode();
            if (keyCode == KeyEvent.KEYCODE_MENU || (keyCode == KeyEvent.KEYCODE_DPAD_UP && topHudBar.getVisibility() != View.VISIBLE)) {
                showTopHud();
                btnEpisodes.getVisibility();
                if (btnEpisodes.getVisibility() == View.VISIBLE) {
                    btnEpisodes.requestFocus();
                } else {
                    findViewById(R.id.btn_hud_audio).requestFocus();
                }
                return true;
            }
            if (!topHudBar.hasFocus() && !playerView.isControllerFullyVisible()) {
                if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
                    onRemoteSeekDelta(-15000L);
                    showTopHud();
                    return true;
                } else if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                    onRemoteSeekDelta(15000L);
                    showTopHud();
                    return true;
                } else if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER
                        || keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) {
                    onRemoteTogglePlayPause();
                    showTopHud();
                    return true;
                }
            }
            if (keyCode == KeyEvent.KEYCODE_BACK) {
                if (topHudBar.hasFocus() && player != null && player.isPlaying()) {
                    topHudBar.setVisibility(View.GONE);
                    playerView.requestFocus();
                    return true;
                }
                stopAndExitCleanly();
                return true;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    private void showTopHud() {
        topHudBar.setVisibility(View.VISIBLE);
        scheduleHideTopHud();
    }

    private void scheduleHideTopHud() {
        uiHandler.removeCallbacks(hideHudTask);
        uiHandler.postDelayed(hideHudTask, 5500);
    }

    private void stopAndExitCleanly() {
        Toast.makeText(this, "已退出播放并清空 64MB 内存缓存池", Toast.LENGTH_SHORT).show();
        releasePlayerAndPurgeTorrent();
        finish();
    }

    private synchronized void releasePlayerAndPurgeTorrent() {
        sessionSeq.incrementAndGet();
        uiHandler.removeCallbacks(telemetryTicker);
        uiHandler.removeCallbacks(hideHudTask);
        if (player != null) {
            try {
                player.stop();
                player.clearMediaItems();
                player.release();
            } catch (Exception ignored) {
            }
            player = null;
        }
        controller.purgeMemoryAsync(null);
    }

    // ---- 来自 :8899 电脑网页端的远程遥控回调 ----

    @Override
    public void onRemoteTogglePlayPause() {
        if (player == null) return;
        if (player.isPlaying()) {
            player.pause();
        } else {
            player.play();
        }
        showTopHud();
    }

    @Override
    public void onRemoteSeekTo(long positionMs) {
        if (player == null) return;
        long dur = player.getDuration();
        long target = Math.max(0L, dur > 0 ? Math.min(positionMs, dur - 1000L) : positionMs);
        player.seekTo(target);
        showTopHud();
    }

    @Override
    public void onRemoteSeekDelta(long deltaMs) {
        if (player == null) return;
        onRemoteSeekTo(player.getCurrentPosition() + deltaMs);
    }

    @Override
    public void onRemoteSelectFile(int fileId) {
        if (playableFiles == null) return;
        for (TorrentApiClient.TorrentFileItem f : playableFiles) {
            if (f.id == fileId) {
                switchEpisodeFile(f);
                return;
            }
        }
    }

    @Override
    public void onRemoteStopAndExit() {
        stopAndExitCleanly();
    }

    private static String formatSize(long bytes) {
        if (bytes <= 0) return "0 KB";
        if (bytes < 1024L * 1024L) return String.format(Locale.US, "%.0f KB", bytes / 1024.0);
        if (bytes < 1024L * 1024L * 1024L) return String.format(Locale.US, "%.1f MB", bytes / 1048576.0);
        return String.format(Locale.US, "%.2f GB", bytes / 1073741824.0);
    }
}
