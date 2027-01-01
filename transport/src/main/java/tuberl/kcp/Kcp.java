package tuberl.kcp;

import java.util.ArrayList;
import java.util.List;

/**
 * An independent implementation of the KCP reliable transport protocol
 * (https://github.com/skywind3000/kcp), byte compatible with the Go
 * implementation that runs on the server side of the tuberl tunnel.
 *
 * <p>Only what the tunnel needs is implemented: the exact 24 byte header,
 * reliable ordered message delivery, no congestion control and immediate
 * flushing. It is a line by line port of {@code tunnel/internal/kcp/kcp.go};
 * the two are kept in sync and covered by an interop test.</p>
 */
public final class Kcp {

    public static final int OVERHEAD = 24;

    static final int CMD_PUSH = 81;
    static final int CMD_ACK = 82;
    static final int CMD_WASK = 83;
    static final int CMD_WINS = 84;
    static final int CMD_ASK = 85;

    private static final byte[] EMPTY = new byte[0];

    static final int RTO_DEF = 200;
    static final int RTO_MAX = 60000;

    /** No progress at all for this long means the path is gone. */
    static final int DEAD_AFTER = 20_000;

    /** Fits the 1280 byte IPv6 minimum MTU including both headers. */
    public static final int DEFAULT_MTU = 1200;

    /** Receives encoded segments; the buffer is only valid during the call. */
    public interface Output {
        void send(byte[] buf, int len);
    }

    static final class Segment {
        int conv;
        int cmd;
        int frg;
        int wnd;
        int ts;
        int sn;
        int una;
        byte[] data;

        int resendts;
        int rto;
        int fastack;
        int xmit;

        Segment copyHeaderOnly() {
            Segment s = new Segment();
            s.conv = conv;
            s.cmd = cmd;
            s.frg = frg;
            s.wnd = wnd;
            s.ts = ts;
            s.sn = sn;
            s.una = una;
            s.data = EMPTY;
            return s;
        }
    }

    private static final class Ack {
        final int sn;
        final int ts;

        Ack(int sn, int ts) {
            this.sn = sn;
            this.ts = ts;
        }
    }

    private final int conv;
    private final Output output;

    private int mtu;
    private int mss;
    private boolean dead;

    private int sndUna;
    private int sndNxt;
    private int rcvNxt;

    private final List<Segment> sndQueue = new ArrayList<>();
    private final List<Segment> rcvQueue = new ArrayList<>();
    private final List<Segment> sndBuf = new ArrayList<>();
    private final List<Segment> rcvBuf = new ArrayList<>();

    private int sndWnd = 512;
    private int rcvWnd = 512;
    private int rmtWnd = 128;
    private int cwnd = Integer.MAX_VALUE;

    private int interval = 5;
    private int tsFlush;
    private int tsNow;

    private int nodelay = 1;
    private int fastResend = 2;
    private boolean nocwnd;
    private int minrto = 25;
    private int rto = RTO_DEF;
    /** When sndUna last advanced; only a total stall kills the channel. */
    private int lastProgress;

    private int rxSrtt;
    private int rxRttVar;

    private final List<Ack> ackList = new ArrayList<>();
    private int tsProbe;
    private int probeWait = RTO_DEF;

    private byte[] outBuf;

    public Kcp(int conv, Output output) {
        this.conv = conv;
        this.output = output;
        setMtu(DEFAULT_MTU);
    }

    public int conv() {
        return conv;
    }

    public void setMtu(int value) {
        if (value < OVERHEAD + 32) {
            value = OVERHEAD + 32;
        }
        this.mtu = value;
        this.mss = value - OVERHEAD;
        this.outBuf = new byte[value];
    }

    public int mss() {
        return mss;
    }

    public void setNoDelay(int nodelay, int interval, int resend, int nc) {
        if (nodelay >= 0) {
            this.nodelay = nodelay;
            if (nodelay != 0) {
                this.minrto = 25;
            }
        }
        if (interval >= 0) {
            this.interval = interval;
        }
        if (resend >= 0) {
            this.fastResend = resend;
        }
        if (nc >= 0) {
            this.nocwnd = nc != 0;
        }
    }

    public void setWindowSize(int sndwnd, int rcvwnd) {
        if (sndwnd > 0) {
            this.sndWnd = sndwnd;
        }
        if (rcvwnd > 0) {
            this.rcvWnd = rcvwnd;
        }
    }

    public void setMinRto(int ms) {
        if (ms < 10) {
            ms = 10;
        }
        this.minrto = ms;
        this.rto = ms;
    }

    public void setNow(int now) {
        this.tsNow = now;
    }

    public int waitSnd() {
        return sndBuf.size() + sndQueue.size();
    }

    public boolean isDead() {
        return dead;
    }

    private void outputSegment(Segment s) {
        int len = OVERHEAD + s.data.length;
        if (len > outBuf.length) {
            outBuf = new byte[len];
        }
        putInt(outBuf, 0, s.conv);
        outBuf[4] = (byte) s.cmd;
        outBuf[5] = (byte) s.frg;
        putShort(outBuf, 6, s.wnd);
        putInt(outBuf, 8, s.ts);
        putInt(outBuf, 12, s.sn);
        putInt(outBuf, 16, s.una);
        putInt(outBuf, 20, s.data.length);
        System.arraycopy(s.data, 0, outBuf, OVERHEAD, s.data.length);
        output.send(outBuf, len);
    }

    public int peekSize() {
        if (rcvQueue.isEmpty()) {
            return -1;
        }
        Segment seg = rcvQueue.get(0);
        if (seg.frg == 0) {
            return seg.data.length;
        }
        if (rcvQueue.size() < seg.frg + 1) {
            return -1;
        }
        int length = 0;
        for (int i = 0; i <= seg.frg; i++) {
            length += rcvQueue.get(i).data.length;
        }
        return length;
    }

    /** Copies one complete message into buffer; returns its length or -1. */
    public int recv(byte[] buffer, int offset) {
        if (rcvQueue.isEmpty()) {
            return -1;
        }
        int peek = peekSize();
        if (peek < 0 || peek > buffer.length - offset) {
            return -1;
        }
        int written = 0;
        while (!rcvQueue.isEmpty()) {
            Segment seg = rcvQueue.remove(0);
            System.arraycopy(seg.data, 0, buffer, offset + written, seg.data.length);
            written += seg.data.length;
            if (seg.frg == 0) {
                break;
            }
        }
        // rcvNxt already advanced when the message was moved into rcvQueue.
        moveRcvBuf();
        return written;
    }

    private void moveRcvBuf() {
        while (!rcvBuf.isEmpty() && rcvNxt == rcvBuf.get(0).sn) {
            rcvQueue.add(rcvBuf.remove(0));
            rcvNxt++;
        }
    }

    /** Queues a message, splitting it into mss sized fragments. */
    public int send(byte[] buffer, int offset, int length) {
        if (dead) {
            return -1;
        }
        int count = (length + mss - 1) / mss;
        if (count == 0) {
            count = 1;
        }
        if (count > 255) {
            return -2;
        }
        int pos = offset;
        int remaining = length;
        for (int i = 0; i < count; i++) {
            int n = Math.min(remaining, mss);
            byte[] chunk = new byte[n];
            System.arraycopy(buffer, pos, chunk, 0, n);
            pos += n;
            remaining -= n;
            Segment s = new Segment();
            s.frg = count - i - 1;
            s.data = chunk;
            sndQueue.add(s);
        }
        return 0;
    }

    private void updateAck(int rtt) {
        if (rtt <= 0) {
            rtt = 1;
        }
        if (rxSrtt == 0) {
            rxSrtt = rtt;
            rxRttVar = rtt / 2;
        } else {
            int delta = rxSrtt - rtt;
            if (delta < 0) {
                delta = -delta;
            }
            rxRttVar = (3 * rxRttVar + delta) / 4;
            rxSrtt = (7 * rxSrtt + rtt) / 8;
            if (rxSrtt < 1) {
                rxSrtt = 1;
            }
        }
        int value = rxSrtt + 4 * rxRttVar;
        if (value < minrto) {
            value = minrto;
        }
        if (value > RTO_MAX) {
            value = RTO_MAX;
        }
        rto = value;
    }

    private void shrinkBuf() {
        if (!sndBuf.isEmpty()) {
            sndUna = sndBuf.get(0).sn;
        } else {
            sndUna = sndNxt;
        }
    }

    private void parseAck(int sn) {
        if (sn - sndUna < 0 || sn - sndNxt >= 0) {
            return;
        }
        for (int i = 0; i < sndBuf.size(); i++) {
            Segment seg = sndBuf.get(i);
            if (seg.sn == sn) {
                if (tsNow - seg.ts >= 0) {
                    updateAck(tsNow - seg.ts);
                }
                sndBuf.remove(i);
                break;
            }
            if (sn - seg.sn < 0) {
                break;
            }
        }
        shrinkBuf();
    }

    private void parseUna(int una) {
        while (!sndBuf.isEmpty() && una - sndBuf.get(0).sn > 0) {
            sndBuf.remove(0);
        }
    }

    private void parseFastack(int sn) {
        if (sn - sndUna < 0) {
            return;
        }
        for (Segment seg : sndBuf) {
            if (sn - seg.sn < 0) {
                break;
            }
            if (sn != seg.sn) {
                seg.fastack++;
            }
        }
    }

    private boolean parseData(Segment seg) {
        int sn = seg.sn;
        if (sn - rcvNxt + rcvWnd < 0) {
            return false;
        }
        int insertIdx = rcvBuf.size();
        for (int i = rcvBuf.size() - 1; i >= 0; i--) {
            Segment cur = rcvBuf.get(i);
            if (cur.sn == sn) {
                return false;
            }
            if (sn - cur.sn > 0) {
                insertIdx = i + 1;
                break;
            }
            insertIdx = i;
        }
        if (insertIdx >= rcvBuf.size()) {
            rcvBuf.add(seg);
        } else {
            rcvBuf.add(insertIdx, seg);
        }
        if (seg.sn == rcvNxt) {
            moveRcvBuf();
        }
        return true;
    }

    /** Feeds one datagram received from the network back into KCP. */
    public int input(byte[] data, int offset, int length, boolean ackNoDelay) {
        if (dead || length < OVERHEAD) {
            return -1;
        }
        int prevUna = sndUna;
        int segs = 0;
        int pos = offset;
        int end = offset + length;

        while (pos + OVERHEAD <= end) {
            int packetConv = getInt(data, pos);
            if (packetConv != conv) {
                return -1;
            }
            int cmd = data[pos + 4] & 0xff;
            int frg = data[pos + 5] & 0xff;
            int wnd = getShort(data, pos + 6);
            int ts = getInt(data, pos + 8);
            int sn = getInt(data, pos + 12);
            int una = getInt(data, pos + 16);
            int len = getInt(data, pos + 20);
            if (pos + OVERHEAD + len > end) {
                return -1;
            }
            int payloadOffset = pos + OVERHEAD;
            pos += OVERHEAD + len;
            segs++;

            if (una - sndUna > 0 && una - sndNxt <= 0) {
                sndUna = una;
            }
            // A zero window legitimately means "stop until I drain"; ignoring
            // it overruns the receiver and makes it drop segments.
            rmtWnd = wnd;

            switch (cmd) {
                case CMD_PUSH: {
                    // Only acknowledge what fits in the receive window: a
                    // dropped segment must not be acknowledged, otherwise the
                    // sender frees it and the stream keeps a hole forever.
                    if (sn - (rcvNxt + rcvWnd) < 0) {
                        ackList.add(new Ack(sn, ts));
                        if (sn - rcvNxt >= 0) {
                            Segment seg = new Segment();
                            seg.conv = packetConv;
                            seg.cmd = cmd;
                            seg.frg = frg;
                            seg.wnd = wnd;
                            seg.ts = ts;
                            seg.sn = sn;
                            seg.una = una;
                            seg.data = new byte[len];
                            System.arraycopy(data, payloadOffset, seg.data, 0, len);
                            parseData(seg);
                        }
                    }
                    break;
                }
                case CMD_ACK: {
                    parseAck(sn);
                    parseFastack(sn);
                    break;
                }
                case CMD_WASK: {
                    ackList.add(new Ack(sn, ts));
                    break;
                }
                case CMD_WINS:
                case CMD_ASK:
                    break;
                default:
                    break;
            }
        }

        if (sndUna - prevUna > 0) {
            parseUna(sndUna);
            lastProgress = tsNow;
        }
        moveRcvBuf();

        if (ackNoDelay && !ackList.isEmpty()) {
            flushAcks();
        }
        return segs;
    }

    private void flushAcks() {
        Segment seg = new Segment();
        seg.conv = conv;
        seg.cmd = CMD_ACK;
        seg.wnd = wndUnused();
        seg.una = rcvNxt;
        for (Ack a : ackList) {
            Segment s = seg.copyHeaderOnly();
            s.sn = a.sn;
            s.ts = a.ts;
            outputSegment(s);
        }
        ackList.clear();
    }

    /** Transmits everything pending immediately. */
    public void flush() {
        if (dead) {
            return;
        }
        int now = tsNow;
        if (lastProgress == 0) {
            lastProgress = now;
        }
        if (!sndBuf.isEmpty() && now - lastProgress > DEAD_AFTER) {
            dead = true;
        }
        Segment base = new Segment();
        base.conv = conv;
        base.cmd = CMD_ACK;
        base.wnd = wndUnused();
        base.una = rcvNxt;

        flushAcks();

        if (rmtWnd == 0) {
            if (tsProbe == 0) {
                tsProbe = now;
            }
            if (now - tsProbe >= probeWait) {
                tsProbe = now;
                if (probeWait < RTO_MAX / 2) {
                    probeWait *= 2;
                } else {
                    probeWait = RTO_MAX;
                }
                Segment probe = base.copyHeaderOnly();
                probe.cmd = CMD_WASK;
                outputSegment(probe);
            }
        } else {
            probeWait = RTO_DEF;
        }

        int cwndLocal = sndWnd;
        if (rmtWnd < cwndLocal) {
            cwndLocal = rmtWnd;
        }
        if (!nocwnd && cwnd < cwndLocal) {
            cwndLocal = cwnd;
        }
        if (cwndLocal < 1) {
            cwndLocal = 1;
        }

        int newSegs = 0;
        while (sndNxt - (sndUna + cwndLocal) < 0 && !sndQueue.isEmpty()) {
            Segment s = sndQueue.remove(0);
            s.conv = conv;
            s.cmd = CMD_PUSH;
            s.wnd = base.wnd;
            s.ts = now;
            s.sn = sndNxt;
            s.una = rcvNxt;
            s.rto = rto;
            s.resendts = now + s.rto;
            sndNxt++;
            sndBuf.add(s);
            newSegs++;
        }

        int resent = fastResend;
        for (Segment s : sndBuf) {
            boolean needsend = false;
            if (s.xmit == 0) {
                needsend = true;
                s.xmit++;
                s.rto = rto;
                s.resendts = now + s.rto;
            } else if (now - s.resendts >= 0) {
                needsend = true;
                s.xmit++;
                if (s.rto < RTO_MAX / 2) {
                    s.rto += s.rto / 2;
                } else {
                    s.rto = RTO_MAX;
                }
                s.resendts = now + s.rto;
            } else if (s.fastack >= resent) {
                needsend = true;
                s.xmit++;
                s.fastack = 0;
                s.resendts = now + s.rto;
            } else if (s.fastack > 0 && newSegs > 0) {
                needsend = true;
                s.xmit++;
                s.fastack = 0;
                s.resendts = now + s.rto;
            }

            if (needsend) {
                s.ts = now;
                s.wnd = base.wnd;
                s.una = rcvNxt;
                outputSegment(s);
            }
        }
        tsFlush = now + interval;
    }

    private int wndUnused() {
        if (rcvQueue.size() < rcvWnd) {
            return rcvWnd - rcvQueue.size();
        }
        return 0;
    }

    /** Advances timers; call at least once per interval. */
    public void update(int now) {
        tsNow = now;
        int slap = now - tsFlush;
        if (slap >= 10000 || slap < -10000) {
            tsFlush = now;
            slap = 0;
        }
        if (slap >= 0) {
            flush();
        }
    }

    /** Returns the next absolute time at which update must be called. */
    public int check(int now) {
        int flushAt = tsFlush;
        if (now - flushAt >= 10000 || now - flushAt < -10000) {
            flushAt = now;
        }
        int minimal = now + interval;
        if (flushAt - now >= 0 && flushAt - now < minimal - now) {
            minimal = flushAt;
        }
        for (Segment seg : sndBuf) {
            int need = seg.resendts;
            if (need - now >= 0 && need - now < minimal - now) {
                minimal = need;
            }
        }
        return minimal;
    }

    /** Renders state, for tests only. */
    public String debug() {
        return "dead=" + dead + " sndUna=" + sndUna + " sndNxt=" + sndNxt + " rcvNxt=" + rcvNxt
                + " sndQueue=" + sndQueue.size() + " sndBuf=" + sndBuf.size()
                + " rcvBuf=" + rcvBuf.size() + " rcvQueue=" + rcvQueue.size()
                + " rto=" + rto + " now=" + tsNow + " flush=" + tsFlush + " rmtWnd=" + rmtWnd;
    }

    static int getInt(byte[] b, int off) {
        return ((b[off] & 0xff) << 24) | ((b[off + 1] & 0xff) << 16) | ((b[off + 2] & 0xff) << 8) | (b[off + 3] & 0xff);
    }

    static int getShort(byte[] b, int off) {
        return ((b[off] & 0xff) << 8) | (b[off + 1] & 0xff);
    }

    static void putInt(byte[] b, int off, int v) {
        b[off] = (byte) (v >>> 24);
        b[off + 1] = (byte) (v >>> 16);
        b[off + 2] = (byte) (v >>> 8);
        b[off + 3] = (byte) v;
    }

    static void putShort(byte[] b, int off, int v) {
        b[off] = (byte) (v >>> 8);
        b[off + 1] = (byte) v;
    }
}
