package tuberl.net;

import java.io.IOException;

/**
 * The peer answered but did not prove it knows the shared secret.
 *
 * <p>Kept separate from a plain {@link IOException} so the user interface can
 * say "wrong secret" instead of a generic failure: mistyping a {@code -psk}
 * between the tunnel and the mod is by far the most common reason a direct
 * connection is rejected.</p>
 */
public class AuthenticationException extends IOException {

    private static final long serialVersionUID = 1L;

    public AuthenticationException(String message) {
        super(message);
    }
}
