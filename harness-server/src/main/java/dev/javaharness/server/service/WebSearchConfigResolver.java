package dev.javaharness.server.service;

import dev.javaharness.adapters.bot.BotStore;
import dev.javaharness.adapters.bot.BotStore.WebSearchSettings;
import dev.javaharness.adapters.bot.BotWebTools;
import dev.javaharness.adapters.settings.LocalSecretCipher;
import dev.javaharness.adapters.settings.ProviderSettings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 读取并解密共享联网搜索配置（供主工作台与 Bot 后台任务共用），
 * 支持在未单独配置 DeepSeek Search Key 时自动复用已配置的 DeepSeek 模型服务商 Key。
 */
public final class WebSearchConfigResolver {
    private static final Logger log = LoggerFactory.getLogger(WebSearchConfigResolver.class);

    private final BotStore store;
    private final SettingsService settings;
    private final LocalSecretCipher secretCipher;

    public WebSearchConfigResolver(BotStore store, SettingsService settings, LocalSecretCipher secretCipher) {
        this.store = store;
        this.settings = settings;
        this.secretCipher = secretCipher;
    }

    public BotWebTools.SearchConfig currentConfig() {
        return resolve(store, settings, secretCipher);
    }

    static BotWebTools.SearchConfig resolve(
            BotStore store, SettingsService settings, LocalSecretCipher secretCipher) {
        WebSearchSettings cfg = store.ensureWebSearchSettings();
        String decryptedKey = "";
        if (!cfg.apiKeyEncrypted().isBlank() && secretCipher != null) {
            try {
                decryptedKey = secretCipher.decrypt(cfg.apiKeyEncrypted());
            } catch (RuntimeException error) {
                log.warn("Could not decrypt web search API key");
            }
        }
        String deepSeekKey = "";
        if (settings != null) {
            try {
                deepSeekKey = settings.providers().stream()
                        .filter(p -> p.baseUrl() != null
                                && p.baseUrl().toLowerCase().contains("deepseek")
                                && p.apiKey() != null
                                && !p.apiKey().isBlank())
                        .map(ProviderSettings::apiKey)
                        .findFirst()
                        .orElse("");
            } catch (RuntimeException ignored) {
                // Optional auto-reuse.
            }
        }
        return new BotWebTools.SearchConfig(
                cfg.provider(),
                cfg.endpointUrl(),
                decryptedKey,
                deepSeekKey,
                cfg.fallbackFreeEnabled(),
                cfg.maxResults(),
                cfg.timeoutSeconds());
    }
}
