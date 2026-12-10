package com.shaolin.magnettv;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * 内置 Clash Verge 同款内核 (MetaCubeX/mihomo) 管理器：
 * 1. 免系统 VPN 授权（不依赖老电视常缺失的 vpndialogs），在应用用户态开启 127.0.0.1:17890 SOCKS5H/HTTP 混合端口；
 * 2. 默认预置用户的 Clash 订阅地址，支持在 :8899 电脑网页修改订阅、一键拉取更新、或直接粘贴 YAML 导入；
 * 3. 自动剥离原订阅中会触发联网下 GeoSite 的复杂规则，生成纯净 mode: global 配置，搭配预打包 Country.mmdb 毫秒级离线启动；
 * 4. 通过 127.0.0.1:19090 控制接口实现全节点列表展示、多线程一键测速 (ms)、10ms 无缝切节点、以及随时彻底关闭释放内存。
 */
public final class ClashDaemon {

    public static final String DEFAULT_SUB_URL = "https://ckip.uk/sub/aeDlnLy8uEY1TwkUMD-cvw?format=clash";
    public static final int MIXED_PORT = 17890;
    public static final int CTRL_PORT = 19090;

    private static final String PREF_NAME = "clash_prefs";
    private static final String KEY_ENABLED = "proxy_enabled";
    private static final String KEY_SUB_URL = "sub_url";
    private static final String KEY_SELECTED_NODE = "selected_node";
    private static final String KEY_PROXY_MODE = "proxy_mode"; // full | tracker | peers

    public static final class ProxyNodeInfo {
        public final String name;
        public final String type;
        public final int delayMs;
        public final boolean selected;

        public ProxyNodeInfo(String name, String type, int delayMs, boolean selected) {
            this.name = name;
            this.type = type;
            this.delayMs = delayMs;
            this.selected = selected;
        }
    }

    private final Context appContext;
    private final SharedPreferences prefs;
    private Process process;

    private volatile boolean enabled;
    private volatile String subUrl;
    private volatile String selectedNode;
    private volatile String proxyMode;
    private volatile boolean running = false;
    private volatile String statusMessage = "代理未开启（直连模式）";
    private volatile int cachedNodeCount = 0;
    private final Map<String, Integer> delayCache = new ConcurrentHashMap<String, Integer>();

    public ClashDaemon(Context context) {
        this.appContext = context.getApplicationContext();
        this.prefs = appContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        this.enabled = prefs.getBoolean(KEY_ENABLED, false);
        this.subUrl = prefs.getString(KEY_SUB_URL, DEFAULT_SUB_URL);
        if (this.subUrl == null || this.subUrl.trim().isEmpty()) {
            this.subUrl = DEFAULT_SUB_URL;
        }
        this.selectedNode = prefs.getString(KEY_SELECTED_NODE, "");
        this.proxyMode = prefs.getString(KEY_PROXY_MODE, "full");
        if (!"full".equals(this.proxyMode) && !"tracker".equals(this.proxyMode) && !"peers".equals(this.proxyMode)) {
            this.proxyMode = "full";
        }
    }

    public boolean isEnabled() { return enabled; }
    public boolean isRunning() { return running && isProcessAlive(); }
    public String getSubUrl() { return subUrl; }
    public String getSelectedNode() { return selectedNode; }
    public String getProxyMode() { return proxyMode; }
    public String getStatusMessage() { return statusMessage; }
    public int getCachedNodeCount() { return cachedNodeCount; }

    public boolean isActiveForBt() {
        return enabled && isRunning();
    }

    private File getWorkDir() {
        File dir = new File(appContext.getFilesDir(), "clash_runtime");
        if (!dir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        return dir;
    }

    private File getSanitizedConfigFile() {
        return new File(getWorkDir(), "config.yaml");
    }

    public boolean hasSavedConfig() {
        File f = getSanitizedConfigFile();
        return f.exists() && f.length() > 64L;
    }

    private boolean isProcessAlive() {
        if (process == null) return false;
        try {
            process.exitValue();
            return false;
        } catch (IllegalThreadStateException alive) {
            return true;
        }
    }

    /**
     * 更新订阅地址并立即从远端拉取节点生成纯净 Mihomo 配置
     */
    public synchronized String fetchAndSaveSubscription(String newUrl) {
        if (newUrl != null && !newUrl.trim().isEmpty()) {
            this.subUrl = newUrl.trim();
            prefs.edit().putString(KEY_SUB_URL, this.subUrl).apply();
        }
        statusMessage = "正在拉取 Clash 订阅节点...";
        try {
            String raw = downloadSubscriptionText(this.subUrl);
            if ((raw == null || !containsTopLevelProxies(raw)) && !this.subUrl.contains("format=clash")) {
                String retryUrl = this.subUrl + (this.subUrl.contains("?") ? "&format=clash" : "?format=clash");
                raw = downloadSubscriptionText(retryUrl);
            }
            return importRawYamlInternal(raw);
        } catch (Exception e) {
            String err = "拉取订阅失败: " + e.getMessage() + "（若裸连被拦截，可在下方粘贴电脑 Clash Verge 中的 YAML 配置）";
            statusMessage = err;
            return err;
        }
    }

    /**
     * 支持直接从电脑浏览器粘贴 Clash YAML 文本导入（防止个别网络裸连拉不动订阅域名）
     */
    public synchronized String importRawYaml(String rawYaml) {
        try {
            return importRawYamlInternal(rawYaml);
        } catch (Exception e) {
            String err = "解析 YAML 失败: " + e.getMessage();
            statusMessage = err;
            return err;
        }
    }

    private String importRawYamlInternal(String rawText) throws Exception {
        if (rawText == null || rawText.trim().isEmpty()) {
            throw new IllegalArgumentException("返回内容为空");
        }
        String text = rawText.replace("\r\n", "\n").replace("\r", "\n");
        if (text.startsWith("\uFEFF")) {
            text = text.substring(1);
        }

        // 若返回的是 Base64 编码的 YAML，尝试自动解码
        if (!containsTopLevelProxies(text)) {
            try {
                byte[] dec = Base64.decode(text.trim(), Base64.DEFAULT);
                String decoded = new String(dec, StandardCharsets.UTF_8).replace("\r\n", "\n");
                if (containsTopLevelProxies(decoded)) {
                    text = decoded;
                }
            } catch (Exception ignored) {
            }
        }

        String proxiesBlock = extractTopLevelYamlSection(text, "proxies");
        String providersBlock = extractTopLevelYamlSection(text, "proxy-providers");
        if (proxiesBlock.isEmpty() && providersBlock.isEmpty()) {
            throw new IllegalArgumentException("订阅内容中未找到 proxies: 节点列表，请确认订阅链接带 ?format=clash");
        }

        StringBuilder cleanYaml = new StringBuilder();
        cleanYaml.append("mixed-port: ").append(MIXED_PORT).append("\n");
        cleanYaml.append("allow-lan: false\n");
        cleanYaml.append("bind-address: 127.0.0.1\n");
        cleanYaml.append("mode: global\n");
        cleanYaml.append("log-level: warning\n");
        cleanYaml.append("ipv6: true\n");
        cleanYaml.append("external-controller: 127.0.0.1:").append(CTRL_PORT).append("\n");
        cleanYaml.append("dns:\n");
        cleanYaml.append("  enable: true\n");
        cleanYaml.append("  ipv6: true\n");
        cleanYaml.append("  nameserver:\n");
        cleanYaml.append("    - 223.5.5.5\n");
        cleanYaml.append("    - 119.29.29.29\n\n");

        if (!proxiesBlock.isEmpty()) {
            cleanYaml.append(proxiesBlock).append("\n\n");
        }
        if (!providersBlock.isEmpty()) {
            cleanYaml.append(providersBlock).append("\n\n");
        }
        cleanYaml.append("rules:\n");
        cleanYaml.append("  - MATCH,GLOBAL\n");

        ensureMmdbCopied();
        File cfgFile = getSanitizedConfigFile();
        FileOutputStream fos = new FileOutputStream(cfgFile);
        try {
            fos.write(cleanYaml.toString().getBytes(StandardCharsets.UTF_8));
        } finally {
            fos.close();
        }

        // 若当前已开启代理，立即热重启/重载 Mihomo 使新订阅生效
        if (enabled) {
            stopProcess();
            startIfEnabled();
        } else {
            statusMessage = "订阅节点已保存（点击开启开关即可启用代理）";
        }
        return "";
    }

    /**
     * 精准提取顶层 YAML 段落（兼容缩进列表 `  - `、零缩进列表 `- {name:...}` 以及多行块结构）
     */
    public static String extractTopLevelYamlSection(String yamlText, String sectionKey) {
        String[] lines = yamlText.split("\n");
        StringBuilder sb = new StringBuilder();
        boolean capturing = false;
        String targetPrefix = sectionKey + ":";

        for (String line : lines) {
            String trimmed = line.trim();
            if (!capturing) {
                if (!line.startsWith(" ") && !line.startsWith("\t")
                        && (line.startsWith(targetPrefix) || trimmed.equals(targetPrefix))) {
                    capturing = true;
                    sb.append(line).append('\n');
                }
            } else {
                // 遇到下一个顶层键（第 0 列字母开头且带冒号，非列表项 `-` 且非注释 `#`）时结束提取
                if (!line.isEmpty()
                        && !line.startsWith(" ")
                        && !line.startsWith("\t")
                        && !line.startsWith("-")
                        && !line.startsWith("#")
                        && line.matches("^[A-Za-z0-9_-]+\\s*:.*")) {
                    break;
                }
                sb.append(line).append('\n');
            }
        }
        return sb.toString().trim();
    }

    private static boolean containsTopLevelProxies(String text) {
        if (text == null) return false;
        for (String line : text.split("\n")) {
            if (!line.startsWith(" ") && !line.startsWith("\t")
                    && (line.startsWith("proxies:") || line.startsWith("proxy-providers:"))) {
                return true;
            }
        }
        return false;
    }

    public synchronized boolean setConfigAndToggle(boolean enable, String mode, String newSubUrl) {
        this.enabled = enable;
        if (mode != null && ("full".equals(mode) || "tracker".equals(mode) || "peers".equals(mode))) {
            this.proxyMode = mode;
        }
        if (newSubUrl != null && !newSubUrl.trim().isEmpty()) {
            this.subUrl = newSubUrl.trim();
        }
        prefs.edit()
                .putBoolean(KEY_ENABLED, this.enabled)
                .putString(KEY_PROXY_MODE, this.proxyMode)
                .putString(KEY_SUB_URL, this.subUrl)
                .apply();

        if (!this.enabled) {
            stopProcess();
            statusMessage = "代理已关闭（BT 直连模式）";
            return true;
        }
        return startIfEnabled();
    }

    public synchronized boolean startIfEnabled() {
        if (!enabled) return false;
        if (isRunning() && pingController()) {
            applySelectedOrFirstNode();
            return true;
        }
        stopProcess();

        if (!hasSavedConfig()) {
            String err = fetchAndSaveSubscription(this.subUrl);
            if (!err.isEmpty() && !hasSavedConfig()) {
                return false;
            }
        }

        ensureMmdbCopied();

        File nativeDir = new File(appContext.getApplicationInfo().nativeLibraryDir);
        File binFile = new File(nativeDir, "libmihomo.so");
        if (!binFile.exists()) {
            statusMessage = "未找到 libmihomo.so 内核文件";
            return false;
        }
        if (!binFile.canExecute()) {
            //noinspection ResultOfMethodCallIgnored
            binFile.setExecutable(true, true);
        }

        File workDir = getWorkDir();
        File cfgFile = getSanitizedConfigFile();

        try {
            ProcessBuilder pb = new ProcessBuilder(
                    binFile.getAbsolutePath(),
                    "-d", workDir.getAbsolutePath(),
                    "-f", cfgFile.getAbsolutePath()
            );
            pb.directory(workDir);
            pb.redirectErrorStream(true);
            pb.environment().put("GOMEMLIMIT", "48MiB");
            pb.environment().put("GOGC", "40");
            pb.environment().put("GODEBUG", "madvdontneed=1");
            pb.environment().put("SAFE_PATHS", workDir.getAbsolutePath());

            process = pb.start();
            final Process procRef = process;
            Thread drainer = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        BufferedReader br = new BufferedReader(
                                new InputStreamReader(procRef.getInputStream(), StandardCharsets.UTF_8));
                        while (br.readLine() != null) {
                            // 排空管道防死锁
                        }
                    } catch (Exception ignored) {
                    }
                }
            }, "mihomo-drain");
            drainer.setDaemon(true);
            drainer.start();

            for (int i = 0; i < 35; i++) {
                if (pingController()) {
                    running = true;
                    applySelectedOrFirstNode();
                    return true;
                }
                if (!isProcessAlive()) {
                    statusMessage = "Clash 内核启动失败（请检查订阅 YAML 格式）";
                    break;
                }
                Thread.sleep(180);
            }
        } catch (Exception e) {
            statusMessage = "启动 Clash 异常: " + e.getMessage();
        }
        return false;
    }

    public synchronized void stopProcess() {
        running = false;
        if (process != null) {
            try {
                process.destroy();
            } catch (Exception ignored) {
            }
            process = null;
        }
    }

    private void ensureMmdbCopied() {
        File mmdbTarget = new File(getWorkDir(), "Country.mmdb");
        if (mmdbTarget.exists() && mmdbTarget.length() > 1024L) {
            return;
        }
        InputStream is = null;
        FileOutputStream fos = null;
        try {
            is = appContext.getAssets().open("Country.mmdb");
            fos = new FileOutputStream(mmdbTarget);
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) != -1) {
                fos.write(buf, 0, n);
            }
        } catch (Exception ignored) {
        } finally {
            if (is != null) try { is.close(); } catch (Exception ignored) {}
            if (fos != null) try { fos.close(); } catch (Exception ignored) {}
        }
    }

    private boolean pingController() {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL("http://127.0.0.1:" + CTRL_PORT + "/version").openConnection();
            conn.setConnectTimeout(800);
            conn.setReadTimeout(800);
            return conn.getResponseCode() == 200;
        } catch (Exception e) {
            return false;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /**
     * Mihomo 在 mode: global 下默认指向 DIRECT，启动后自动切到用户上次选的节点或第一个真实代理节点
     */
    private void applySelectedOrFirstNode() {
        List<ProxyNodeInfo> nodes = listNodes();
        if (nodes.isEmpty()) {
            statusMessage = "Clash 运行中（未解析到可用节点）";
            return;
        }
        cachedNodeCount = nodes.size();
        String target = null;
        if (selectedNode != null && !selectedNode.isEmpty()) {
            for (ProxyNodeInfo n : nodes) {
                if (n.name.equals(selectedNode)) {
                    target = n.name;
                    break;
                }
            }
        }
        if (target == null) {
            // 跳过顶部“剩余流量 / 到期时间 / 官网”等假提示节点，优先选真实出站节点
            for (ProxyNodeInfo n : nodes) {
                if (!isInfoBannerNode(n.name)) {
                    target = n.name;
                    break;
                }
            }
            if (target == null) {
                target = nodes.get(0).name;
            }
        }
        selectNode(target);
    }

    private static boolean isBuiltinPseudoNode(String name) {
        if (name == null) return true;
        String u = name.toUpperCase(Locale.US);
        return "DIRECT".equals(u) || "REJECT".equals(u) || "REJECT-DROP".equals(u)
                || "PASS".equals(u) || "COMPATIBLE".equals(u) || "GLOBAL".equals(u);
    }

    private static boolean isInfoBannerNode(String name) {
        return name.contains("剩余流量") || name.contains("套餐到期") || name.contains("官网")
                || name.contains("距离下次") || name.contains("重置") || name.contains("网址");
    }

    public boolean selectNode(String nodeName) {
        if (nodeName == null || nodeName.trim().isEmpty()) return false;
        this.selectedNode = nodeName.trim();
        prefs.edit().putString(KEY_SELECTED_NODE, this.selectedNode).apply();

        if (!isRunning()) {
            statusMessage = "已预设节点: " + this.selectedNode + "（开启开关后生效）";
            return true;
        }

        HttpURLConnection conn = null;
        try {
            JSONObject body = new JSONObject();
            body.put("name", this.selectedNode);
            byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);

            conn = (HttpURLConnection) new URL("http://127.0.0.1:" + CTRL_PORT + "/proxies/GLOBAL").openConnection();
            conn.setRequestMethod("PUT");
            conn.setConnectTimeout(2000);
            conn.setReadTimeout(2000);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            OutputStream os = conn.getOutputStream();
            os.write(bytes);
            os.flush();
            os.close();
            int code = conn.getResponseCode();
            if (code >= 200 && code < 300) {
                statusMessage = "● Clash 已生效 · 当前节点: " + this.selectedNode + " (" + proxyMode + ")";
                return true;
            }
        } catch (Exception e) {
            statusMessage = "切换节点失败: " + e.getMessage();
        } finally {
            if (conn != null) conn.disconnect();
        }
        return false;
    }

    public List<ProxyNodeInfo> listNodes() {
        List<ProxyNodeInfo> out = new ArrayList<ProxyNodeInfo>();
        if (!isRunning()) return out;
        try {
            String json = httpGetLocal("http://127.0.0.1:" + CTRL_PORT + "/proxies", 2500);
            JSONObject root = new JSONObject(json);
            JSONObject proxiesObj = root.optJSONObject("proxies");
            if (proxiesObj == null) return out;

            JSONObject globalGroup = proxiesObj.optJSONObject("GLOBAL");
            if (globalGroup == null) return out;

            String now = globalGroup.optString("now", "");
            if (!now.isEmpty() && !isBuiltinPseudoNode(now)) {
                this.selectedNode = now;
            }
            JSONArray allArr = globalGroup.optJSONArray("all");
            if (allArr == null) return out;

            for (int i = 0; i < allArr.length(); i++) {
                String name = allArr.optString(i, "");
                if (name.isEmpty() || isBuiltinPseudoNode(name)) continue;
                JSONObject detail = proxiesObj.optJSONObject(name);
                String type = detail != null ? detail.optString("type", "Proxy") : "Proxy";
                Integer d = delayCache.get(name);
                int delayMs = d != null ? d : -1;
                if (delayMs < 0 && detail != null) {
                    JSONArray history = detail.optJSONArray("history");
                    if (history != null && history.length() > 0) {
                        JSONObject lastH = history.optJSONObject(history.length() - 1);
                        if (lastH != null) {
                            int hDelay = lastH.optInt("delay", 0);
                            if (hDelay > 0) delayMs = hDelay;
                        }
                    }
                }
                out.add(new ProxyNodeInfo(name, type, delayMs, name.equals(now)));
            }
            cachedNodeCount = out.size();
        } catch (Exception ignored) {
        }
        return out;
    }

    /**
     * 10 线程并发测速所有 Clash 节点（路径参数严格把 + 转 %20，兼容带空格与国旗 Emoji 的节点名）
     */
    public void testAllNodeDelays() {
        List<ProxyNodeInfo> nodes = listNodes();
        if (nodes.isEmpty()) return;
        ExecutorService pool = Executors.newFixedThreadPool(10);
        final CountDownLatch latch = new CountDownLatch(nodes.size());
        for (final ProxyNodeInfo node : nodes) {
            pool.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        String encName = URLEncoder.encode(node.name, "UTF-8").replace("+", "%20");
                        String testUrl = "http://127.0.0.1:" + CTRL_PORT + "/proxies/" + encName
                                + "/delay?timeout=3500&url="
                                + URLEncoder.encode("http://www.gstatic.com/generate_204", "UTF-8");
                        String resp = httpGetLocal(testUrl, 4200);
                        JSONObject obj = new JSONObject(resp);
                        int d = obj.optInt("delay", 0);
                        delayCache.put(node.name, d > 0 ? d : 0);
                    } catch (Exception e) {
                        delayCache.put(node.name, 0);
                    } finally {
                        latch.countDown();
                    }
                }
            });
        }
        try {
            latch.await(12, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
        } finally {
            pool.shutdownNow();
        }
    }

    private String downloadSubscriptionText(String targetUrl) throws Exception {
        // 若 Clash 已经在运行，先尝试直连拉取，直连失败则走本地 17890 代理拉取
        try {
            return downloadWithOptionalProxy(targetUrl, null);
        } catch (Exception directErr) {
            if (isRunning()) {
                Proxy localProxy = new Proxy(Proxy.Type.HTTP, new InetSocketAddress("127.0.0.1", MIXED_PORT));
                return downloadWithOptionalProxy(targetUrl, localProxy);
            }
            throw directErr;
        }
    }

    private static String downloadWithOptionalProxy(String urlStr, Proxy proxy) throws Exception {
        HttpURLConnection conn = null;
        try {
            URL u = new URL(urlStr);
            conn = (HttpURLConnection) (proxy != null ? u.openConnection(proxy) : u.openConnection());
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(15000);
            conn.setInstanceFollowRedirects(true);
            // 伪装为 Clash Verge / Mihomo UA，确保机场下发完整 VLESS / Hysteria2 / Trojan 节点
            conn.setRequestProperty("User-Agent", "clash-verge/v2.0.2 (mihomo/v1.19.34)");
            int code = conn.getResponseCode();
            if (code < 200 || code >= 400) {
                throw new IllegalStateException("HTTP 状态码 " + code);
            }
            return readStreamUtf8(conn.getInputStream());
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String httpGetLocal(String urlStr, int timeoutMs) throws Exception {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            int code = conn.getResponseCode();
            InputStream is = (code >= 200 && code < 400) ? conn.getInputStream() : conn.getErrorStream();
            return readStreamUtf8(is);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String readStreamUtf8(InputStream is) throws Exception {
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

    public JSONObject buildClashStatusJson() {
        JSONObject obj = new JSONObject();
        try {
            obj.put("enabled", enabled);
            obj.put("running", isRunning());
            obj.put("subUrl", subUrl);
            obj.put("proxyMode", proxyMode);
            obj.put("selectedNode", selectedNode != null ? selectedNode : "");
            obj.put("statusMessage", statusMessage);
            obj.put("hasConfig", hasSavedConfig());

            JSONArray arr = new JSONArray();
            List<ProxyNodeInfo> nodes = listNodes();
            for (ProxyNodeInfo n : nodes) {
                JSONObject item = new JSONObject();
                item.put("name", n.name);
                item.put("type", n.type);
                item.put("delay", n.delayMs);
                item.put("selected", n.selected);
                arr.put(item);
            }
            obj.put("nodes", arr);
        } catch (Exception ignored) {
        }
        return obj;
    }
}
