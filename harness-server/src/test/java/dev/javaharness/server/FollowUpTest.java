package dev.javaharness.server;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

import dev.javaharness.adapters.session.JdbcSessionStore;
import dev.javaharness.adapters.workspace.FileChangeService;
import dev.javaharness.adapters.workspace.LocalWorkspaceTools;
import dev.javaharness.core.DefaultAgentEngine;
import dev.javaharness.server.service.FollowUpService;
import dev.javaharness.server.service.FollowUpService.Add;
import dev.javaharness.server.service.FollowUpService.Change;
import dev.javaharness.spi.HarnessException;
import dev.javaharness.spi.memory.LongTermMemory;
import dev.javaharness.spi.model.TokenCounter;
import dev.javaharness.spi.run.Run;
import dev.javaharness.spi.run.RunConfiguration;
import dev.javaharness.spi.run.RunStatus;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

class FollowUpTest {
    private final CountDownLatch started = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private JdbcSessionStore store;
    private DefaultAgentEngine engine;
    private FollowUpService service;
    private FileChangeService files;
    private String session;
    private Run first;

    @TempDir
    Path directory;

    @BeforeEach
    void start() throws Exception {
        var ds = new DriverManagerDataSource("jdbc:h2:mem:" + key() + ";DB_CLOSE_DELAY=-1", "sa", "");
        Flyway.configure().dataSource(ds).load().migrate();
        var tx = new DataSourceTransactionManager(ds);
        var jdbc = new JdbcTemplate(ds);
        store = new JdbcSessionStore(jdbc, new TransactionTemplate(tx));
        files = new FileChangeService(jdbc, new TransactionTemplate(tx), store);
        TestModelProvider model = (request, cancel, emit) -> {
            started.countDown();
            if (!release.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("unreleased");
            emit.accept("收到 " + request.messages().getLast().content());
        };
        var config = new RunConfiguration(
                model.info(),
                Duration.ofSeconds(20),
                32000,
                1024,
                8,
                TokenCounter.approximate(),
                workspace -> new RunConfiguration.Resources(
                        model, new LocalWorkspaceTools(directory, Duration.ofSeconds(5)), () -> {}));
        engine = new DefaultAgentEngine(
                store, () -> config, LongTermMemory.disabled(), List.of(), run -> service.completed(run));
        service = new FollowUpService(jdbc, tx, store, engine, files);
        session = store.createSession("测试", directory.toRealPath().toString()).id();
        first = engine.submit(
                        session,
                        key(),
                        "检查项目",
                        "NORMAL",
                        dev.javaharness.spi.model.ModelSelection.DEFAULT,
                        null,
                        dev.javaharness.spi.run.RunInput.EMPTY.fromComposer())
                .run();
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
    }

    @AfterEach
    void close() {
        release.countDown();
        if (engine != null) engine.close();
    }

    private String key() {
        return UUID.randomUUID().toString();
    }

    private Add add(String mode, String prompt) {
        var item = new Add(key(), first.id(), prompt, mode);
        service.add(session, item);
        return item;
    }

    private void finish(String id) {
        await().atMost(Duration.ofSeconds(6))
                .until(() -> !store.run(id).status().active());
        assertThat(store.run(id).status()).as(store.run(id).detail()).isEqualTo(RunStatus.COMPLETED);
    }

    @Test
    void inFlightSteeringIsIncludedOnceInTheNextStepAndHistory() {
        var extra = add("STEER", "只检查 Java");
        assertThat(service.add(session, extra)).hasSize(1);
        assertThatThrownBy(() -> service.add(store.createSession("其他").id(), extra))
                .isInstanceOf(HarnessException.class);
        assertThatThrownBy(() -> add("STEER", "  ")).isInstanceOf(HarnessException.class);
        assertThatThrownBy(() -> add("QUEUE", "x".repeat(4001))).isInstanceOf(HarnessException.class);
        release.countDown();
        finish(first.id());
        assertThat(store.modelRequests(first.id())).hasSize(2);
        assertThat(store.conversation(first.id()).getFirst().content()).containsOnlyOnce("只检查 Java");
        assertThat(store.effectivePrompt(first)).containsOnlyOnce("只检查 Java");
        assertThat(service.list(session).getFirst().status()).isEqualTo("DELIVERED");
        assertThat(store.snapshot(session).runs()).hasSize(1);
        assertThatThrownBy(() -> add("STEER", "太晚了")).isInstanceOf(HarnessException.class);
    }

    @Test
    void queueIsOrderedEditableAndIdempotent() {
        var a = add("QUEUE", "A");
        var b = add("QUEUE", "B");
        var c = add("QUEUE", "C");
        service.change(session, c.requestId(), new Change("DELETE", 0L, null));
        service.change(session, b.requestId(), new Change("UP", 0L, null));
        assertThatThrownBy(() -> service.change(session, a.requestId(), new Change("EDIT", 0L, "旧内容")))
                .isInstanceOf(HarnessException.class);
        service.change(session, a.requestId(), new Change("EDIT", 1L, "已编辑"));
        release.countDown();
        await().atMost(Duration.ofSeconds(6))
                .until(() -> store.snapshot(session).runs().size() == 3);
        var runs = store.snapshot(session).runs();
        finish(runs.getLast().id());
        assertThat(runs).extracting(Run::prompt).containsExactly("检查项目", "B", "已编辑");
        assertThat(service.add(session, b)).isEmpty();
        assertThat(store.snapshot(session).runs()).hasSize(3);
    }

    @Test
    void cancellationPausesTheQueueUntilAnExplicitSend() {
        var item = add("QUEUE", "待发送");
        engine.cancel(first.id());
        await().until(() -> store.run(first.id()).status() == RunStatus.CANCELLED);
        var paused = service.list(session).getFirst();
        assertThat(paused.status()).isEqualTo("PAUSED");
        release.countDown();
        service.change(session, item.requestId(), new Change("SEND", paused.revision(), null));
        var last = store.snapshot(session).runs().getLast();
        finish(last.id());
        assertThat(last.requestId()).isEqualTo(item.requestId());
        assertThatThrownBy(() -> service.change(session, item.requestId(), new Change("SEND", paused.revision(), null)))
                .isInstanceOf(HarnessException.class);
    }

    @Test
    void verifyChecksDiskAndDeduplicatesClicks() throws Exception {
        var file = directory.resolve("App.java");
        Files.writeString(file, "old");
        var change = files.propose(first.id(), "edit", first.workspace(), "App.java", "replace", "old", "new");
        add("QUEUE", "测试刚修改的内容");
        release.countDown();
        finish(first.id());
        await().until(() -> service.list(session).getFirst().status().equals("PAUSED"));
        assertThatThrownBy(() -> service.verify(session, first.id())).isInstanceOf(HarnessException.class);
        files.apply(change.id());
        Files.writeString(file, "outside");
        assertThatThrownBy(() -> service.verify(session, first.id())).isInstanceOf(HarnessException.class);
        Files.writeString(file, "new");
        Run verify = service.verify(session, first.id());
        assertThat(verify.verificationOf()).isEqualTo(first.id());
        assertThat(service.verify(session, first.id()).id()).isEqualTo(verify.id());
        finish(verify.id());
        assertThat(store.snapshot(session).runs()).hasSize(2);
    }
}
