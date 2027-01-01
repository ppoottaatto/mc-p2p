package tuberl.proto;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;

import org.junit.jupiter.api.Test;

class ProtoTest {

    @Test
    void headerRoundTrip() {
        byte[] datagram = Proto.header(Proto.TYPE_DATA, 0x11223344, 123456789L);
        assertEquals(Proto.HEADER_LEN, datagram.length);
        Proto.Packet packet = Proto.parse(datagram, datagram.length);
        assertTrue(packet != null);
        assertEquals(Proto.TYPE_DATA, packet.type());
        assertEquals(0x11223344, packet.conv());
        assertEquals(123456789L, packet.counter());
    }

    @Test
    void rejectsForeignTraffic() {
        byte[] bogus = new byte[] {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16};
        assertNull(Proto.parse(bogus, bogus.length));
        assertNull(Proto.parse(new byte[4], 4));
    }

    @Test
    void handshakeMacIsBoundToConvAndNonce() {
        byte[] nonce = new byte[16];
        Arrays.fill(nonce, (byte) 3);
        byte[] mac = Proto.helloMac("secret", 5, nonce);
        assertEquals(32, mac.length);
        assertArrayEquals(mac, Proto.helloMac("secret", 5, nonce));
        assertNotEquals(0, Arrays.compareUnsigned(mac, Proto.helloMac("secret", 6, nonce)));
        assertNotEquals(0, Arrays.compareUnsigned(mac, Proto.helloMac("other", 5, nonce)));

        byte[] nonceS = new byte[16];
        Arrays.fill(nonceS, (byte) 4);
        assertArrayEquals(Proto.ackMac("secret", 5, nonce, nonceS),
                Proto.ackMac("secret", 5, nonce, nonceS));
    }

    @Test
    void payloadIsEncryptedPerDirection() throws GeneralSecurityException {
        byte[] nonceC = Proto.randomBytes(16);
        byte[] nonceS = Proto.randomBytes(16);
        Proto.Keys keys = new Proto.Keys("secret", nonceC, nonceS);

        byte[] plain = "hello minecraft".getBytes(StandardCharsets.UTF_8);
        byte[] sealed = keys.seal(plain, 1, true);
        assertTrue(sealed.length > plain.length);
        assertArrayEquals(plain, keys.open(sealed, 1, true));

        // the same ciphertext must not open in the other direction
        assertThrows(GeneralSecurityException.class, () -> keys.open(sealed, 1, false));

        // and a different counter must fail as well
        assertThrows(GeneralSecurityException.class, () -> keys.open(sealed, 2, true));
    }
}
