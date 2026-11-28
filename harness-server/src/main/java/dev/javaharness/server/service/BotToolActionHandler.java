package dev.javaharness.server.service;

import dev.javaharness.adapters.bot.BotStore;
import dev.javaharness.adapters.bot.BotStore.Bot;
import dev.javaharness.adapters.bot.BotStore.BotFile;
import dev.javaharness.adapters.bot.BotStore.Entry;
import dev.javaharness.adapters.bot.BotStore.Fact;
import dev.javaharness.adapters.bot.BotStore.MiniApp;
import dev.javaharness.adapters.bot.BotStore.Playbook;
import dev.javaharness.adapters.bot.BotStore.Routine;
import dev.javaharness.adapters.bot.BotStore.Task;
import dev.javaharness.adapters.settings.ModelProfile;
import dev.javaharness.spi.HarnessException;
import dev.javaharness.spi.run.ApprovalMode;
import dev.javaharness.spi.session.SessionStore;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.Function;
import java.util.function.Supplier;

/** 处理 Bot 聊天工具（BotChatTools）触发的成员、做法、例行任务、记忆与技能管理操作。 */
final class BotToolActionHandler {
    @FunctionalInterface
    interface NoticePusher {
        void push(String kind, String botId, String botName, String title, String detail);
    }

    private final BotStore store;
    private final SessionStore sessions;
    private final SettingsService settings;
    private final Function<Supplier<?>, Object> writeTx;
    private final NoticePusher noticePusher;
    private final Function<String, Task> taskCanceller;
    private final Supplier<BotRoutineScheduler> routines;
    private final Supplier<BotSkillService> skills;

    BotToolActionHandler(
            BotStore store,
            SessionStore sessions,
            SettingsService settings,
            Function<Supplier<?>, Object> writeTx,
            NoticePusher noticePusher,
            Function<String, Task> taskCanceller,
            Supplier<BotRoutineScheduler> routines,
            Supplier<BotSkillService> skills) {
        this.store = store;
        this.sessions = sessions;
        this.settings = settings;
        this.writeTx = writeTx;
        this.noticePusher = noticePusher;
        this.taskCanceller = taskCanceller;
        this.routines = routines;
        this.skills = skills;
    }

    @SuppressWarnings("unchecked")
    private <T> T write(Supplier<T> work) {
        return (T) writeTx.apply(work);
    }

    List<Bot> listBots() {
        return store.listBots(false);
    }

    Bot resolveBot(String idOrName) {
        if (idOrName == null || idOrName.isBlank()) throw new HarnessException("INVALID", "未指定 Bot");
        String cleaned = idOrName.strip();
        if (cleaned.startsWith("@")) cleaned = cleaned.substring(1).strip();
        Bot byName = store.findBotByName(cleaned);
        if (byName != null) return byName;
        return store.getBot(cleaned);
    }

    Bot createBot(
            String name, String roleSummary, String systemPrompt, String shape, String color, String workspaceId) {
        String cleanName = validateBotName(name, null);
        String cleanRole = roleSummary == null ? "" : roleSummary.strip();
        String cleanPrompt = systemPrompt == null ? "" : systemPrompt.strip();
        String normalizedShape = BotTemplates.normalizeShape(shape);
        String normalizedColor = BotTemplates.normalizeColor(color);
        String ws = validateWorkspaceId(workspaceId);
        Bot created = write(() -> {
            String chatSessionId = sessions.createSession("Bot · " + cleanName).id();
            return store.insertBot(
                    "",
                    cleanName,
                    cleanRole,
                    cleanPrompt,
                    false,
                    normalizedShape,
                    normalizedColor,
                    false,
                    ws,
                    "",
                    null,
                    "",
                    null,
                    "",
                    ApprovalMode.SMART.name(),
                    chatSessionId);
        });
        noticePusher.push("BOT_CREATED", created.id(), created.name(), "新成员入职", created.name() + " 已加入团队");
        return created;
    }

    Bot updateBotFromTool(
            String botIdOrName,
            String name,
            String roleSummary,
            String systemPrompt,
            String workspaceId,
            String approvalMode) {
        Bot existing = resolveBot(botIdOrName);
        String nextName = name == null || name.isBlank() ? existing.name() : validateBotName(name, existing.id());
        String nextRole = roleSummary == null ? existing.roleSummary() : roleSummary.strip();
        String nextPrompt = systemPrompt == null ? existing.systemPrompt() : systemPrompt.strip();
        String nextWs = workspaceId == null ? existing.workspaceId() : validateWorkspaceId(workspaceId);
        String nextApproval = approvalMode == null || approvalMode.isBlank()
                ? existing.approvalMode()
                : BotMessageSupport.parseApprovalMode(approvalMode).name();
        return write(() -> {
            Bot saved = store.updateBot(new Bot(
                    existing.id(),
                    existing.sectionId(),
                    nextName,
                    nextRole,
                    nextPrompt,
                    existing.main(),
                    existing.shape(),
                    existing.color(),
                    existing.avatarPath(),
                    existing.outfitJson(),
                    existing.hidden(),
                    existing.pinned(),
                    existing.ordinal(),
                    nextWs,
                    existing.chatProfileId(),
                    existing.chatReasoningEffort(),
                    existing.taskProfileId(),
                    existing.taskReasoningEffort(),
                    existing.externalAgentId(),
                    nextApproval,
                    existing.chatSessionId(),
                    existing.lastSeenAt(),
                    existing.createdAt(),
                    existing.archived(),
                    existing.revision(),
                    existing.lastSeq()));
            long seq = store.latestEntrySeq(existing.id());
            if (!nextName.equals(existing.name())) {
                store.recordChange(
                        existing.id(),
                        seq,
                        "update_my_name",
                        "NAME_UPDATED",
                        "改名为「" + nextName + "」",
                        existing.name(),
                        nextName);
            }
            if (!nextPrompt.equals(existing.systemPrompt())) {
                store.recordChange(
                        existing.id(),
                        seq,
                        "update_my_instructions",
                        "PROMPT_UPDATED",
                        BotMessageSupport.clip(nextPrompt, 120),
                        existing.systemPrompt(),
                        nextPrompt);
            }
            return saved;
        });
    }

    void archiveBotFromTool(String botIdOrName) {
        Bot target = resolveBot(botIdOrName);
        if (target.main()) throw new HarnessException("CONFLICT", "主 Bot 不能归档");
        write(() -> {
            store.archiveBot(target.id());
            return null;
        });
    }

    Playbook savePlaybookFromTool(
            String botId, String id, String name, String whenToUse, String steps, String notes) {
        String cleanName = name == null ? "" : name.strip();
        String cleanSteps = steps == null ? "" : steps.strip();
        if (cleanName.isEmpty() || cleanName.length() > 80) throw new HarnessException("INVALID", "做法名称需为 1–80 个字符");
        if (cleanSteps.isEmpty()) throw new HarnessException("INVALID", "做法步骤不能为空");
        Bot bot = store.getBot(botId);
        Playbook before = id == null || id.isBlank() ? null : findPlaybookQuietly(id);
        Playbook saved = write(() -> {
            Playbook p = store.savePlaybook(id, botId, cleanName, whenToUse, cleanSteps, notes, "");
            store.recordChange(
                    botId,
                    store.latestEntrySeq(botId),
                    "save_playbook",
                    "PLAYBOOK_SAVED",
                    (before == null ? "新增做法「" : "更新做法「") + p.name() + "」",
                    before == null ? "" : before.steps(),
                    p.steps());
            return p;
        });
        noticePusher.push("PLAYBOOK_SAVED", bot.id(), bot.name(), "学会新做法", bot.name() + " 记住了「" + saved.name() + "」");
        return saved;
    }

    void deletePlaybookFromTool(String botId, String playbookId) {
        Playbook existing = store.playbook(playbookId);
        if (!existing.botId().equals(botId)) throw new HarnessException("CONFLICT", "该做法不属于当前 Bot");
        write(() -> {
            store.deletePlaybook(playbookId);
            return null;
        });
    }

    String setModelFromTool(String callerBotId, String targetBotIdOrName, String scope, String modelProfileId) {
        Bot caller = store.getBot(callerBotId);
        Bot target = resolveBot(targetBotIdOrName);
        if (!target.id().equals(caller.id()) && !caller.main()) {
            throw new HarnessException("CONFLICT", "只有主 Bot 可以修改其他 Bot 的模型配置");
        }
        String normalizedScope = scope == null ? "" : scope.strip().toLowerCase();
        if (!"chat".equals(normalizedScope) && !"task".equals(normalizedScope)) {
            throw new HarnessException("INVALID", "target 必须为 chat 或 task");
        }
        String resolvedProfileId = resolveProfileIdOrDefault(modelProfileId);
        write(() -> store.updateBot(new Bot(
                target.id(),
                target.sectionId(),
                target.name(),
                target.roleSummary(),
                target.systemPrompt(),
                target.main(),
                target.shape(),
                target.color(),
                target.avatarPath(),
                target.outfitJson(),
                target.hidden(),
                target.pinned(),
                target.ordinal(),
                target.workspaceId(),
                "chat".equals(normalizedScope) ? resolvedProfileId : target.chatProfileId(),
                target.chatReasoningEffort(),
                "task".equals(normalizedScope) ? resolvedProfileId : target.taskProfileId(),
                target.taskReasoningEffort(),
                target.externalAgentId(),
                target.approvalMode(),
                target.chatSessionId(),
                target.lastSeenAt(),
                target.createdAt(),
                target.archived(),
                target.revision(),
                target.lastSeq())));
        String label = resolvedProfileId.isEmpty() ? "继承全局主模型" : resolvedProfileId;
        return "已将 " + target.name() + " 的" + ("chat".equals(normalizedScope) ? "聊天" : "后台任务") + "模型设置为：" + label;
    }

    List<Entry> searchHistory(String botId, String query, int limit) {
        return store.searchEntries(botId, query, limit);
    }

    List<Entry> readHistory(String botId, long aroundSeq, int window) {
        return store.entriesAround(botId, aroundSeq, window);
    }

    List<BotFile> listLibraryFiles(String botId) {
        return store.files(botId);
    }

    Routine createRoutineFromTool(
            String botId,
            String name,
            String instruction,
            String scheduleKind,
            String scheduleTime,
            Integer scheduleWeekday,
            String cron,
            String timezone,
            String playbookId,
            String modelProfileId) {
        BotRoutineScheduler scheduler = routines.get();
        if (scheduler == null) throw new HarnessException("UNAVAILABLE", "例行任务调度器未启用");
        return scheduler.save(
                botId,
                new BotRoutineScheduler.RoutineDraft(
                        "",
                        name,
                        instruction,
                        playbookId,
                        modelProfileId,
                        null,
                        scheduleKind,
                        scheduleTime,
                        scheduleWeekday,
                        cron,
                        timezone,
                        true,
                        0));
    }

    Routine toggleRoutineFromTool(String botId, String routineId, boolean enabled) {
        BotRoutineScheduler scheduler = routines.get();
        if (scheduler == null) throw new HarnessException("UNAVAILABLE", "例行任务调度器未启用");
        Routine existing = store.routine(routineId);
        if (!existing.botId().equals(botId)) throw new HarnessException("CONFLICT", "该例行任务不属于当前 Bot");
        return scheduler.toggle(routineId, enabled);
    }

    void deleteRoutineFromTool(String botId, String routineId) {
        BotRoutineScheduler scheduler = routines.get();
        if (scheduler == null) throw new HarnessException("UNAVAILABLE", "例行任务调度器未启用");
        Routine existing = store.routine(routineId);
        if (!existing.botId().equals(botId)) throw new HarnessException("CONFLICT", "该例行任务不属于当前 Bot");
        scheduler.delete(routineId);
    }

    Routine setRoutinePlaybookFromTool(String botId, String routineId, String playbookId) {
        Routine existing = store.routine(routineId);
        if (!existing.botId().equals(botId)) throw new HarnessException("CONFLICT", "该例行任务不属于当前 Bot");
        String cleanPlaybook = playbookId == null ? "" : playbookId.strip();
        if (!cleanPlaybook.isEmpty()) {
            Playbook pb = store.playbook(cleanPlaybook);
            if (!pb.botId().equals(botId)) throw new HarnessException("CONFLICT", "该做法不属于当前 Bot");
        }
        return write(() -> store.updateRoutinePlaybook(routineId, cleanPlaybook));
    }

    List<Routine> listRoutinesFromTool(String botId) {
        return store.routines(botId);
    }

    List<MiniApp> listAppsFromTool(String botId) {
        return store.miniApps(botId);
    }

    Fact rememberFromTool(String botId, String scope, String text) {
        String clean = text == null ? "" : text.strip();
        if (clean.isEmpty() || clean.length() > 500) throw new HarnessException("INVALID", "记忆内容需为 1–500 个字符");
        String normalizedScope = "USER".equalsIgnoreCase(scope) ? "USER" : "BOT";
        Bot bot = store.getBot(botId);
        int maxPerScope = store.ensureLimits().maxFactsPerScope();
        Fact saved = write(() -> {
            Fact created = store.addFact(normalizedScope, botId, clean, maxPerScope);
            store.recordChange(
                    botId,
                    store.latestEntrySeq(botId),
                    "remember",
                    "FACT_ADDED",
                    ("USER".equals(normalizedScope) ? "[用户共享] " : "[专属] ") + BotMessageSupport.clip(clean, 120),
                    "",
                    clean);
            return created;
        });
        noticePusher.push("FACT_SAVED", bot.id(), bot.name(), "记住新信息", BotMessageSupport.clip(clean, 60));
        return saved;
    }

    void forgetFromTool(String botId, String factId) {
        Fact existing = store.fact(factId);
        if ("BOT".equals(existing.scope()) && !existing.botId().equals(botId)) {
            throw new HarnessException("CONFLICT", "不能删除其他 Bot 的专属记忆");
        }
        write(() -> {
            store.deleteFact(factId);
            store.recordChange(
                    botId,
                    store.latestEntrySeq(botId),
                    "forget",
                    "FACT_REMOVED",
                    BotMessageSupport.clip(existing.content(), 120),
                    existing.content(),
                    "");
            return null;
        });
    }

    Task stopTaskFromTool(String botId, String taskId) {
        Task existing = store.task(taskId);
        if (!existing.originBotId().equals(botId) && !existing.botId().equals(botId)) {
            throw new HarnessException("CONFLICT", "该后台任务不是你发起的，无法停止");
        }
        return taskCanceller.apply(taskId);
    }

    String listBotLevelsFromTool() {
        List<Bot> bots = store.listBots(false);
        record RankRow(Bot bot, BotTemplates.Experience exp) {}
        var rows = new ArrayList<RankRow>(bots.size());
        for (Bot bot : bots) {
            var exp = BotTemplates.experience(
                    store.countActiveTurns(bot.id()),
                    store.playbooks(bot.id()).size(),
                    store.countCompletedPlaybookTasks(bot.id()),
                    store.countCompletedTasks(bot.id()));
            rows.add(new RankRow(bot, exp));
        }
        rows.sort(Comparator.comparingInt((RankRow r) -> r.exp().xp()).reversed());
        var sb = new StringBuilder();
        for (int i = 0; i < rows.size(); i++) {
            var row = rows.get(i);
            sb.append(i + 1)
                    .append(". [")
                    .append(row.bot().name())
                    .append("](bot:")
                    .append(row.bot().id())
                    .append(") Lv.")
                    .append(row.exp().level())
                    .append("（")
                    .append(row.exp().tier())
                    .append("，")
                    .append(row.exp().xp())
                    .append(" XP）\n");
        }
        return sb.isEmpty() ? "暂无团队成员" : sb.toString().strip();
    }

    String installSkillFromTool(String botId, String targetBotIdOrName, String source) {
        BotSkillService skillService = skills.get();
        if (skillService == null) throw new HarnessException("UNAVAILABLE", "技能服务未启用");
        BotSkillService.SkillOfferView offer = skillService.offerFromChat(botId, targetBotIdOrName, source);
        var sb = new StringBuilder();
        sb.append("已在聊天中生成待确认安装卡（offer_id=")
                .append(offer.offerId())
                .append("），目标 Bot：")
                .append(offer.targetBotName())
                .append("，共发现 ")
                .append(offer.skills().size())
                .append(" 个技能：\n");
        for (var s : offer.skills()) {
            sb.append("- ").append(s.name()).append("：").append(s.description());
            if (!s.scripts().isEmpty()) {
                sb.append("（含 ").append(s.scripts().size()).append(" 个可执行脚本）");
            }
            if (s.replaces() != null) sb.append(" [将覆盖已有版本]");
            sb.append('\n');
        }
        if (!offer.skipped().isEmpty()) {
            sb.append("已跳过无法安装的项：\n");
            for (var sk : offer.skipped()) {
                sb.append("- ").append(sk.folder()).append("：").append(sk.reason()).append('\n');
            }
        }
        sb.append("请用简短的话向用户说明这些技能的作用及是否含脚本，提示用户在卡片上勾选并点击「装上」，不要声称已经安装完成。");
        return sb.toString();
    }

    String removeSkillFromTool(String botId, String targetBotIdOrName, List<String> names) {
        BotSkillService skillService = skills.get();
        if (skillService == null) throw new HarnessException("UNAVAILABLE", "技能服务未启用");
        List<String> removed = skillService.removeSkills(botId, targetBotIdOrName, names);
        return "已卸载技能：" + String.join("、", removed);
    }

    private String resolveProfileIdOrDefault(String raw) {
        String cleaned = raw == null ? "" : raw.strip();
        if (cleaned.isEmpty() || "default".equalsIgnoreCase(cleaned) || "主模型".equals(cleaned)) return "";
        for (ModelProfile profile : settings.profiles()) {
            if (profile.id().equals(cleaned) || profile.displayName().equalsIgnoreCase(cleaned)) {
                return "default".equals(profile.id()) ? "" : profile.id();
            }
        }
        throw new HarnessException("NOT_FOUND", "找不到指定的模型配置：" + cleaned);
    }

    private String validateBotName(String raw, String selfId) {
        String name = raw == null ? "" : raw.replaceAll("\\p{Cntrl}", " ").strip();
        if (name.isEmpty() || name.length() > 30) throw new HarnessException("INVALID", "Bot 名称需为 1–30 个字符");
        if (name.contains("@") || name.contains(" ")) throw new HarnessException("INVALID", "Bot 名称不能包含空格或 @");
        Bot dup = store.findBotByName(name);
        if (dup != null && !dup.id().equals(selfId)) {
            throw new HarnessException("CONFLICT", "已存在同名 Bot：" + name);
        }
        return name;
    }

    private String validateWorkspaceId(String workspaceId) {
        if (workspaceId == null || workspaceId.isBlank()) return "";
        String cleaned = workspaceId.strip();
        boolean exists = sessions.workspaces().stream().anyMatch(ws -> ws.id().equals(cleaned));
        if (!exists) throw new HarnessException("NOT_FOUND", "项目工作区不存在");
        return cleaned;
    }

    private Playbook findPlaybookQuietly(String playbookId) {
        try {
            return store.playbook(playbookId);
        } catch (HarnessException missing) {
            return null;
        }
    }
}
