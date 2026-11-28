package dev.javaharness.server.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.javaharness.adapters.bot.BotStore;
import dev.javaharness.adapters.bot.BotStore.Bot;
import dev.javaharness.adapters.bot.BotStore.BotSkill;
import dev.javaharness.adapters.bot.BotStore.Entry;
import dev.javaharness.server.service.BotSkillPackageLoader.CandidateBundle;
import dev.javaharness.server.service.BotSkillPackageLoader.ParsedPackage;
import dev.javaharness.spi.HarnessException;
import dev.javaharness.spi.session.SessionStore;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Bot 原生技能包服务（兼容 Claude Code SKILL.md 目录与压缩包格式）：
 * - 支持从 GitHub 仓库/目录链接、本机文件夹或面板上传的 .zip/.skill 包扫描技能；
 * - 严格两阶段确认：先生成待确认卡（列出脚本与可预览文件），用户显式勾选确认后才原子落盘；
 * - 后台任务通过 use_skill 按需加载 SKILL.md 正文与脚本目录；主 Bot 可统一查看、安装、卸载和复用全队技能。
 * 来源拉取、解压、YAML frontmatter 解析与路径安全校验委托给 {@link BotSkillPackageLoader}。
 */
public final class BotSkillService {
    public static final String SKILL_FILE = "SKILL.md";
    private static final Duration OFFER_TTL = Duration.ofMinutes(30);
    private static final int MAX_SKILLS_PER_BOT = 150;
    private static final int MAX_INSTRUCTIONS_CHARS = 40_000;

    public record OfferedSkill(
            String name,
            String description,
            String version,
            String sourceKind,
            String sourceRepo,
            String sourcePath,
            String sourceRef,
            int fileCount,
            List<String> scripts,
            long totalBytes,
            boolean userInvoked,
            String replaces) {}

    public record SkippedSkill(String folder, String reason) {}

    public record SkillOfferView(
            String offerId,
            String targetBotId,
            String targetBotName,
            List<OfferedSkill> skills,
            List<SkippedSkill> skipped,
            List<String> installed) {}

    public record SkillView(
            String id,
            String botId,
            String botName,
            String name,
            String description,
            String version,
            String sourceKind,
            String sourceRepo,
            String sourcePath,
            String sourceRef,
            int fileCount,
            List<String> scripts,
            long totalBytes,
            boolean userInvoked,
            int useCount,
            Instant lastUsedAt,
            Instant installedAt) {}

    public record SkillFileView(String path, long bytes, boolean script) {}

    public record SkillFileContent(String path, String content, boolean binary, boolean tooLarge, long bytes) {}

    private record StagedSkill(OfferedSkill meta, Map<String, byte[]> files) {}

    private record PendingOffer(
            String offerId,
            String chatBotId,
            Long entrySeq,
            String targetBotId,
            String targetBotName,
            List<StagedSkill> packages,
            List<SkippedSkill> skipped,
            Instant createdAt) {}

    private final BotStore store;
    private final SessionStore sessions;
    private final TransactionTemplate tx;
    private final Path skillsRoot;
    private final ObjectMapper json;
    private final BotSkillPackageLoader loader;
    private final ConcurrentHashMap<String, PendingOffer> offers = new ConcurrentHashMap<>();
    private volatile BotOrchestrator orchestrator;

    public BotSkillService(
            BotStore store, SessionStore sessions, TransactionTemplate tx, Path libraryRoot, ObjectMapper json) {
        this.store = store;
        this.sessions = sessions;
        this.tx = tx;
        Path normalizedLib = libraryRoot.toAbsolutePath().normalize();
        this.skillsRoot = normalizedLib.resolve("_skills").normalize();
        this.json = json;
        this.loader = new BotSkillPackageLoader();
        cleanupStagingDirs();
    }

    public void useOrchestrator(BotOrchestrator orchestrator) {
        this.orchestrator = orchestrator;
    }

    private void cleanupStagingDirs() {
        try {
            if (!Files.isDirectory(skillsRoot)) return;
            try (var stream = Files.list(skillsRoot)) {
                for (Path p : stream.toList()) {
                    if (p.getFileName().toString().startsWith(".staging-")) {
                        BotSkillPackageLoader.deleteTreeQuietly(p);
                    }
                }
            }
        } catch (IOException ignored) {
            // Best effort cleanup.
        }
    }

    /** 聊天内调用 install_skill：扫描来源并生成待用户勾选的确认卡（不落盘安装）。 */
    public SkillOfferView offerFromChat(String chatBotId, String targetBotIdOrName, String source) {
        Bot caller = store.getBot(chatBotId);
        Bot target = resolveTargetOwner(caller, targetBotIdOrName);
        CandidateBundle bundle = loader.loadSource(source);
        return createOffer(caller.id(), target, bundle, true);
    }

    /** 面板中通过粘贴 GitHub 链接或本地文件夹路径扫描技能包（不污染聊天记录）。 */
    public SkillOfferView offerFromPanelSource(String botId, String source) {
        Bot target = store.getBot(botId);
        CandidateBundle bundle = loader.loadSource(source);
        return createOffer(null, target, bundle, false);
    }

    /** 面板中上传 .zip 或 .skill 压缩包扫描技能包（不污染聊天记录）。 */
    public SkillOfferView offerFromUpload(String botId, String filename, byte[] bytes) {
        Bot target = store.getBot(botId);
        if (bytes == null || bytes.length == 0) throw new HarnessException("INVALID", "压缩包不能为空");
        if (bytes.length > BotSkillPackageLoader.MAX_ARCHIVE_BYTES) {
            throw new HarnessException("INVALID", "技能压缩包超过 60 MB 上限");
        }
        String cleanName = filename == null ? "skill.zip" : filename.replace('\\', '/');
        cleanName = cleanName.substring(cleanName.lastIndexOf('/') + 1).strip();
        String lower = cleanName.toLowerCase(Locale.ROOT);
        if (!lower.endsWith(".zip") && !lower.endsWith(".skill")) {
            throw new HarnessException("INVALID", "仅支持上传 .zip 或 .skill 格式的技能压缩包");
        }
        String baseName = cleanName.replaceFirst("(?i)\\.(zip|skill)$", "");
        Map<String, byte[]> files = BotSkillPackageLoader.unpackZipBytes(bytes, "");
        CandidateBundle bundle = new CandidateBundle(files, "UPLOAD", "", "", cleanName, baseName);
        return createOffer(null, target, bundle, false);
    }

    /** 用户确认或拒绝待安装技能卡；勾选的技能原子写入磁盘并入库。 */
    public SkillOfferView answerOffer(String callerBotId, String offerId, List<String> chosenNames) {
        pruneExpiredOffers();
        PendingOffer offer = offers.get(offerId);
        if (offer == null) {
            throw new HarnessException("NOT_FOUND", "该技能安装确认卡已过期或已处理，请重新扫描");
        }
        if (offer.chatBotId() != null && !offer.chatBotId().equals(callerBotId)) {
            throw new HarnessException("CONFLICT", "确认卡不属于当前 Bot 对话");
        }
        if (offer.chatBotId() == null && !offer.targetBotId().equals(callerBotId)) {
            throw new HarnessException("CONFLICT", "上传确认卡不属于当前 Bot");
        }
        List<String> picked = chosenNames == null
                ? List.of()
                : chosenNames.stream().filter(s -> s != null && !s.isBlank()).distinct().toList();

        Set<String> available = new HashSet<>();
        for (StagedSkill st : offer.packages()) available.add(st.meta().name());
        for (String name : picked) {
            if (!available.contains(name)) {
                throw new HarnessException("INVALID", "确认卡中不存在技能：" + name);
            }
        }

        List<StagedSkill> toInstall = offer.packages().stream()
                .filter(st -> picked.contains(st.meta().name()))
                .toList();

        if (!toInstall.isEmpty()) {
            List<BotSkill> existing = store.skillsForBot(offer.targetBotId());
            Set<String> existingNames = new HashSet<>();
            for (BotSkill s : existing) existingNames.add(s.name());
            long added = toInstall.stream().filter(st -> !existingNames.contains(st.meta().name())).count();
            if (existing.size() + added > MAX_SKILLS_PER_BOT) {
                throw new HarnessException("CONFLICT", "单个 Bot 最多安装 " + MAX_SKILLS_PER_BOT + " 个技能");
            }
            for (StagedSkill st : toInstall) {
                Path targetDir = skillFolder(offer.targetBotId(), st.meta().name());
                BotSkillPackageLoader.placeFilesAtomically(
                        skillsRoot, targetDir, offer.offerId(), st.meta().name(), st.files());
                String scriptsJson = writeJsonQuietly(st.meta().scripts());
                write(() -> {
                    store.upsertSkill(
                            offer.targetBotId(),
                            st.meta().name(),
                            st.meta().description(),
                            st.meta().version(),
                            st.meta().sourceKind(),
                            st.meta().sourceRepo(),
                            st.meta().sourcePath(),
                            st.meta().sourceRef(),
                            st.meta().fileCount(),
                            scriptsJson,
                            st.meta().totalBytes(),
                            st.meta().userInvoked());
                    long seq = store.latestEntrySeq(offer.targetBotId());
                    store.recordChange(
                            offer.targetBotId(),
                            seq,
                            "install_skill",
                            "SKILL_INSTALLED",
                            "安装技能「" + st.meta().name() + "」",
                            "",
                            st.meta().description());
                    return null;
                });
            }
        }

        offers.remove(offerId);
        SkillOfferView settled = new SkillOfferView(
                offer.offerId(),
                offer.targetBotId(),
                offer.targetBotName(),
                offer.packages().stream().map(StagedSkill::meta).toList(),
                offer.skipped(),
                picked);

        if (offer.chatBotId() != null && offer.entrySeq() != null) {
            String settledJson = writeJsonQuietly(settled);
            write(() -> {
                store.updateEntryAttachmentsJson(offer.chatBotId(), offer.entrySeq(), settledJson);
                return null;
            });
        }
        if (orchestrator != null && !picked.isEmpty()) {
            orchestrator.pushNotice(
                    "SKILL_INSTALLED",
                    offer.targetBotId(),
                    offer.targetBotName(),
                    "已安装技能",
                    offer.targetBotName() + " 安装了 " + String.join("、", picked));
        }
        return settled;
    }

    /** 卸载指定 Bot 名下的一个或多个技能（主 Bot 可代卸载团队任意 Bot 的技能）。 */
    public List<String> removeSkills(String callerBotId, String targetBotIdOrName, List<String> names) {
        if (names == null || names.isEmpty()) throw new HarnessException("INVALID", "请指定要卸载的技能名称");
        Bot caller = store.getBot(callerBotId);
        Bot target = resolveTargetOwner(caller, targetBotIdOrName);
        List<String> cleaned = names.stream().filter(s -> s != null && !s.isBlank()).distinct().toList();
        if (cleaned.isEmpty()) throw new HarnessException("INVALID", "请指定要卸载的技能名称");
        List<BotSkill> existing = store.skillsForBot(target.id());
        Set<String> known = new HashSet<>();
        for (BotSkill s : existing) known.add(s.name());
        for (String name : cleaned) {
            if (!known.contains(name)) {
                throw new HarnessException("NOT_FOUND", "技能不存在：" + name);
            }
        }
        write(() -> {
            store.deleteSkills(target.id(), cleaned);
            long seq = store.latestEntrySeq(target.id());
            store.recordChange(
                    target.id(),
                    seq,
                    "remove_skill",
                    "SKILL_REMOVED",
                    "卸载技能：" + String.join("、", cleaned),
                    String.join(", ", cleaned),
                    "");
            return null;
        });
        for (String name : cleaned) {
            BotSkillPackageLoader.deleteTreeQuietly(skillFolder(target.id(), name));
        }
        return cleaned;
    }

    /** 列出面板可见技能：普通 Bot 看自己，主 Bot 看全团队（自己排最前）。 */
    public List<SkillView> listViews(String botId) {
        Bot current = store.getBot(botId);
        Map<String, Bot> botById = new LinkedHashMap<>();
        for (Bot b : store.listBots(false)) botById.put(b.id(), b);
        List<BotSkill> raw = current.main() ? store.allSkills() : store.skillsForBot(current.id());
        var views = new ArrayList<SkillView>(raw.size());
        for (BotSkill s : raw) {
            Bot owner = botById.get(s.botId());
            if (owner == null) continue;
            views.add(new SkillView(
                    s.id(),
                    s.botId(),
                    owner.name(),
                    s.name(),
                    s.description(),
                    s.version(),
                    s.sourceKind(),
                    s.sourceRepo(),
                    s.sourcePath(),
                    s.sourceRef(),
                    s.fileCount(),
                    parseStringList(s.scriptsJson()),
                    s.totalBytes(),
                    s.userInvoked(),
                    s.useCount(),
                    s.lastUsedAt(),
                    s.installedAt()));
        }
        if (current.main()) {
            views.sort(Comparator.comparingInt((SkillView v) -> v.botId().equals(current.id()) ? 0 : 1)
                    .thenComparing(SkillView::botName)
                    .thenComparing(SkillView::name));
        }
        return views;
    }

    /** 预览尚未安装的待确认卡里的技能文件列表（SKILL.md 排第一）。 */
    public List<SkillFileView> listOfferFiles(String offerId, String skillName) {
        StagedSkill staged = requireOfferSkill(offerId, skillName);
        return staged.files().entrySet().stream()
                .map(e -> new SkillFileView(e.getKey(), e.getValue().length, isScriptPath(e.getKey())))
                .sorted(Comparator.comparingInt((SkillFileView f) -> SKILL_FILE.equals(f.path()) ? 0 : 1)
                        .thenComparing(SkillFileView::path))
                .toList();
    }

    public SkillFileContent readOfferFile(String offerId, String skillName, String filePath) {
        StagedSkill staged = requireOfferSkill(offerId, skillName);
        String rel = BotSkillPackageLoader.normalizeRelPath(filePath);
        byte[] data = staged.files().get(rel);
        if (data == null) throw new HarnessException("NOT_FOUND", "文件不存在：" + rel);
        return BotSkillPackageLoader.toFileContent(rel, data);
    }

    /** 列出已安装技能的磁盘文件列表（SKILL.md 排第一）。 */
    public List<SkillFileView> listInstalledFiles(String botId, String skillName) {
        store.requireSkill(botId, skillName);
        Path dir = skillFolder(botId, skillName);
        if (!Files.isDirectory(dir)) return List.of();
        var result = new ArrayList<SkillFileView>();
        try (var stream = Files.walk(dir)) {
            for (Path p : stream.filter(p -> Files.isRegularFile(p) && !Files.isSymbolicLink(p)).toList()) {
                String rel = dir.relativize(p).toString().replace('\\', '/');
                if (BotSkillPackageLoader.hasJunkSegment(rel)) continue;
                result.add(new SkillFileView(rel, Files.size(p), isScriptPath(rel)));
            }
        } catch (IOException error) {
            throw new HarnessException("UNAVAILABLE", "读取技能目录失败");
        }
        result.sort(Comparator.comparingInt((SkillFileView f) -> SKILL_FILE.equals(f.path()) ? 0 : 1)
                .thenComparing(SkillFileView::path));
        return result;
    }

    public SkillFileContent readInstalledFile(String botId, String skillName, String filePath) {
        store.requireSkill(botId, skillName);
        String rel = BotSkillPackageLoader.normalizeRelPath(filePath);
        checkRelativePath(rel);
        Path dir = skillFolder(botId, skillName);
        Path target = dir.resolve(rel).normalize();
        if (!target.startsWith(dir) || !Files.isRegularFile(target) || Files.isSymbolicLink(target)) {
            throw new HarnessException("NOT_FOUND", "技能文件不存在：" + rel);
        }
        try {
            byte[] data = Files.readAllBytes(target);
            return BotSkillPackageLoader.toFileContent(rel, data);
        } catch (IOException error) {
            throw new HarnessException("UNAVAILABLE", "无法读取技能文件");
        }
    }

    /** 后台任务按需打开技能（use_skill）：支持主 Bot 用 `botId/skillName` 复用任意 Bot 技能。 */
    public String useSkill(String taskBotId, String wanted) {
        Bot caller = store.getBot(taskBotId);
        String raw = wanted == null ? "" : wanted.strip();
        if (raw.isEmpty()) throw new HarnessException("INVALID", "请指定技能名称");

        String explicitOwner = null;
        String skillName = raw;
        int slash = raw.indexOf('/');
        if (slash >= 0) {
            explicitOwner = raw.substring(0, slash).strip();
            skillName = raw.substring(slash + 1).strip();
        }

        List<BotSkill> pool = caller.main() ? store.allSkills() : store.skillsForBot(caller.id());
        String finalOwner = explicitOwner;
        String finalName = skillName;
        List<BotSkill> matches = pool.stream()
                .filter(s -> s.name().equals(finalName) && (finalOwner == null || s.botId().equals(finalOwner)))
                .toList();
        BotSkill chosen = matches.stream()
                .filter(s -> s.botId().equals(caller.id()))
                .findFirst()
                .orElse(matches.size() == 1 ? matches.getFirst() : null);
        if (chosen == null) {
            List<String> usable = pool.stream()
                    .map(s -> s.botId().equals(caller.id()) ? s.name() : s.botId() + "/" + s.name())
                    .toList();
            if (matches.size() > 1) {
                throw new HarnessException(
                        "CONFLICT",
                        "多个 Bot 都安装了同名技能「" + skillName + "」，请使用「BotID/" + skillName + "」指定。可用："
                                + String.join("、", usable));
            }
            throw new HarnessException(
                    "NOT_FOUND", "没有可用的技能「" + wanted + "」。可用：" + (usable.isEmpty() ? "无" : String.join("、", usable)));
        }

        Path dir = skillFolder(chosen.botId(), chosen.name());
        Path skillMd = dir.resolve(SKILL_FILE);
        if (!Files.isRegularFile(skillMd)) {
            throw new HarnessException("NOT_FOUND", "技能「" + chosen.name() + "」的磁盘文件缺失，请重新安装");
        }
        String rawMd;
        try {
            rawMd = Files.readString(skillMd, StandardCharsets.UTF_8);
        } catch (IOException error) {
            throw new HarnessException("UNAVAILABLE", "无法读取技能说明文件");
        }
        String body = extractSkillBody(rawMd);
        if (body.length() > MAX_INSTRUCTIONS_CHARS) {
            body = body.substring(0, MAX_INSTRUCTIONS_CHARS) + "\n……（正文较长，后续部分请用 library_read 分段读取）";
        }

        List<SkillFileView> files = listInstalledFiles(chosen.botId(), chosen.name());
        String libRelDir = "_skills/" + chosen.botId() + "/" + chosen.name();
        write(() -> {
            store.incrementSkillUse(chosen.botId(), chosen.name());
            return null;
        });

        var sb = new StringBuilder();
        sb.append("技能：").append(chosen.name());
        if (!chosen.version().isBlank()) sb.append(" (v").append(chosen.version()).append(')');
        sb.append('\n');
        sb.append("资料库相对目录（用于 library_read）：").append(libRelDir).append('\n');
        sb.append("本地绝对目录（用于脚本执行）：").append(dir.toAbsolutePath()).append('\n');
        sb.append("包含文件（共 ").append(files.size()).append(" 个）：\n");
        int shown = 0;
        for (SkillFileView f : files) {
            if (shown++ >= 80) {
                sb.append("... 其余 ").append(files.size() - 80).append(" 个文件\n");
                break;
            }
            sb.append("- ").append(libRelDir).append('/').append(f.path());
            if (f.script()) sb.append(" [脚本]");
            sb.append('\n');
        }
        sb.append("\n--- SKILL.md 指引 ---\n").append(body);
        return sb.toString();
    }

    // ---- Package-private delegates for existing tests ----

    static Map<String, byte[]> unpackZipBytes(byte[] zipBytes, String stripSubdirAfterTop) {
        return BotSkillPackageLoader.unpackZipBytes(zipBytes, stripSubdirAfterTop);
    }

    static ParsedPackage validatePackage(Map<String, byte[]> files, String folderName) {
        return BotSkillPackageLoader.validatePackage(files, folderName);
    }

    static Map<String, String> parseFrontmatter(String markdown) {
        return BotSkillPackageLoader.parseFrontmatter(markdown);
    }

    static String extractSkillBody(String markdown) {
        return BotSkillPackageLoader.extractSkillBody(markdown);
    }

    static void checkRelativePath(String path) {
        BotSkillPackageLoader.checkRelativePath(path);
    }

    static boolean isScriptPath(String path) {
        return BotSkillPackageLoader.isScriptPath(path);
    }

    // ---- Internal helpers ----

    private Bot resolveTargetOwner(Bot caller, String targetBotIdOrName) {
        if (targetBotIdOrName == null || targetBotIdOrName.isBlank()) return caller;
        String cleaned = targetBotIdOrName.strip();
        if (cleaned.startsWith("@")) cleaned = cleaned.substring(1).strip();
        Bot target = store.findBotByName(cleaned);
        if (target == null) target = store.getBot(cleaned);
        if (!target.id().equals(caller.id()) && !caller.main()) {
            throw new HarnessException("CONFLICT", "只有主 Bot 可以帮其他 Bot 安装或卸载技能");
        }
        return target;
    }

    private SkillOfferView createOffer(String chatBotId, Bot target, CandidateBundle bundle, boolean appendChatCard) {
        List<String> folders = BotSkillPackageLoader.findSkillFolders(bundle.files().keySet());
        if (folders.isEmpty()) {
            throw new HarnessException("INVALID", "未找到任何包含 SKILL.md 的有效技能目录");
        }
        if (folders.size() > MAX_SKILLS_PER_BOT) {
            throw new HarnessException("INVALID", "单次扫描出的技能超过上限（" + MAX_SKILLS_PER_BOT + " 个）");
        }

        Map<String, BotSkill> existingByName = new HashMap<>();
        for (BotSkill s : store.skillsForBot(target.id())) existingByName.put(s.name(), s);

        var staged = new ArrayList<StagedSkill>();
        var skipped = new ArrayList<SkippedSkill>();
        var seenNames = new HashSet<String>();
        for (String folder : folders) {
            String prefix = folder.isEmpty() ? "" : folder + "/";
            String folderName = folder.isEmpty()
                    ? bundle.rootName()
                    : folder.substring(folder.lastIndexOf('/') + 1);
            var skillFiles = new LinkedHashMap<String, byte[]>();
            for (var entry : bundle.files().entrySet()) {
                if (entry.getKey().startsWith(prefix)) {
                    String rel = entry.getKey().substring(prefix.length());
                    if (!rel.isEmpty()) skillFiles.put(rel, entry.getValue());
                }
            }
            try {
                ParsedPackage pkg = validatePackage(skillFiles, folderName);
                if (pkg.internal() && folders.size() > 1) continue;
                if (!seenNames.add(pkg.name())) continue;
                BotSkill existing = existingByName.get(pkg.name());
                String srcPath = BotSkillPackageLoader.joinRepoPath(bundle.sourcePrefix(), folder);
                OfferedSkill meta = new OfferedSkill(
                        pkg.name(),
                        pkg.description(),
                        pkg.version(),
                        bundle.sourceKind(),
                        bundle.sourceRepo(),
                        srcPath,
                        bundle.sourceRef(),
                        pkg.fileCount(),
                        pkg.scripts(),
                        pkg.totalBytes(),
                        pkg.userInvoked(),
                        existing == null ? null : (existing.version().isBlank() ? "已安装版" : existing.version()));
                staged.add(new StagedSkill(meta, skillFiles));
            } catch (RuntimeException error) {
                if (folders.size() == 1) throw error;
                skipped.add(new SkippedSkill(folderName, error.getMessage() == null ? "格式无效" : error.getMessage()));
            }
        }
        if (staged.isEmpty()) {
            throw new HarnessException(
                    "INVALID",
                    skipped.isEmpty() ? "未找到可安装的技能" : "扫描到的技能均校验未通过：" + skipped.getFirst().reason());
        }

        pruneExpiredOffers();
        String offerId = "sk-" + UUID.randomUUID().toString().substring(0, 12);
        SkillOfferView view = new SkillOfferView(
                offerId,
                target.id(),
                target.name(),
                staged.stream().map(StagedSkill::meta).toList(),
                skipped,
                null);

        Long entrySeq = null;
        if (appendChatCard && chatBotId != null) {
            String cardJson = writeJsonQuietly(view);
            String summaryText = staged.size() == 1
                    ? "技能安装确认：" + staged.getFirst().meta().name()
                    : "技能安装确认：发现 " + staged.size() + " 个技能";
            Entry appended = write(() -> store.appendEntry(
                    chatBotId, "", "SKILL_OFFER", summaryText, null, "", cardJson, "[]", "", "", "", ""));
            entrySeq = appended.seq();
        }
        offers.put(
                offerId,
                new PendingOffer(offerId, chatBotId, entrySeq, target.id(), target.name(), staged, skipped, Instant.now()));
        return view;
    }

    private Path skillFolder(String botId, String skillName) {
        Path target = skillsRoot.resolve(botId).resolve(skillName).normalize();
        if (!target.startsWith(skillsRoot)) throw new HarnessException("INVALID", "非法技能路径");
        return target;
    }

    private StagedSkill requireOfferSkill(String offerId, String skillName) {
        pruneExpiredOffers();
        PendingOffer offer = offers.get(offerId);
        if (offer == null) throw new HarnessException("NOT_FOUND", "确认卡已过期");
        return offer.packages().stream()
                .filter(p -> p.meta().name().equals(skillName))
                .findFirst()
                .orElseThrow(() -> new HarnessException("NOT_FOUND", "确认卡中不存在技能：" + skillName));
    }

    private void pruneExpiredOffers() {
        Instant cutoff = Instant.now().minus(OFFER_TTL);
        offers.entrySet().removeIf(e -> e.getValue().createdAt().isBefore(cutoff));
    }

    private List<String> parseStringList(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        try {
            var node = json.readTree(raw);
            if (!node.isArray()) return List.of();
            var list = new ArrayList<String>();
            for (var item : node) {
                if (item.isTextual()) list.add(item.asText());
            }
            return List.copyOf(list);
        } catch (Exception ignored) {
            return List.of();
        }
    }

    private String writeJsonQuietly(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (Exception error) {
            throw new IllegalStateException(error);
        }
    }

    private <T> T write(Supplier<T> work) {
        synchronized (sessions) {
            return tx.execute(status -> work.get());
        }
    }
}
