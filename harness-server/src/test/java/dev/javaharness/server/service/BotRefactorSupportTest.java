package dev.javaharness.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.javaharness.spi.HarnessException;
import dev.javaharness.spi.run.ApprovalMode;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class BotRefactorSupportTest {
    @Test
    void botMessageSupportParsesSuggestionsAndPrompts() {
        var json = new ObjectMapper();
        var parsed = BotMessageSupport.extractSuggestions("已完成分析。\n[建议: 继续优化 | 跑一次测试 | 导出报告 | 忽略第四条]", json);
        assertEquals("已完成分析。", parsed.body());
        assertEquals("[\"继续优化\",\"跑一次测试\",\"导出报告\"]", parsed.suggestionsJson());

        var plain = BotMessageSupport.extractSuggestions("纯文本回复", json);
        assertEquals("纯文本回复", plain.body());
        assertEquals("[]", plain.suggestionsJson());

        String prompt = BotMessageSupport.buildUserPrompt("请查一下", 12L, "上条引用内容", "（已存资料库）");
        assertTrue(prompt.startsWith("[引用消息 #12：上条引用内容]"));
        assertTrue(prompt.contains("请查一下"));
        assertTrue(prompt.contains("（已存资料库）"));

        assertEquals(ApprovalMode.FULL_ACCESS, BotMessageSupport.parseApprovalMode("full_access"));
        assertEquals(ApprovalMode.SMART, BotMessageSupport.parseApprovalMode("unknown"));
        assertEquals("联网检索资料中…", BotMessageSupport.friendlyToolStatus("web_search"));
    }

    @Test
    void botSkillPackageLoaderParsesFrontmatterAndRejectsUnsafePaths() {
        String md = """
                ---
                name: code-audit
                description: >
                  Deep static audit
                  for Java services
                metadata:
                  version: "1.2.0"
                  internal: false
                disable-model-invocation: true
                ---
                # Audit Guide
                Run checks carefully.
                """;
        Map<String, String> fm = BotSkillPackageLoader.parseFrontmatter(md);
        assertEquals("code-audit", fm.get("name"));
        assertEquals("Deep static audit for Java services", fm.get("description"));
        assertEquals("1.2.0", fm.get("metadata.version"));
        assertEquals("true", fm.get("disable-model-invocation"));
        assertEquals("# Audit Guide\nRun checks carefully.", BotSkillPackageLoader.extractSkillBody(md));

        var files = new LinkedHashMap<String, byte[]>();
        files.put("SKILL.md", md.getBytes(StandardCharsets.UTF_8));
        files.put("scripts/check.py", "print('ok')".getBytes(StandardCharsets.UTF_8));
        var pkg = BotSkillPackageLoader.validatePackage(files, "fallback");
        assertEquals("code-audit", pkg.name());
        assertEquals("1.2.0", pkg.version());
        assertTrue(pkg.userInvoked());
        assertEquals(List.of("scripts/check.py"), pkg.scripts());

        assertEquals(
                List.of("a", "b"),
                BotSkillPackageLoader.findSkillFolders(
                        Set.of("a/SKILL.md", "a/nested/SKILL.md", "b/SKILL.md", "b/notes.txt")));

        assertThrows(HarnessException.class, () -> BotSkillPackageLoader.checkRelativePath("../escape.txt"));
        assertThrows(HarnessException.class, () -> BotSkillPackageLoader.checkRelativePath("C:/evil.sh"));
    }

    @Test
    void botLanHttpSupportParsesMultipartCookiesAndGuardsPaths() {
        assertTrue(BotLanHttpSupport.hasPathTraversal("/assets/%2e%2e/secret"));
        assertFalse(BotLanHttpSupport.hasPathTraversal("/assets/index-123.js"));
        assertTrue(BotLanHttpSupport.isSafeAssetName("app-abc_1.2.js"));
        assertFalse(BotLanHttpSupport.isSafeAssetName("../app.js"));

        assertEquals("tok123", BotLanHttpSupport.extractCookie(List.of("a=1; harness_bot_device=tok123; b=2"), "harness_bot_device"));
        assertEquals("中文 路径", BotLanHttpSupport.queryParam("foo=1&path=%E4%B8%AD%E6%96%87+%E8%B7%AF%E5%BE%84", "path"));
        assertEquals("iPhone", BotLanHttpSupport.guessDeviceName("Mozilla/5.0 (iPhone; CPU iPhone OS 18_0)"));

        String boundary = "----TestBoundary";
        String body = "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"file\"; filename*=UTF-8''%E6%B5%8B%E8%AF%95.txt\r\n"
                + "Content-Type: text/plain\r\n\r\n"
                + "hello world\r\n"
                + "--" + boundary + "--\r\n";
        var part = BotLanHttpSupport.parseFirstMultipartFile(
                "multipart/form-data; boundary=" + boundary, body.getBytes(StandardCharsets.UTF_8));
        assertNotNull(part);
        assertEquals("测试.txt", part.filename());
        assertEquals("hello world", new String(part.bytes(), StandardCharsets.UTF_8));
    }
}
