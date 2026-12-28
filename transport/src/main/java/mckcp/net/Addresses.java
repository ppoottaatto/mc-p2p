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
