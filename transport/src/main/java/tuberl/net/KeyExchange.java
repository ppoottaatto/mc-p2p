package tuberl.net;

import java.math.BigInteger;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.security.interfaces.XECPublicKey;
import java.security.spec.NamedParameterSpec;
import java.security.spec.XECPublicKeySpec;

import javax.crypto.KeyAgreement;

/**
 * Ephemeral X25519 key exchange, the same shape the vanilla client uses: no
 * pre-shared secret, but the session key is derived from a Diffie-Hellman
 * exchange so the traffic is encrypted.
 *
 * <p>Like vanilla, this gives encryption without authentication: somebody able
 * to intercept the handshake could sit in the middle. That is the price of not
 * having a shared secret, and it is exactly why the authenticated channel
 * exists for people who want it.</p>
 *
 * <p>The public keys travel as the 32 byte little-endian u-coordinate required
 * by RFC 7748, which is what {@code crypto/ecdh} on the Go side produces.</p>
 */
public final class KeyExchange {

    private static final int KEY_BYTES = 32;

    private final KeyPair keyPair;

    private KeyExchange(KeyPair keyPair) {
        this.keyPair = keyPair;
    }

    /** Generates a fresh key pair for one channel. */
    public static KeyExchange generate() throws GeneralSecurityException {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("X25519");
        generator.initialize(NamedParameterSpec.X25519);
        return new KeyExchange(generator.generateKeyPair());
    }

    /** Our public key as 32 little-endian bytes. */
    public byte[] publicKey() {
        BigInteger u = ((XECPublicKey) keyPair.getPublic()).getU();
        byte[] bigEndian = u.toByteArray();
        byte[] out = new byte[KEY_BYTES];
        for (int i = 0; i < KEY_BYTES; i++) {
            int index = bigEndian.length - 1 - i;
            out[i] = index >= 0 ? bigEndian[index] : 0;
        }
        return out;
    }

    /** Computes the 32 byte shared secret with the peer's public key. */
    public byte[] sharedSecret(byte[] peerPublic) throws GeneralSecurityException {
        if (peerPublic == null || peerPublic.length != KEY_BYTES) {
            throw new GeneralSecurityException("bad X25519 public key length");
        }
        byte[] bigEndian = new byte[KEY_BYTES];
        for (int i = 0; i < KEY_BYTES; i++) {
            bigEndian[i] = peerPublic[KEY_BYTES - 1 - i];
        }
        KeyFactory factory = KeyFactory.getInstance("X25519");
        PublicKey peer = factory.generatePublic(
                new XECPublicKeySpec(NamedParameterSpec.X25519, new BigInteger(1, bigEndian)));

        KeyAgreement agreement = KeyAgreement.getInstance("X25519");
        agreement.init(keyPair.getPrivate());
        agreement.doPhase(peer, true);
        return agreement.generateSecret();
    }
}
