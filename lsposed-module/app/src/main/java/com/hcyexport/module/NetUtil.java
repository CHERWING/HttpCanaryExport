package com.hcyexport.module;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.List;

/** 枚举设备全部网卡地址（IPv4 + IPv6），供 MCP 面板显示可达地址。 */
public final class NetUtil {
    public static final class Addr {
        public final String iface;
        public final String ip;
        public final boolean ipv6;
        public final boolean linkLocal;

        Addr(String iface, String ip, boolean ipv6, boolean linkLocal) {
            this.iface = iface;
            this.ip = ip;
            this.ipv6 = ipv6;
            this.linkLocal = linkLocal;
        }

        /** URL 里的 host 形式：IPv6 加方括号，链路本地地址带 zone id（% 编码为 %25）。 */
        public String urlHost() {
            if (!ipv6) return ip;
            String host = ip;
            int pct = host.indexOf('%');
            if (pct >= 0 && linkLocal) {
                host = host.substring(0, pct) + "%25" + host.substring(pct + 1);
            } else if (pct >= 0) {
                host = host.substring(0, pct); // 全局地址不需要 zone id
            } else if (linkLocal) {
                host = host + "%25" + iface;
            }
            return "[" + host + "]";
        }

        /** 是否公网 IPv6（非链路本地、非 ULA fd00::/8）。 */
        public boolean isPublicIpv6() {
            if (!ipv6 || linkLocal) return false;
            String lower = ip.toLowerCase(java.util.Locale.US);
            return !lower.startsWith("fd") && !lower.startsWith("fc");
        }

        public String url(int port) {
            return "http://" + urlHost() + ":" + port + "/mcp";
        }
    }

    private NetUtil() {
    }

    /**
     * 全部已启用、非回环网卡的地址。排序：IPv4 在前，其次 IPv6 全局地址，
     * 链路本地（fe80::）最后；同类按接口名排序，wlan 优先于移动数据。
     */
    public static List<Addr> localAddresses() {
        List<Addr> result = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> ifaces =
                    NetworkInterface.getNetworkInterfaces();
            while (ifaces.hasMoreElements()) {
                NetworkInterface ni = ifaces.nextElement();
                try {
                    if (!ni.isUp() || ni.isLoopback()) continue;
                } catch (Exception e) {
                    continue;
                }
                String name = ni.getName();
                // dummy / r_ 开头的是占位与反向接口，地址不可达，直接跳过
                if (name.startsWith("dummy") || name.startsWith("r_")) continue;
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr.isLoopbackAddress() || addr.isAnyLocalAddress()) {
                        continue;
                    }
                    String ip = addr.getHostAddress();
                    if (ip == null) continue;
                    // 链路本地只保留 WiFi/以太网的，其余接口的 fe80 地址没用
                    if (addr.isLinkLocalAddress()
                            && !name.startsWith("wlan")
                            && !name.startsWith("eth")
                            && !name.startsWith("ap")) {
                        continue;
                    }
                    result.add(new Addr(ni.getName(), ip,
                            addr instanceof Inet6Address,
                            addr.isLinkLocalAddress()));
                }
            }
        } catch (Exception ignored) {
        }
        Collections.sort(result, new Comparator<Addr>() {
            @Override
            public int compare(Addr a, Addr b) {
                int ra = rank(a), rb = rank(b);
                if (ra != rb) return Integer.compare(ra, rb);
                int ia = ifaceRank(a.iface), ib = ifaceRank(b.iface);
                if (ia != ib) return Integer.compare(ia, ib);
                int byIface = a.iface.compareTo(b.iface);
                return byIface != 0 ? byIface : a.ip.compareTo(b.ip);
            }
        });
        return result;
    }

    private static int rank(Addr a) {
        if (!a.ipv6) return a.linkLocal ? 2 : 0;
        return a.linkLocal ? 3 : 1;
    }

    private static int ifaceRank(String iface) {
        if (iface.startsWith("wlan")) return 0;
        if (iface.startsWith("eth")) return 1;
        if (iface.startsWith("rmnet") || iface.startsWith("ccmni")) return 3;
        return 2;
    }

    /** 复制客户端配置时优先用的地址：局域网 IPv4，其次 IPv6 全局地址。 */
    public static Addr preferredLanAddress() {
        Addr firstV6Global = null;
        for (Addr a : localAddresses()) {
            if (!a.ipv6 && !a.linkLocal) return a;
            if (a.ipv6 && !a.linkLocal && firstV6Global == null) {
                firstV6Global = a;
            }
        }
        return firstV6Global;
    }
}
