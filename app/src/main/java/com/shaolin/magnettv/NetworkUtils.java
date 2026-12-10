package com.shaolin.magnettv;

import android.graphics.Bitmap;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.MultiFormatWriter;
import com.google.zxing.common.BitMatrix;

import java.io.File;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public final class NetworkUtils {

    private NetworkUtils() {}

    /**
     * 优先识别电视有线网口 (eth0) 与无线网卡 (wlan0) 的局域网 IPv4 地址
     */
    public static String getLanIpv4() {
        String fallback = null;
        try {
            List<NetworkInterface> interfaces = Collections.list(NetworkInterface.getNetworkInterfaces());
            for (NetworkInterface nif : interfaces) {
                if (!nif.isUp() || nif.isLoopback()) continue;
                String name = nif.getName() != null ? nif.getName().toLowerCase(Locale.US) : "";
                if (isVirtualInterface(name)) continue;
                List<InetAddress> addrs = Collections.list(nif.getInetAddresses());
                for (InetAddress addr : addrs) {
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                        String ip = addr.getHostAddress();
                        if (ip == null || ip.startsWith("169.254.")) continue;
                        if (addr.isSiteLocalAddress() && (name.startsWith("eth") || name.startsWith("wlan") || name.startsWith("en"))) {
                            return ip;
                        }
                        if (fallback == null) {
                            fallback = ip;
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return fallback != null ? fallback : "127.0.0.1";
    }

    /**
     * 检测电视网卡是否分配到了真实的运营商公网 IPv6 地址（如 240e/2409/2408 等 2xxx/3xxx 全局单播地址）。
     * 有公网 IPv6 时自动开启 BT IPv6 直连国内高速做种节点；无公网 IPv6 时自动关闭，避免空占连接槽位。
     */
    public static boolean hasGlobalIpv6() {
        try {
            List<NetworkInterface> interfaces = Collections.list(NetworkInterface.getNetworkInterfaces());
            for (NetworkInterface nif : interfaces) {
                if (!nif.isUp() || nif.isLoopback()) continue;
                String name = nif.getName() != null ? nif.getName().toLowerCase(Locale.US) : "";
                if (isVirtualInterface(name)) continue;
                List<InetAddress> addrs = Collections.list(nif.getInetAddresses());
                for (InetAddress addr : addrs) {
                    if (addr instanceof Inet6Address
                            && !addr.isLoopbackAddress()
                            && !addr.isLinkLocalAddress()
                            && !addr.isSiteLocalAddress()
                            && !addr.isMulticastAddress()) {
                        String ip = addr.getHostAddress();
                        if (ip == null) continue;
                        String lower = ip.toLowerCase(Locale.US);
                        // 排除 fc00::/7 (fc/fd 开头) 的局域网 ULA 私网 IPv6，仅放行真实公网单播 IPv6
                        if (!lower.startsWith("fc") && !lower.startsWith("fd") && !lower.startsWith("fe80")) {
                            return true;
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private static boolean isVirtualInterface(String name) {
        return name.startsWith("tun") || name.startsWith("ppp")
                || name.startsWith("dummy") || name.startsWith("rmnet");
    }

    /**
     * 离线生成局域网地址二维码，方便手机直接扫码贴磁力
     */
    public static Bitmap createQrBitmap(String content, int sizePx) {
        try {
            Map<EncodeHintType, Object> hints = new EnumMap<EncodeHintType, Object>(EncodeHintType.class);
            hints.put(EncodeHintType.CHARACTER_SET, "UTF-8");
            hints.put(EncodeHintType.MARGIN, 1);
            BitMatrix matrix = new MultiFormatWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx, hints);
            int w = matrix.getWidth();
            int h = matrix.getHeight();
            int[] pixels = new int[w * h];
            for (int y = 0; y < h; y++) {
                int offset = y * w;
                for (int x = 0; x < w; x++) {
                    pixels[offset + x] = matrix.get(x, y) ? 0xFF0F172A : 0xFFFFFFFF;
                }
            }
            Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            bmp.setPixels(pixels, 0, w, 0, 0, w, h);
            return bmp;
        } catch (Exception e) {
            return null;
        }
    }

    public static long getDirSizeBytes(File dir) {
        if (dir == null || !dir.exists()) return 0L;
        if (dir.isFile()) return dir.length();
        long total = 0L;
        File[] children = dir.listFiles();
        if (children != null) {
            for (File c : children) {
                total += getDirSizeBytes(c);
            }
        }
        return total;
    }

    public static void deleteDirContents(File dir) {
        if (dir == null || !dir.exists()) return;
        File[] children = dir.listFiles();
        if (children != null) {
            for (File c : children) {
                if (c.isDirectory()) {
                    deleteDirContents(c);
                }
                //noinspection ResultOfMethodCallIgnored
                c.delete();
            }
        }
    }
}
