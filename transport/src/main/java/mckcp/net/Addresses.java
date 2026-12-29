package mckcp.net;

import java.net.InetAddress;
import java.net.InetSocketAddress;

/**
 * Parses the two virtual address forms the mod understands.
 *
 * <pre>
 *   p2p[:secret]              rendezvous + hole punching (the default entry)
 *   udp:host:port[#secret]    direct UDP, no rendezvous, no waiting for a punch
 * </pre>
 *
 * <p>Both prefixes are case insensitive. The UDP form accepts IPv6 literals in
 * brackets, e.g. {@code udp:[2408:8215::1]:25565}. The optional {@code #secret}
 * suffix overrides the shared secret for that one address, which is what makes
 * a stored entry self contained.</p>
 */
public final class Addresses {

    /** Host part of the rendezvous address. */
    public static final String HOST = "p2p";

    /** Port reported while no tunnel is up: nothing listens there, so a ping fails fast. */
    public static final int UNREACHABLE_PORT = 1;

    private static final String P2P_PREFIX = HOST + ":";
    private static final String UDP_PREFIX = "udp:";

    private Addresses() {
    }

    /** True for "p2p", "P2P", "p2p:secret". */
    public static boolean isP2p(String raw) {
        if (raw == null) {
            return false;
        }
        String value = raw.trim();
        if (value.equalsIgnoreCase(HOST)) {
            return true;
        }
        return value.length() > P2P_PREFIX.length()
                && value.regionMatches(true, 0, P2P_PREFIX, 0, P2P_PREFIX.length());
    }

    /** True for "udp:host:port" and "UDP:[v6]:port#secret". */
    public static boolean isUdp(String raw) {
        if (raw == null) {
            return false;
        }
        String value = raw.trim();
        return value.length() > UDP_PREFIX.length()
                && value.regionMatches(true, 0, UDP_PREFIX, 0, UDP_PREFIX.length());
    }

    /** True for any address the mod intercepts. */
    public static boolean isVirtual(String raw) {
        return isP2p(raw) || isUdp(raw);
    }

    /** Secret carried by a p2p address, or fallback. */
    public static String pskFromP2p(String raw, String fallback) {
        if (raw != null) {
            int colon = raw.indexOf(':');
            if (colon >= 0 && colon + 1 < raw.length()) {
                String value = raw.substring(colon + 1).trim();
                if (!value.isEmpty()) {
                    return value;
                }
            }
        }
        return fallback;
    }

    /**
     * Target of a udp address.
     *
     * @return the endpoint, or null when the address is malformed
     */
    public static InetSocketAddress udpTarget(String raw) {
        if (!isUdp(raw)) {
            return null;
        }
        String body = stripSecret(raw.trim().substring(UDP_PREFIX.length()).trim()).trim();
        return parseHostPort(body);
    }

    /**
     * Secret carried by a udp address, or null for an anonymous direct
     * connection.
     *
     * <p>A direct connection needs no secret: the tunnel accepts it unless it
     * was started with {@code -psk-only}. Naming one with {@code #secret} opts
     * that address into the authenticated channel instead.</p>
     */
    public static String udpSecret(String raw) {
        if (raw == null) {
            return null;
        }
        int hash = raw.indexOf('#');
        if (hash >= 0 && hash + 1 < raw.length()) {
            String value = raw.substring(hash + 1).trim();
            if (!value.isEmpty()) {
                return value;
            }
        }
        return null;
    }

    private static String stripSecret(String body) {
        int hash = body.indexOf('#');
        return hash < 0 ? body : body.substring(0, hash);
    }

    /**
     * Parses "host:port" or "[v6]:port".
     *
     * @return the endpoint, or null when it cannot be parsed
     */
    public static InetSocketAddress parseHostPort(String text) {
        if (text == null) {
            return null;
        }
        String value = text.trim();
        if (value.isEmpty()) {
            return null;
        }
        try {
            if (value.startsWith("[")) {
                int close = value.indexOf(']');
                if (close < 0 || close + 1 >= value.length() || value.charAt(close + 1) != ':') {
                    return null;
                }
                String host = value.substring(1, close);
                int port = Integer.parseInt(value.substring(close + 2).trim());
                return checkPort(new InetSocketAddress(InetAddress.getByName(host), port), port);
            }
            int colon = value.lastIndexOf(':');
            if (colon <= 0 || colon + 1 >= value.length()) {
                return null;
            }
            String host = value.substring(0, colon);
            int port = Integer.parseInt(value.substring(colon + 1).trim());
            return checkPort(new InetSocketAddress(InetAddress.getByName(host), port), port);
        } catch (Exception e) {
            return null;
        }
    }

    private static InetSocketAddress checkPort(InetSocketAddress address, int port) {
        if (port <= 0 || port > 65535 || address.isUnresolved()) {
            return null;
        }
        return address;
    }

    /**
     * One configured server entry: a display name and the address to connect to.
     */
    public record Entry(String name, String address) {
    }

    /**
     * Parses the jar config file: one {@code name:address} per line.
     *
     * <p>Lines that already start with a known address prefix ({@code p2p:} or
     * {@code udp:}) are taken as the address with the default name, because
     * those prefixes themselves contain a colon and would otherwise be split in
     * the wrong place. Any other line with a colon is {@code name:address}; a
     * line without one is an address with the default name.</p>
     *
     * <pre>
     *   p2p:secret                     -&gt; default name, p2p:secret
     *   Minecraft:udp:1.2.3.4:1234     -&gt; "Minecraft", udp:1.2.3.4:1234
     *   滑滑水:mc.huahuamc.cn           -&gt; "滑滑水", mc.huahuamc.cn
     *   mc.example.com                 -&gt; default name, mc.example.com
     * </pre>
     */
    public static java.util.List<Entry> parseServerList(String text, String defaultName) {
        java.util.List<Entry> out = new java.util.ArrayList<>();
        if (text == null) {
            return out;
        }
        for (String raw : text.split("\\R")) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            String name = defaultName;
            String address = line;
            boolean isBareAddress = startsWithIgnoreCase(line, "p2p:") || startsWithIgnoreCase(line, "udp:");
            if (!isBareAddress) {
                int colon = line.indexOf(':');
                if (colon > 0 && colon + 1 < line.length()) {
                    name = line.substring(0, colon).trim();
                    address = line.substring(colon + 1).trim();
                }
            }
            if (address.isEmpty()) {
                continue;
            }
            if (name.isEmpty()) {
                name = defaultName;
            }
            out.add(new Entry(name, address));
        }
        return out;
    }

    private static boolean startsWithIgnoreCase(String value, String prefix) {
        return value.length() >= prefix.length()
                && value.regionMatches(true, 0, prefix, 0, prefix.length());
    }

    /** Formats an endpoint, bracketing IPv6 literals. */
    public static String format(InetSocketAddress address) {
        if (address == null) {
            return "0.0.0.0:0";
        }
        InetAddress ip = address.getAddress();
        String host = ip == null ? address.getHostString() : ip.getHostAddress();
        if (host.indexOf(':') >= 0) {
            host = "[" + host + "]";
        }
        return host + ":" + address.getPort();
    }
}
