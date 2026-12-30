package mckcp.net;

import java.io.IOException;

/**
 * A failure that knows which kinds of path were tried.
 *
 * <p>A {@code p2p} connection has two chances: the hole punched IPv4 path and,
 * when the peer has a public IPv6 address, a direct IPv6 path. The caller uses
 * this to say "hole punching failed" only when there was no IPv6 to try, and to
 * say both failed when there was.</p>
 */
public class P2pFailure extends IOException {

    private static final long serialVersionUID = 1L;

    private final boolean ipv6Attempted;

    public P2pFailure(String message, boolean ipv6Attempted) {
        super(message);
        this.ipv6Attempted = ipv6Attempted;
    }

    public P2pFailure(String message, boolean ipv6Attempted, Throwable cause) {
        super(message, cause);
        this.ipv6Attempted = ipv6Attempted;
    }

    /** True when the peer advertised a public IPv6 address and it was tried. */
    public boolean ipv6Attempted() {
        return ipv6Attempted;
    }
}
