package tuberl.net;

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
    private static final String TCP_PREFIX = "tcp:";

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

    /**
     * True for {@code tcp:<secret>}: ask the rendezvous for the server's public
     * IPv6 address and then connect to it with a plain TCP connection.
     */
    public static boolean isTcp(String raw) {
        if (raw == null) {
            return false;
        }
        String value = raw.trim();
        return value.length() > TCP_PREFIX.length()
                && value.regionMatches(true, 0, TCP_PREFIX, 0, TCP_PREFIX.length());
    }

    /** Secret of a {@code tcp:} address, or "" when there is none. */
    public static String tcpSecret(String raw) {
        if (!isTcp(raw)) {
            return "";
        }
        return raw.trim().substring(TCP_PREFIX.length()).trim();
    }

    /** True for any address the mod intercepts. */
    /** {@code tcp:host:port}: plain TCP to an explicit endpoint, no rendezvous. */
    public static boolean isTcpDirect(String raw) {
        if (!isTcp(raw)) {
            return false;
        }
        return parseHostPort(tcpSecret(raw)) != null;
    }

    /**
     * A signalling address: {@code p2p:{host:port}{host2:port}} — the braces
     * carry self-hosted signalling servers instead of a shared secret.
     */
    public static boolean isSignal(String raw) {
        if (!isP2p(raw)) {
            return false;
        }
        String value = raw.trim();
        // isP2p also accepts the bare host "p2p", which is shorter than the prefix.
        if (value.length() <= P2P_PREFIX.length()) {
            return false;
        }
        return value.substring(P2P_PREFIX.length()).trim().startsWith("{");
    }

    /** Turns {@code p2p:{a}{b}} into {@code signal://a}, {@code signal://b}. */
    public static String[] signalSpecs(String raw) {
        if (!isSignal(raw)) {
            return new String[0];
        }
        String body = raw.trim().substring(P2P_PREFIX.length()).trim();
        java.util.List<String> out = new java.util.ArrayList<>();
        int at = 0;
        while (at < body.length()) {
            int open = body.indexOf('{', at);
            if (open < 0) {
                break;
            }
            int close = body.indexOf('}', open + 1);
            if (close < 0) {
                break;
            }
            String hostPort = body.substring(open + 1, close).trim();
            if (!hostPort.isEmpty()) {
                out.add("signal://" + hostPort);
            }
            at = close + 1;
        }
        return out.toArray(new String[0]);
    }

    /**
     * Normalizes a bare entry the way vanilla would, but without touching DNS:
     * {@code host:port}, {@code host} (port 25565) and {@code [v6]:port}.
     *
     * @return {@code host:port}, or null when the text is not a plain address
     */
    public static String racyHost(String raw) {
        if (raw == null) {
            return null;
        }
        String value = raw.trim();
        if (value.isEmpty() || value.indexOf(' ') >= 0 || isVirtual(value)) {
            return null;
        }
        String host = value;
        String portPart = "25565";
        if (value.startsWith("[")) {
            int closeBracket = value.indexOf(']');
            if (closeBracket < 0) {
                return null;
            }
            host = value.substring(1, closeBracket);
            if (closeBracket + 1 < value.length()) {
                if (value.charAt(closeBracket + 1) != ':') {
                    return null;
                }
                portPart = value.substring(closeBracket + 2).trim();
            }
        } else {
            int colon = value.lastIndexOf(':');
            if (colon > 0 && value.indexOf(':') == colon) {
                host = value.substring(0, colon);
                portPart = value.substring(colon + 1).trim();
            } else if (colon > 0) {
                // bare IPv6 literal without brackets: leave it to vanilla
                return null;
            }
        }
        if (!validHost(host)) {
            return null;
        }
        if (portPart.isEmpty()) {
            portPart = "25565";
        }
        for (int i = 0; i < portPart.length(); i++) {
            if (!Character.isDigit(portPart.charAt(i))) {
                return null;
            }
        }
        int port;
        try {
            port = Integer.parseInt(portPart);
        } catch (NumberFormatException error) {
            return null;
        }
        if (port < 1 || port > 65535) {
            return null;
        }
        return host + ":" + port;
    }

    /** A bare {@code host[:port]} entry takes part in the UDP/TCP race. */
    public static boolean isRacy(String raw) {
        return racyHost(raw) != null;
    }

    private static boolean validHost(String host) {
        if (host.isEmpty() || host.length() > 253) {
            return false;
        }
        for (int i = 0; i < host.length(); i++) {
            char c = host.charAt(i);
            if (!(Character.isLetterOrDigit(c) || c == '.' || c == '-' || c == '_' || c == ':')) {
                return false;
            }
        }
        return true;
    }

    public static boolean isVirtual(String raw) {
        return isP2p(raw) || isUdp(raw) || isTcp(raw);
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
        InetSocketAddress parsed = parseHostPort(body);
        if (parsed != null) {
            return parsed;
        }
        // udp:host without a port means the Minecraft default port
        return parseHostPort(body + ":25565");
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
     * Parses the jar config file: one entry per line.
     *
     * <p>Without quotes the separator is the first colon: the name is whatever
     * precedes it and the address is whatever follows. As soon as a line
     * contains double quotes the quotes decide instead, and no colon counting
     * happens:</p>
     *
     * <ul>
     *   <li>a quoted part at the start is the <em>name</em>, the rest (after an
     *       optional colon) is the address;</li>
     *   <li>a quoted part anywhere else is the <em>address</em>, the part before
     *       it (minus an optional trailing colon) is the name.</li>
     * </ul>
     *
     * <p>The quotes themselves are never part of either value. A line without
     * any colon is an address with the default name.</p>
     *
     * <pre>
     *   Minecraft:udp:1.2.3.4:1234          -&gt; "Minecraft", udp:1.2.3.4:1234
     *   滑滑水:mc.huahuamc.cn               -&gt; "滑滑水", mc.huahuamc.cn
     *   "example:example":udp:1.2.3.4:1     -&gt; "example:example", udp:1.2.3.4:1
     *   example:example:"3c3u.cn:25565"     -&gt; "example:example", 3c3u.cn:25565
     *   mc.example.com                      -&gt; default name, mc.example.com
     *   p2p:my-secret                       -&gt; "p2p", my-secret (no quote, no exception)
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
            Entry entry = parseLine(line, defaultName);
            if (entry != null) {
                out.add(entry);
            }
        }
        return out;
    }

    /** Parses one line; returns null when it carries no address. */
    private static Entry parseLine(String line, String defaultName) {
        int open = line.indexOf('"');
        if (open >= 0) {
            int close = line.indexOf('"', open + 1);
            if (close > open) {
                String quoted = line.substring(open + 1, close).trim();
                String before = line.substring(0, open).trim();
                String after = line.substring(close + 1).trim();
                if (before.isEmpty()) {
                    String rest = unquote(after.startsWith(":") ? after.substring(1) : after);
                    if (rest.isEmpty()) {
                        // The whole line is one quoted value, so it is the
                        // address and the name stays default. This is how an
                        // address that contains colons is written without a
                        // name: "p2p:xxx".
                        return quoted.isEmpty() ? null : new Entry(defaultName, quoted);
                    }
                    // Quoted name; the address follows, possibly after a colon.
                    return new Entry(quoted.isEmpty() ? defaultName : quoted, rest);
                }
                // Quoted address; the name precedes it, possibly with a colon.
                String name = before.endsWith(":")
                        ? before.substring(0, before.length() - 1).trim()
                        : before;
                return new Entry(name.isEmpty() ? defaultName : name, unquote(quoted));
            }
        }

        int colon = line.indexOf(':');
        if (colon < 0) {
            String address = unquote(line);
            return address.isEmpty() ? null : new Entry(defaultName, address);
        }
        String name = unquote(line.substring(0, colon));
        String address = unquote(line.substring(colon + 1));
        if (address.isEmpty()) {
            return null;
        }
        return new Entry(name.isEmpty() ? defaultName : name, address);
    }

    /** Strips one pair of surrounding double quotes, if present. */
    private static String unquote(String value) {
        String trimmed = value.trim();
        if (trimmed.length() >= 2 && trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
            return trimmed.substring(1, trimmed.length() - 1).trim();
        }
        return trimmed;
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
