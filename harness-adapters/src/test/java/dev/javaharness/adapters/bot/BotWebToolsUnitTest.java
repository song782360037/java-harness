package dev.javaharness.adapters.bot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetAddress;
import java.net.URI;
import org.junit.jupiter.api.Test;

class BotWebToolsUnitTest {
    @Test
    void ssrfBlocksPrivateLoopbackMetadataAndMappedIpv6() throws Exception {
        assertTrue(BotWebTools.isBlockedAddress(InetAddress.getByName("127.0.0.1")));
        assertTrue(BotWebTools.isBlockedAddress(InetAddress.getByName("10.0.0.5")));
        assertTrue(BotWebTools.isBlockedAddress(InetAddress.getByName("172.16.12.1")));
        assertTrue(BotWebTools.isBlockedAddress(InetAddress.getByName("192.168.1.10")));
        assertTrue(BotWebTools.isBlockedAddress(InetAddress.getByName("169.254.169.254")));
        assertTrue(BotWebTools.isBlockedAddress(InetAddress.getByName("100.64.0.1")));
        assertTrue(BotWebTools.isBlockedAddress(InetAddress.getByName("0.0.0.0")));
        assertTrue(BotWebTools.isBlockedAddress(InetAddress.getByName("::1")));
        assertTrue(BotWebTools.isBlockedAddress(InetAddress.getByName("fc00::1")));
        assertTrue(BotWebTools.isBlockedAddress(InetAddress.getByName("::ffff:127.0.0.1")));
        assertTrue(BotWebTools.isBlockedAddress(InetAddress.getByName("::ffff:169.254.169.254")));

        assertFalse(BotWebTools.isBlockedAddress(InetAddress.getByName("93.184.216.34")));
        assertFalse(BotWebTools.isBlockedAddress(InetAddress.getByName("1.1.1.1")));
    }

    @Test
    void validatePublicUriChecksSchemeUserInfoHostAndResolvedAddresses() {
        BotWebTools.DnsResolver publicDns = host -> new InetAddress[] {InetAddress.getByName("93.184.216.34")};
        BotWebTools.DnsResolver privateDns = host -> new InetAddress[] {InetAddress.getByName("10.20.30.40")};

        assertNull(BotWebTools.validatePublicUri(URI.create("https://example.com/docs"), publicDns));
        assertNotNull(BotWebTools.validatePublicUri(URI.create("file:///etc/passwd"), publicDns));
        assertNotNull(BotWebTools.validatePublicUri(URI.create("https://user:pass@example.com/"), publicDns));
        assertNotNull(BotWebTools.validatePublicUri(URI.create("http://localhost:8080/api"), publicDns));
        assertNotNull(BotWebTools.validatePublicUri(URI.create("http://printer.local/"), publicDns));
        assertNotNull(BotWebTools.validatePublicUri(URI.create("https://rebind.example.com/"), privateDns));
    }

    @Test
    void htmlToTextStripsScriptsStylesAndDecodesEntities() {
        String html = """
                <html><head><style>body{color:red}</style><script>alert(1)</script></head>
                <body><h1>Hello &amp; Welcome</h1><p>A &lt; B &quot;ok&quot;</p></body></html>
                """;
        String text = BotWebTools.htmlToText(html);
        assertEquals("Hello & Welcome\nA < B \"ok\"", text);
    }
}
