package tuberl.net;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetSocketAddress;

import org.junit.jupiter.api.Test;

class AddressesTest {

    @Test
    void recognisesRendezvousAddresses() {
        assertTrue(Addresses.isP2p("p2p"));
        assertTrue(Addresses.isP2p("P2P"));
        assertTrue(Addresses.isP2p("p2p:secret"));
        assertTrue(Addresses.isP2p("  p2p:secret  "));
        assertFalse(Addresses.isP2p("p2p:"));
        assertFalse(Addresses.isP2p("p2px"));
        assertFalse(Addresses.isP2p("udp:1.2.3.4:25565"));
        assertFalse(Addresses.isP2p(null));
    }

    @Test
    void recognisesUdpAddressesCaseInsensitively() {
        assertTrue(Addresses.isUdp("udp:1.2.3.4:25565"));
        assertTrue(Addresses.isUdp("UDP:1.2.3.4:25565"));
        assertTrue(Addresses.isUdp("UdP:[::1]:25565"));
        assertFalse(Addresses.isUdp("udp:"));
        assertFalse(Addresses.isUdp("udpx:1.2.3.4:25565"));
        assertFalse(Addresses.isUdp("p2p:x"));
        assertFalse(Addresses.isUdp(null));
    }

    @Test
    void parsesUdpTargets() {
        InetSocketAddress v4 = Addresses.udpTarget("udp:203.0.113.7:25565");
        assertNotNull(v4);
        assertEquals(25565, v4.getPort());
        assertEquals("203.0.113.7", v4.getAddress().getHostAddress());

        InetSocketAddress v6 = Addresses.udpTarget("UDP:[2408:8215:3c1b:2331::1]:25565");
        assertNotNull(v6);
        assertEquals(25565, v6.getPort());
        assertTrue(v6.getAddress().getHostAddress().contains("2408:8215"));

        // a secret suffix is not part of the endpoint
        InetSocketAddress withSecret = Addresses.udpTarget("udp:203.0.113.7:25565#topsecret");
        assertNotNull(withSecret);
        assertEquals(25565, withSecret.getPort());

        // port 0 and garbage are rejected
        assertNull(Addresses.udpTarget("udp:203.0.113.7:0"));
        // a missing port means the Minecraft default, not an error
        InetSocketAddress defaultPort = Addresses.udpTarget("udp:203.0.113.7");
        assertNotNull(defaultPort);
        assertEquals(25565, defaultPort.getPort());
        assertNull(Addresses.udpTarget("udp::25565"));
        assertNull(Addresses.udpTarget("udp:not a host:25565"));
    }

    @Test
    void bareEntriesDefaultToTheVanillaPort() {
        assertEquals("mc.example.com:25565", Addresses.racyHost("mc.example.com"));
        assertEquals("mc.example.com:25566", Addresses.racyHost("mc.example.com:25566"));
        assertEquals("203.0.113.7:25565", Addresses.racyHost("203.0.113.7"));
        assertEquals("203.0.113.7:25565", Addresses.racyHost("203.0.113.7:25565"));

        // virtual addresses and malformed text stay out of the race
        assertNull(Addresses.racyHost("p2p:secret"));
        assertNull(Addresses.racyHost("udp:203.0.113.7:25565"));
        assertNull(Addresses.racyHost("tcp:secret"));
        assertNull(Addresses.racyHost("not a host"));
        assertNull(Addresses.racyHost("host:0"));
        assertNull(Addresses.racyHost("host:99999"));
        assertNull(Addresses.racyHost("host:abc"));
        assertNull(Addresses.racyHost(null));
    }

    @Test
    void signalAddressesNeedBracesAndNeverThrowOnBareHosts() {
        assertTrue(Addresses.isSignal("p2p:{1.2.3.4:7000}"));
        assertTrue(Addresses.isSignal("p2p:{a:1}{b:2}"));
        assertEquals(2, Addresses.signalSpecs("p2p:{1.2.3.4:7000}{example.com:7000}").length);

        // the bare host name must not be treated as a signalling address, and
        // must not throw either (isP2p accepts "p2p" on its own)
        assertFalse(Addresses.isSignal("p2p"));
        assertFalse(Addresses.isSignal("P2P"));
        assertFalse(Addresses.isSignal("  p2p  "));
        assertFalse(Addresses.isSignal("p2p:potatoserver"));
        assertEquals(0, Addresses.signalSpecs("p2p").length);
    }

    @Test
    void udpSecretIsOptional() {
        assertEquals("topsecret", Addresses.udpSecret("udp:203.0.113.7:25565#topsecret"));
        assertNull(Addresses.udpSecret("udp:203.0.113.7:25565"), "a plain direct address is anonymous");
        assertNull(Addresses.udpSecret("udp:203.0.113.7:25565#"));
        assertNull(Addresses.udpSecret(null));
    }

    @Test
    void rendezvousSecretFallsBackToTheConstant() {
        assertEquals("secret", Addresses.pskFromP2p("p2p:secret", "fallback"));
        assertEquals("fallback", Addresses.pskFromP2p("p2p", "fallback"));
        assertEquals("fallback", Addresses.pskFromP2p("p2p:", "fallback"));
        assertEquals("fallback", Addresses.pskFromP2p(null, "fallback"));
    }

    @Test
    void formatsAndParsesEndpoints() {
        InetSocketAddress v4 = Addresses.parseHostPort("203.0.113.7:25565");
        assertNotNull(v4);
        assertEquals("203.0.113.7:25565", Addresses.format(v4));

        InetSocketAddress v6 = Addresses.parseHostPort("[2408:8215::1]:25565");
        assertNotNull(v6);
        assertEquals("[2408:8215:0:0:0:0:0:1]:25565", Addresses.format(v6));
        assertNotNull(Addresses.parseHostPort(Addresses.format(v6)));

        assertNull(Addresses.parseHostPort("203.0.113.7"));
        assertNull(Addresses.parseHostPort("203.0.113.7:70000"));
    }

    @Test
    void parsesServerListEntries() {
        String text = String.join("\n",
                "# a comment",
                "",
                "p2p:secret-value",
                "Minecraft服务器1:udp:1.2.3.4:1234",
                "滑滑水:mc.huahuamc.cn",
                "mc.example.com",
                "   spaced :  udp:5.6.7.8:9  ",
                "\"example:example\":udp:6.7.8.9:1",
                "example:example:\"3c3u.cn:25565\"",
                "引号地址:\"udp:9.9.9.9:2\"",
                "\"整个引号\":\"udp:8.8.8.8:3\"",
                "udp:1.1.1.1:1111",
                "\"p2p:just-an-address\"");
        java.util.List<Addresses.Entry> entries = Addresses.parseServerList(text, "默认");

        assertEquals(11, entries.size());
        assertEquals("p2p", entries.get(0).name(), "there is no p2p: exception: the first colon splits");
        assertEquals("secret-value", entries.get(0).address());
        assertEquals("udp", entries.get(9).name(), "nor a udp: exception");
        assertEquals("1.1.1.1:1111", entries.get(9).address());
        assertEquals("默认", entries.get(10).name(), "a line that is one quoted value is the address");
        assertEquals("p2p:just-an-address", entries.get(10).address());
        assertEquals("Minecraft服务器1", entries.get(1).name());
        assertEquals("udp:1.2.3.4:1234", entries.get(1).address());
        assertEquals("滑滑水", entries.get(2).name());
        assertEquals("mc.huahuamc.cn", entries.get(2).address());
        assertEquals("默认", entries.get(3).name(), "a line without a colon keeps the default name");
        assertEquals("mc.example.com", entries.get(3).address());
        assertEquals("spaced", entries.get(4).name(), "surrounding spaces are trimmed");
        assertEquals("udp:5.6.7.8:9", entries.get(4).address());
        assertEquals("example:example", entries.get(5).name(), "a leading quoted part is the name");
        assertEquals("udp:6.7.8.9:1", entries.get(5).address());
        assertEquals("example:example", entries.get(6).name(), "a trailing quoted part is the address");
        assertEquals("3c3u.cn:25565", entries.get(6).address());
        assertEquals("引号地址", entries.get(7).name(), "quotes around the address are dropped");
        assertEquals("udp:9.9.9.9:2", entries.get(7).address());
        assertEquals("整个引号", entries.get(8).name(), "quotes around both parts are dropped");
        assertEquals("udp:8.8.8.8:3", entries.get(8).address());
        for (Addresses.Entry entry : entries) {
            assertFalse(entry.name().contains("\""), "no quote leaks into the name: " + entry.name());
            assertFalse(entry.address().contains("\""), "no quote leaks into the address: " + entry.address());
        }
    }

    @Test
    void emptyServerListMeansNoEntries() {
        assertTrue(Addresses.parseServerList(null, "默认").isEmpty());
        assertTrue(Addresses.parseServerList("", "默认").isEmpty());
        assertTrue(Addresses.parseServerList("# only comments\n\n", "默认").isEmpty());
    }
}
