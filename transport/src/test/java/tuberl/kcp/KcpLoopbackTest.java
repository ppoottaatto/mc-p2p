package tuberl.kcp;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

import org.junit.jupiter.api.Test;

/** Mirrors the Go tests in tunnel/internal/kcp. */
class KcpLoopbackTest {

    private final int clock = 0;
    private int now;

    private static final class Endpoint {
        final Kcp kcp;
        final List<byte[]> out = new ArrayList<>();

        Endpoint(int conv) {
            kcp = new Kcp(conv, (buf, len) -> out.add(Arrays.copyOf(buf, len)));
            kcp.setNoDelay(1, 5, 2, 1);
            kcp.setWindowSize(512, 512);
            kcp.setMtu(1400);
        }
    }

    private static void deliver(List<byte[]> from, Kcp to, Random random, double loss, int[] dropped) {
        for (byte[] packet : from) {
            if (loss > 0 && random.nextDouble() < loss) {
                dropped[0]++;
                continue;
            }
            to.input(packet, 0, packet.length, true);
        }
        from.clear();
    }

    @Test
    void deliversEverythingWithoutLoss() {
        Endpoint a = new Endpoint(7);
        Endpoint b = new Endpoint(7);
        Random random = new Random(1);
        int[] dropped = {0};

        byte[] payload = new byte[100_000];
        for (int i = 0; i < payload.length; i++) {
            payload[i] = (byte) (i * 31);
        }

        int sent = 0;
        for (int round = 0; round < 20_000; round++) {
            if (sent < payload.length) {
                int n = Math.min(1376, payload.length - sent);
                a.kcp.setNow(++now);
                a.kcp.send(payload, sent, n);
                a.kcp.flush();
                sent += n;
            }
            b.kcp.setNow(++now);
            a.kcp.setNow(now);
            a.kcp.update(now);
            b.kcp.update(now);
            deliver(a.out, b.kcp, random, 0, dropped);
            deliver(b.out, a.kcp, random, 0, dropped);
            if (sent == payload.length && a.kcp.waitSnd() == 0) {
                break;
            }
        }

        byte[] received = drain(b.kcp, payload.length + 10);
        assertEquals(payload.length, received.length, "byte count");
        assertArrayEquals(payload, received, "payload");
        assertEquals(0, dropped[0]);
    }

    @Test
    void recoversFromPacketLoss() {
        Endpoint a = new Endpoint(9);
        Endpoint b = new Endpoint(9);
        Random random = new Random(42);
        int[] dropped = {0};

        byte[] payload = new byte[40_000];
        for (int i = 0; i < payload.length; i++) {
            payload[i] = (byte) (i * 7);
        }

        int sent = 0;
        for (int round = 0; round < 60_000; round++) {
            if (sent < payload.length) {
                int n = Math.min(1376, payload.length - sent);
                a.kcp.setNow(++now);
                a.kcp.send(payload, sent, n);
                a.kcp.flush();
                sent += n;
            }
            a.kcp.setNow(++now);
            b.kcp.setNow(now);
            a.kcp.update(now);
            b.kcp.update(now);
            deliver(a.out, b.kcp, random, 0.15, dropped);
            deliver(b.out, a.kcp, random, 0.15, dropped);
            if (sent == payload.length && a.kcp.waitSnd() == 0) {
                break;
            }
        }

        byte[] received = drain(b.kcp, payload.length + 10);
        assertArrayEquals(payload, received, "payload survives loss");
        assertTrue(dropped[0] > 0, "the test actually dropped packets");
    }

    private static byte[] drain(Kcp kcp, int limit) {
        byte[] buffer = new byte[1 << 16];
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        while (out.size() < limit) {
            int n = kcp.recv(buffer, 0);
            if (n < 0) {
                break;
            }
            out.write(buffer, 0, n);
        }
        return out.toByteArray();
    }
}
