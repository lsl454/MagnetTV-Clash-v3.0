package com.shaolin.magnettv;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

/**
 * 电视端大屏首页：
 * 1. 保持常亮不休眠，方便用户走到电脑前打开 http://电视IP:8899 粘贴磁力链接；
 * 2. 支持遥控器焦点直接在电视上粘贴播放或一键释放 64MB 内存池；
 * 3. 实时显示电视系统剩余可用 RAM 与本地缓存目录体积。
 */
public class MainActivity extends Activity {

    private AppController controller;
    private TextView tvLanUrl;
    private ImageView ivQrCode;
    private TextView tvEngineStatus;
    private TextView tvMemInfo;
    private EditText etMagnetInput;

    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private final Runnable statusTicker = new Runnable() {
        @Override
        public void run() {
            refreshStatusLabels();
            uiHandler.postDelayed(this, 2500);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.activity_main);

        controller = AppController.get(this);

        tvLanUrl = findViewById(R.id.tv_lan_url);
        ivQrCode = findViewById(R.id.iv_qr_code);
        tvEngineStatus = findViewById(R.id.tv_engine_status);
        tvMemInfo = findViewById(R.id.tv_mem_info);
        etMagnetInput = findViewById(R.id.et_magnet_input);

        Button btnRefreshIp = findViewById(R.id.btn_refresh_ip);
        Button btnPlayInput = findViewById(R.id.btn_play_input);
        Button btnPastePlay = findViewById(R.id.btn_paste_play);
        Button btnPurgeRam = findViewById(R.id.btn_purge_ram);

        btnRefreshIp.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                refreshLanAddressCard();
                refreshStatusLabels();
                Toast.makeText(MainActivity.this, "已刷新局域网地址", Toast.LENGTH_SHORT).show();
            }
        });

        btnPlayInput.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String input = etMagnetInput.getText() != null ? etMagnetInput.getText().toString().trim() : "";
                if (input.isEmpty()) {
                    Toast.makeText(MainActivity.this, "请先粘贴磁力链接或使用电脑访问左侧网址投屏", Toast.LENGTH_LONG).show();
                    return;
                }
                controller.requestPlayFromAnyThread(input, -1);
            }
        });

        btnPastePlay.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String clip = readClipboardText();
                if (clip.isEmpty()) {
                    Toast.makeText(MainActivity.this, "电视剪贴板为空，推荐用电脑打开左侧内网网址粘贴", Toast.LENGTH_LONG).show();
                    return;
                }
                etMagnetInput.setText(clip);
                controller.requestPlayFromAnyThread(clip, -1);
            }
        });

        btnPurgeRam.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                tvEngineStatus.setText("正在重置引擎并回收全部内存...");
                Thread t = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        TorrentApiClient.removeAllTorrents();
                        controller.getDaemon().hardResetMemory();
                        uiHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                refreshStatusLabels();
                                Toast.makeText(MainActivity.this, "64MB 内存池与临时目录已彻底清零", Toast.LENGTH_SHORT).show();
                            }
                        });
                    }
                }, "manual-reset");
                t.setDaemon(true);
                t.start();
            }
        });

        refreshLanAddressCard();
        controller.startBackgroundServicesAsync(new Runnable() {
            @Override
            public void run() {
                refreshStatusLabels();
            }
        });

        btnPlayInput.requestFocus();
        handleExternalMagnetIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleExternalMagnetIntent(intent);
    }

    private void handleExternalMagnetIntent(Intent intent) {
        if (intent == null) return;
        Uri data = intent.getData();
        if (data != null && "magnet".equalsIgnoreCase(data.getScheme())) {
            String magnet = data.toString();
            etMagnetInput.setText(magnet);
            controller.requestPlayFromAnyThread(magnet, -1);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        controller.setActiveActivity(this);
        refreshLanAddressCard();
        uiHandler.removeCallbacks(statusTicker);
        uiHandler.post(statusTicker);
    }

    @Override
    protected void onPause() {
        super.onPause();
        uiHandler.removeCallbacks(statusTicker);
    }

    private void refreshLanAddressCard() {
        String ip = NetworkUtils.getLanIpv4();
        String url = "http://" + ip + ":" + LanWebServer.WEB_PORT;
        tvLanUrl.setText(url);
        Bitmap qr = NetworkUtils.createQrBitmap(url, 260);
        if (qr != null) {
            ivQrCode.setImageBitmap(qr);
        }
    }

    private void refreshStatusLabels() {
        TorrServerDaemon daemon = controller.getDaemon();
        ClashDaemon clash = controller.getClashDaemon();
        if (daemon.isReady()) {
            String clashTag = (clash.isActiveForBt() && daemon.isProxyTunnelAttached())
                    ? (" | Clash已生效: " + clash.getSelectedNode())
                    : " | Clash未开启(可在:8899网页选节点)";
            tvEngineStatus.setText("● 64MB 内存引擎就绪" + clashTag);
            tvEngineStatus.setTextColor(0xFF34D399);
        } else {
            String err = daemon.getLastError();
            tvEngineStatus.setText(err == null || err.isEmpty()
                    ? "正在初始化 64MB 内存流引擎..."
                    : ("引擎状态: " + err));
            tvEngineStatus.setTextColor(0xFFFBBF24);
        }

        long[] ram = controller.getSystemRamMb();
        long cacheBytes = NetworkUtils.getDirSizeBytes(getCacheDir());
        double cacheMb = cacheBytes / (1024.0 * 1024.0);
        tvMemInfo.setText(String.format("电视可用内存: %d / %d MB  |  缓存目录占用: %.1f MB",
                ram[0], ram[1], cacheMb));
    }

    private String readClipboardText() {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null && cm.hasPrimaryClip()) {
                ClipData cd = cm.getPrimaryClip();
                if (cd != null && cd.getItemCount() > 0 && cd.getItemAt(0).getText() != null) {
                    return cd.getItemAt(0).getText().toString().trim();
                }
            }
        } catch (Exception ignored) {
        }
        return "";
    }
}
