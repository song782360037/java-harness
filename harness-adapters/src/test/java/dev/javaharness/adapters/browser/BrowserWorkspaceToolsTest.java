package dev.javaharness.adapters.browser;

import static org.junit.jupiter.api.Assertions.*;

import dev.javaharness.spi.HarnessException;
import java.util.List;
import org.junit.jupiter.api.Test;

class BrowserWorkspaceToolsTest {
    @Test
    void urlValidationAllowsHttpHttpsLocalhostAndFileWhileBlockingInternalSchemes() {
        assertDoesNotThrow(() -> BrowserWorkspaceTools.validateUrl("https://example.com/docs"));
        assertDoesNotThrow(() -> BrowserWorkspaceTools.validateUrl("http://localhost:5173/index.html"));
        assertDoesNotThrow(() -> BrowserWorkspaceTools.validateUrl("file:///E:/demo/preview.html"));
        assertDoesNotThrow(() -> BrowserWorkspaceTools.validateUrl("E:\\demo\\preview.html"));
        assertDoesNotThrow(() -> BrowserWorkspaceTools.validateUrl("about:blank"));

        assertThrows(HarnessException.class, () -> BrowserWorkspaceTools.validateUrl("chrome://settings"));
        assertThrows(
                HarnessException.class,
                () -> BrowserWorkspaceTools.validateUrl("devtools://devtools/bundled/inspector.html"));
        assertThrows(HarnessException.class, () -> BrowserWorkspaceTools.validateUrl("javascript:alert(1)"));
    }

    @Test
    void sensitiveDomainMatchingSupportsExactAndSubdomainsAndIgnoresFileUrls() {
        BrowserControlSettings settings =
                new BrowserControlSettings(1L, true, true, true, true, 1280, 3, List.of("alipay.com", "paypal.com"));

        assertEquals("alipay.com", BrowserWorkspaceTools.matchSensitiveDomain("https://alipay.com/login", settings));
        assertEquals("alipay.com", BrowserWorkspaceTools.matchSensitiveDomain("https://auth.alipay.com/pay", settings));
        assertNull(BrowserWorkspaceTools.matchSensitiveDomain("https://notalipay.com/", settings));
        assertNull(BrowserWorkspaceTools.matchSensitiveDomain("http://localhost:5173/", settings));
        assertNull(BrowserWorkspaceTools.matchSensitiveDomain("file:///E:/demo/alipay.com.html", settings));
    }

    @Test
    void browserToolDefinitionsIncludeAllEightTools() {
        var names = BrowserWorkspaceTools.browserToolDefinitions().stream()
                .map(def -> def.name())
                .toList();
        assertEquals(8, names.size());
        assertTrue(names.containsAll(BrowserWorkspaceTools.ALL_TOOLS));
    }
}
