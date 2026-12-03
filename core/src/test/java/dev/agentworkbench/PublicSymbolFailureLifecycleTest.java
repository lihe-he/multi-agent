package dev.agentworkbench;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.publicsearch.QueryAuthorityResolver;
import dev.agentworkbench.publicsearch.QueryCondition;
import dev.agentworkbench.publicsearch.QuerySubject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static dev.agentworkbench.Json.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * 捕获、登记和持久队列使用真实实现；仅分析进程回执是隔离测试夹具，不代表真实引擎执行。
 */
class PublicSymbolFailureLifecycleTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    @TempDir static Path libraryDirectory;
    @TempDir Path temporary;

    @BeforeAll
    static void pinnedLibraries() throws Exception {
        libraryDirectory = libraryDirectory.toRealPath();
        try (var input = PublicSymbolFailureLifecycleTest.class.getResourceAsStream("/symbols/launcher-v2/symbols.input.json")) {
            assertNotNull(input);
            for (Map<String, Object> file : objects(JSON.readValue(input, new TypeReference<Map<String, Object>>() { }).get("files"))) {
                if ("LIB".equals(file.get("namespace"))) Files.writeString(libraryDirectory.resolve(str(file, "path")), str(file, "content"), StandardCharsets.UTF_8);
            }
        }
        assertEquals(95, SourceSnapshotCapture.TrustedLibraries.load(libraryDirectory).size());
    }

    private static Stream<Arguments> unknownReceipts() {
        return Stream.of(Arguments.of("STOP_UNKNOWN", false), Arguments.of("STOP_UNKNOWN", true),
            Arguments.of("PERSISTENCE_FAILED", false), Arguments.of("PERSISTENCE_FAILED", true));
    }

    @ParameterizedTest(name = "{0}, cancellation={1}")
    @MethodSource("unknownReceipts")
    void unknownProcessFactSurvivesConcurrentRevocationAndQueueCancellation(String mode, boolean cancellation) throws Exception {
        Path data = Files.createDirectories(temporary.resolve("data")).toRealPath();
        Path source = Files.createDirectories(temporary.resolve("project")).toRealPath();
        Files.writeString(source.resolve("value.ts"), "export const value = 1;\n", StandardCharsets.UTF_8);
        try (var store = new ExecutionStore(JSON, data.toString())) {
            store.put("executionNode", obj("id", "node", "version", 1, "enabled", true));
            store.put("repositoryBinding", obj("id", "binding", "version", 1, "enabled", true, "projectId", "project", "executionNodeId", "node", "path", source.toString()));
            store.put("project", obj("id", "project", "path", source.toString(), "repositoryBindingId", "binding", "enabled", true));
            QueryAuthorityResolver authorities = authorities(store); QuerySubject subject = authorities.resolveProjectUser("project");
            QueryCondition condition = new QueryCondition(QueryCondition.TYPESCRIPT_SYMBOL_V1, "value", Set.of(QueryCondition.SourceKind.PROJECT_FILES), 10);
            String query = id();
            assertTrue(store.beginRetrievalQuery(query, "isolated-unknown-" + query, subject, condition, Map.of(),
                RetrievalLedger.digest(subject.sourcePath() + "\n" + subject.captureScope().digest()), "ASYNC_QUERY_ENQUEUED").created());
            var supervisor = mock(LanguageAnalysisSupervisor.class); var run = mock(LanguageAnalysisSupervisor.Run.class);
            var receipt = new CompletableFuture<LanguageAnalysisSupervisor.Result>();
            CountDownLatch submitted = new CountDownLatch(1), finished = new CountDownLatch(1);
            var submittedInput = new AtomicReference<LanguageAnalysisSupervisor.CapturedRequest>();
            var returned = new AtomicReference<Map<String, Object>>(); var failure = new AtomicReference<Throwable>();
            when(run.result()).thenReturn(receipt);
            when(supervisor.submitQuery(any(), any(), any(), any())).thenAnswer(invocation -> {
                LanguageAnalysisSupervisor.QueryAuthorization owner = invocation.getArgument(0);
                LanguageAnalysisSupervisor.CapturedRequest request = invocation.getArgument(1);
                assertEquals(query, owner.queryId()); assertDoesNotThrow(owner::requireCurrent);
                assertNotNull(store.find("publicSymbolAnalysis", query));
                assertDoesNotThrow(() -> new TypeScriptAnalysisProtocolV2(JSON).validateInput(request));
                Map<String, Object> wire = JSON.readValue(request.input(), new TypeReference<>() { });
                assertEquals(obj("operation", "symbols", "name", "value", "limit", 10), wire.get("query"));
                assertEquals(95, objects(wire.get("files")).stream().filter(file -> "LIB".equals(file.get("namespace"))).count());
                submittedInput.set(request); submitted.countDown(); return run;
            });
            var configuration = new TypeScriptAnalysisLauncher.Configuration(data.resolve("unused-fixture-node.exe"), "a".repeat(64),
                data.resolve("unused-fixture-worker.cjs"), TypeScriptAnalysisLauncher.WORKER_SHA256,
                data.resolve("unused-fixture-typescript.js"), TypeScriptAnalysisLauncher.COMPILER_SHA256,
                libraryDirectory, TypeScriptAnalysisLauncher.LIBRARY_MANIFEST_SHA256);
            var symbols = new PublicSymbolQueries(store, authorities, supervisor, configuration);
            try (var queue = new RetrievalQueryQueue(store, new RetrievalQueryQueue.Handler() {
                @Override public RetrievalQueryQueue.ClaimResult claim(Map<String, Object> queued) {
                    authorities.requireCurrent(subject);
                    return authorities.withCurrentFacts(subject, () -> store.claimRetrievalQuery(query, num(queued, "revision", -1), subject.authorityDigest())
                        ? RetrievalQueryQueue.ClaimResult.CLAIMED : RetrievalQueryQueue.ClaimResult.LOST_RACE);
                }

                @Override public void execute(Map<String, Object> claimed, java.util.function.BooleanSupplier cancelled) {
                    try { returned.set(symbols.execute(subject, query, condition, num(claimed, "revision", -1), cancelled)); }
                    catch (RuntimeException | Error exception) { failure.set(exception); throw exception; }
                    finally { finished.countDown(); }
                }
            })) {
                try {
                    queue.dispatchPending(); assertTrue(submitted.await(20, TimeUnit.SECONDS), "real capture and registry did not submit the isolated receipt fixture");
                    assertEquals("CAPTURING", store.retrievalQuery(query).get("status"));
                    if (cancellation) assertTrue(store.requestRetrievalCancellation(query, 1, subject.authorityDigest()));
                    var node = store.get("executionNode", "node"); node.put("enabled", false); store.put("executionNode", node);
                    assertThrows(ApiException.class, () -> authorities.requireCurrent(subject));
                    Map<String, Object> wire = JSON.readValue(submittedInput.get().input(), new TypeReference<>() { });
                    receipt.complete(new LanguageAnalysisSupervisor.Result("FAILED", "STOP_UNKNOWN".equals(mode) ? "STOP_UNKNOWN" : "STOP_CONFIRMED_OBSERVED", Map.of(),
                        obj("fixture", "ISOLATED_PROCESS_RECEIPT", "ownerKind", "PUBLIC_SYMBOL_QUERY", "queryId", query,
                            "analysisViewId", wire.get("analysisViewId"), "persistenceFailed", "PERSISTENCE_FAILED".equals(mode))));
                    assertTrue(finished.await(5, TimeUnit.SECONDS));
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    while (queue.activeCount() != 0 && System.nanoTime() < deadline) Thread.sleep(10);
                    assertEquals(0, queue.activeCount()); assertNull(failure.get()); assertNotNull(returned.get());
                    var current = store.retrievalQuery(query); var result = map(current, "result");
                    assertEquals("UNKNOWN", current.get("status")); assertEquals("UNKNOWN", returned.get().get("status"));
                    assertEquals("SYMBOL_PROCESS_OUTCOME_UNKNOWN", result.get("errorCode")); assertEquals("UNKNOWN", result.get("queryStatus"));
                    assertEquals("NONE", result.get("semanticLevel")); assertEquals("NOT_EVALUATED", result.get("emptyMeaning"));
                    assertFalse(bool(map(current, "coverage"), "scanComplete", true)); assertEquals(0, num(map(current, "coverage"), "candidateCount", -1));
                    assertTrue(objects(store.retrievalCandidatePage(query, 0, 100).get("candidates")).isEmpty());
                    assertEquals("UNKNOWN", store.retrievalQueryEvents(query).getLast().get("toStatus"));
                    assertThrows(ApiException.class, () -> symbols.requireReadable(subject, current));
                    for (String kind : List.of("task", "agentRun", "modelRequest", "operation", "processSession")) assertTrue(store.list(kind).isEmpty(), kind);
                    assertNotNull(store.find("publicSymbolAnalysis", query));
                    verify(supervisor, times(1)).submitQuery(any(), any(), any(), any());
                } finally {
                    receipt.complete(new LanguageAnalysisSupervisor.Result("CANCELLED", "STOP_UNKNOWN", Map.of(), Map.of()));
                    assertTrue(finished.await(5, TimeUnit.SECONDS));
                }
            }
        }
    }

    private static QueryAuthorityResolver authorities(ExecutionStore store) {
        return new QueryAuthorityResolver(new QueryAuthorityResolver.Facts() {
            @Override public Map<String, Object> project(String value) { return store.get("project", value); }
            @Override public Map<String, Object> task(String value) { return store.get("task", value); }
            @Override public Map<String, Object> binding(String value) { return store.get("repositoryBinding", value); }
            @Override public Map<String, Object> node(String value) { return store.get("executionNode", value); }
            @Override public Object monitor() { return store; }
        }, value -> {
            assertFalse(Thread.holdsLock(store));
            try { return Path.of(value).toRealPath().toString(); }
            catch (IOException failure) { throw new UncheckedIOException(failure); }
        });
    }
}
