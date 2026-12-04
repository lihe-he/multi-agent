package dev.agentworkbench;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.publicsearch.QueryAuthorities;
import dev.agentworkbench.publicsearch.QueryAuthorityResolver;
import dev.agentworkbench.publicsearch.QueryCondition;
import dev.agentworkbench.publicsearch.QuerySubject;
import dev.agentworkbench.publicsearch.TaskQueryPolicy;
import dev.agentworkbench.publicsearch.TextSnapshotCapture;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static dev.agentworkbench.Json.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 显式选择的 TASK 公共查询往返；实际 READY clone、解析器和固定引擎参与，完成约定确认仅为测试夹具事实。
 */
class PublicSymbolTaskRoundtrip {
    private static final ObjectMapper JSON = new ObjectMapper();
    @TempDir Path directory;

    @BeforeEach
    void canonicalTemporaryRoot() throws Exception { directory = directory.toRealPath(); }

    @Test
    void realTaskEngineBindsReadyWorkspaceScopeOwnershipPagesReplayAndRevocation() throws Exception {
        try (var fixture = new Fixture("ready-task-engine")) {
            boolean passed = false;
            try {
                String first = fixture.prepareTask(), second = fixture.prepareTask();
                QuerySubject subject = fixture.authorities.resolveTaskUser(first);
                assertTrue(subject.permits("src/main.ts")); assertTrue(subject.permits("src/second.ts"));
                assertFalse(subject.permits("outside.ts")); assertFalse(subject.permits("private/secret.ts"));
                assertEquals("TASK_USER", map(map(fixture.store.get("task", first), "execution"), "queryPermissions").get("actorKind"));
                Path workspace = Path.of(subject.sourcePath());
                Files.writeString(workspace.resolve("src/main.ts"), "// 任务😀\r\nexport const 名称Needle = 11;\r\nexport function NeedleTaskOnly() { return 名称Needle; }\r\n", StandardCharsets.UTF_8);
                var request = request("task-real-same-request", "Needle", 10);
                var response = fixture.queries.createTask(QuerySubject.localOwner(), first, request);
                var query = map(response, "query"); String queryId = str(query, "id");
                assertEquals("PARTIAL", query.get("status")); assertEquals(first, query.get("taskId"));
                assertEquals("TASK_USER", map(query, "subject").get("kind")); assertFalse(map(query, "subject").containsKey("sourcePath"));
                assertEquals("CONFIRMED_BINDING", map(query, "result").get("semanticLevel"));
                assertEquals("typescript", map(map(query, "result"), "engine").get("name"));
                assertEquals("5.7.2", map(map(query, "result"), "engine").get("version"));
                assertEquals(3, objects(map(response, "page").get("candidates")).size());
                assertTrue(objects(map(response, "page").get("candidates")).stream().allMatch(candidate -> "TASK_WORKSPACE".equals(map(candidate, "attribution").get("sourceKind"))));
                assertTrue(objects(map(response, "page").get("candidates")).stream().anyMatch(candidate -> "NeedleTaskOnly".equals(map(candidate, "attribution").get("symbolName"))));
                assertFalse(objects(map(response, "page").get("candidates")).stream().anyMatch(candidate -> "NeedleRepositoryOnly".equals(map(candidate, "attribution").get("symbolName"))));
                fixture.assertActualInput(queryId, first, Set.of("src/main.ts", "src/second.ts"), "Needle", 10);
                var firstPage = map(fixture.queries.candidatesTask(QuerySubject.localOwner(), first, queryId, 0, 1), "page");
                assertEquals(1, objects(firstPage.get("candidates")).size()); assertTrue(bool(firstPage, "hasMore", false));
                var rest = map(fixture.queries.candidatesTask(QuerySubject.localOwner(), first, queryId, ((Number) firstPage.get("cursor")).longValue(), 10), "page");
                assertEquals(2, objects(rest.get("candidates")).size()); assertFalse(bool(rest, "hasMore", true));
                List<Object> paged = new ArrayList<>(); objects(firstPage.get("candidates")).forEach(candidate -> paged.add(candidate.get("id")));
                objects(rest.get("candidates")).forEach(candidate -> paged.add(candidate.get("id")));
                assertEquals(objects(map(response, "page").get("candidates")).stream().map(candidate -> candidate.get("id")).toList(), paged);
                int launches = fixture.starts.get();
                assertEquals(queryId, map(fixture.queries.getTask(QuerySubject.localOwner(), first, queryId), "query").get("id"));
                assertEquals(queryId, map(fixture.queries.createTask(QuerySubject.localOwner(), first, request), "query").get("id"));
                assertEquals(launches, fixture.starts.get());
                var declaration = objects(map(response, "page").get("candidates")).stream()
                    .filter(candidate -> "名称Needle".equals(map(candidate, "attribution").get("symbolName"))).findFirst().orElseThrow();
                var followupBody = obj("requestId", "task-real-references", "operation", "references", "candidateId", declaration.get("id"), "includeDeclaration", false, "limit", 100);
                var references = fixture.queries.followupTask(QuerySubject.localOwner(), first, queryId, followupBody, false);
                String referenceId = str(map(references, "query"), "id");
                assertEquals("PARTIAL", map(references, "query").get("status"));
                assertEquals(map(query, "result").get("analysisViewId"), map(map(references, "query"), "result").get("analysisViewId"));
                assertEquals(map(query, "result").get("captureSnapshotId"), map(map(references, "query"), "result").get("captureSnapshotId"));
                var reference = objects(map(references, "page").get("candidates")).getFirst();
                assertEquals("TASK_WORKSPACE", map(reference, "attribution").get("sourceKind"));
                assertEquals("REFERENCE", map(reference, "location").get("entryRole"));
                var definitionBody = obj("requestId", "task-real-definition", "operation", "definition", "candidateId", reference.get("id"), "limit", 100);
                var definition = fixture.queries.followupTask(QuerySubject.localOwner(), first, referenceId, definitionBody, true);
                String definitionId = str(map(definition, "query"), "id");
                await(() -> Set.of("PARTIAL", "COMPLETED", "FAILED", "INTERRUPTED", "UNKNOWN").contains(str(fixture.store.retrievalQuery(definitionId), "status")), 20_000);
                var finalDefinition = fixture.queries.getTask(QuerySubject.localOwner(), first, definitionId);
                assertEquals("PARTIAL", map(finalDefinition, "query").get("status"));
                assertEquals(map(query, "result").get("analysisViewId"), map(map(finalDefinition, "query"), "result").get("analysisViewId"));
                assertEquals(1, objects(map(finalDefinition, "page").get("candidates")).size());
                assertEquals(404, assertThrows(ApiException.class, () -> fixture.queries.followupTask(QuerySubject.localOwner(), second, queryId, followupBody, false)).status());
                assertEquals(403, assertThrows(ApiException.class, () -> fixture.queries.followupTask(QuerySubject.projectGrant(str(fixture.project, "id"), "isolated-grant"), first, queryId, followupBody, false)).status());
                launches = fixture.starts.get();
                assertEquals(referenceId, map(fixture.queries.followupTask(QuerySubject.localOwner(), first, queryId, followupBody, false), "query").get("id"));
                assertEquals(launches, fixture.starts.get());
                assertEquals(404, assertThrows(ApiException.class, () -> fixture.queries.getTask(QuerySubject.localOwner(), second, queryId)).status());
                assertEquals(404, assertThrows(ApiException.class, () -> fixture.queries.candidatesTask(QuerySubject.localOwner(), second, queryId, 0, 10)).status());
                assertEquals(404, assertThrows(ApiException.class, () -> fixture.queries.get(QuerySubject.localOwner(), str(fixture.project, "id"), queryId)).status());
                assertEquals(403, assertThrows(ApiException.class, () -> fixture.queries.getTask(QuerySubject.projectGrant(str(fixture.project, "id"), "isolated-grant"), first, queryId)).status());
                var secondResponse = fixture.queries.createTask(QuerySubject.localOwner(), second, request);
                String secondQuery = str(map(secondResponse, "query"), "id"); assertNotEquals(queryId, secondQuery);
                assertEquals(second, map(secondResponse, "query").get("taskId"));
                assertTrue(objects(map(secondResponse, "page").get("candidates")).stream().anyMatch(candidate -> "NeedleRepositoryOnly".equals(map(candidate, "attribution").get("symbolName"))));
                fixture.assertActualInput(secondQuery, second, Set.of("src/main.ts", "src/second.ts"), "Needle", 10);
                var empty = fixture.queries.createTask(QuerySubject.localOwner(), first, request("task-real-outside-scope", "NeedleOutside", 10));
                assertEquals("PARTIAL", map(empty, "query").get("status")); assertTrue(objects(map(empty, "page").get("candidates")).isEmpty());
                assertNotEquals("NOT_EVALUATED", map(map(empty, "query"), "result").get("emptyMeaning"));
                launches = fixture.starts.get(); fixture.reopen();
                assertEquals(referenceId, map(fixture.queries.getTask(QuerySubject.localOwner(), first, referenceId), "query").get("id"));
                assertEquals(definitionId, map(fixture.queries.getTask(QuerySubject.localOwner(), first, definitionId), "query").get("id"));
                assertEquals(queryId, map(fixture.queries.getTask(QuerySubject.localOwner(), first, queryId), "query").get("id"));
                assertEquals(3, objects(map(fixture.queries.candidatesTask(QuerySubject.localOwner(), first, queryId, 0, 10), "page").get("candidates")).size());
                assertEquals(queryId, map(fixture.queries.createTask(QuerySubject.localOwner(), first, request), "query").get("id"));
                assertEquals(launches, fixture.starts.get(), "history and replay must not launch the native engine after reopen");
                fixture.store.editTask(first, task -> map(task, "contract").put("scope", List.of("**")), null, "");
                assertEquals(409, assertThrows(ApiException.class, () -> fixture.authorities.resolveTaskUser(first)).status());
                assertEquals(409, assertThrows(ApiException.class, () -> fixture.queries.getTask(QuerySubject.localOwner(), first, queryId)).status());
                assertEquals(409, assertThrows(ApiException.class, () -> fixture.queries.candidatesTask(QuerySubject.localOwner(), first, queryId, 0, 10)).status());
                assertEquals(409, assertThrows(ApiException.class, () -> fixture.queries.createTask(QuerySubject.localOwner(), first, request)).status());
                assertEquals(409, assertThrows(ApiException.class, () -> fixture.queries.getTask(QuerySubject.localOwner(), first, referenceId)).status());
                Path receipt = Path.of(str(fixture.store.get("task", second), "workspace")).getParent().resolve("preparation.json");
                Files.writeString(receipt, "{\"state\":\"REJECTED\"}", StandardCharsets.UTF_8);
                assertEquals(409, assertThrows(ApiException.class, () -> fixture.queries.getTask(QuerySubject.localOwner(), second, secondQuery)).status());
                assertEquals(409, assertThrows(ApiException.class, () -> fixture.queries.createTask(QuerySubject.localOwner(), second, request)).status());
                assertEquals(launches, fixture.starts.get()); fixture.assertNoModelOrRoot();
                passed = true;
            } finally { fixture.evidence(passed); }
        }
    }

    @Test
    void delayedRealNativeLaunchReceiptKeepsTaskUnknownAndBlocksFurtherAnalysisAcrossReopen() throws Exception {
        try (var fixture = new Fixture("unknown-native-launch-receipt")) {
            boolean passed = false; var callers = Executors.newSingleThreadExecutor();
            try {
                String task = fixture.prepareTask(); fixture.delayNextLaunch.set(true);
                var request = request("task-real-launch-unknown", "Needle", 10);
                var running = callers.submit(() -> fixture.queries.createTask(QuerySubject.localOwner(), task, request));
                assertTrue(fixture.launchObserved.await(20, TimeUnit.SECONDS), "the actual pinned process was not launched");
                var response = running.get(45, TimeUnit.SECONDS); var query = map(response, "query"); String queryId = str(query, "id");
                assertEquals("UNKNOWN", query.get("status")); assertTrue(objects(map(response, "page").get("candidates")).isEmpty());
                var process = map(map(query, "result"), "supervisor");
                assertEquals("STOP_UNKNOWN", process.get("cleanup")); assertEquals(true, map(process, "receipt").get("launchPending"));
                assertEquals("NOT_EVALUATED", map(query, "result").get("emptyMeaning"));
                assertTrue(fixture.supervisor.hasUnsettledTask(task)); assertTrue(fixture.supervisor.hasUnsettledQuery(queryId));
                assertEquals(queryId, map(fixture.queries.createTask(QuerySubject.localOwner(), task, request), "query").get("id"));
                assertEquals(1, fixture.starts.get());
                var blocked = fixture.queries.createTask(QuerySubject.localOwner(), task, request("task-real-block-active", "Needle", 10));
                assertEquals("FAILED", map(blocked, "query").get("status")); assertTrue(objects(map(blocked, "page").get("candidates")).isEmpty());
                assertEquals(1, fixture.starts.get(), "an unsettled original task must not start another native analysis");
                fixture.releaseLaunch.countDown(); await(() -> fixture.resources.snapshot().getOrDefault("process", 0) == 0, 10_000);
                assertTrue(fixture.children.stream().noneMatch(Process::isAlive));
                assertTrue(fixture.store.list("processSession").stream().anyMatch(session -> "UNKNOWN".equals(session.get("state"))));
                fixture.reopen(); assertTrue(fixture.supervisor.hasUnsettledTask(task)); assertTrue(fixture.supervisor.hasUnsettledQuery(queryId));
                assertEquals("UNKNOWN", map(fixture.queries.getTask(QuerySubject.localOwner(), task, queryId), "query").get("status"));
                assertEquals(queryId, map(fixture.queries.createTask(QuerySubject.localOwner(), task, request), "query").get("id"));
                var blockedAfterReopen = fixture.queries.createTask(QuerySubject.localOwner(), task, request("task-real-block-reopened", "Needle", 10));
                assertEquals("FAILED", map(blockedAfterReopen, "query").get("status")); assertEquals(1, fixture.starts.get());
                fixture.assertNoModelOrRoot(); passed = true;
            } finally {
                fixture.releaseLaunch.countDown(); callers.shutdownNow(); assertTrue(callers.awaitTermination(10, TimeUnit.SECONDS));
                fixture.evidence(passed);
            }
        }
    }

    private final class Fixture implements AutoCloseable {
        final String scenario;
        final Path source;
        final Path data;
        final Path evidenceDirectory;
        final TypeScriptAnalysisLauncher.Configuration configuration;
        final AtomicInteger starts = new AtomicInteger();
        final AtomicBoolean delayNextLaunch = new AtomicBoolean();
        final CountDownLatch launchObserved = new CountDownLatch(1), releaseLaunch = new CountDownLatch(1);
        final List<Process> children = new CopyOnWriteArrayList<>();
        final List<Map<String, Object>> launches = new CopyOnWriteArrayList<>();
        final Map<String, Object> project;
        final Map<String, Object> route;
        ExecutionStore store;
        WorkspaceRuntime runtime;
        WorkbenchCatalog catalog;
        ResourceManager resources;
        LanguageAnalysisSupervisor supervisor;
        QueryAuthorityResolver authorities;
        PublicQueryService queries;

        Fixture(String scenario) throws Exception {
            this.scenario = scenario;
            evidenceDirectory = Files.createDirectories(explicitPath("workbench.public.symbol.task.evidence").resolve(scenario + "-" + id())).toRealPath();
            source = Files.createDirectories(directory.resolve("source")).toRealPath(); data = Files.createDirectories(directory.resolve("data")).toRealPath();
            Files.createDirectories(source.resolve("src")); Files.createDirectories(source.resolve("private"));
            Files.writeString(source.resolve("src/main.ts"), "export const NeedleRepositoryOnly = 1;\nexport class NeedleSecond {}\n", StandardCharsets.UTF_8);
            Files.writeString(source.resolve("src/second.ts"), "export function NeedleThird() { return 3; }\n", StandardCharsets.UTF_8);
            Files.writeString(source.resolve("outside.ts"), "export const NeedleOutside = 9;\n", StandardCharsets.UTF_8);
            Files.writeString(source.resolve("private/secret.ts"), "export const NeedlePrivate = 9;\n", StandardCharsets.UTF_8);
            git(source, "init", "--initial-branch=main"); git(source, "config", "user.name", "TASK symbol fixture");
            git(source, "config", "user.email", "task-symbol-fixture@localhost"); git(source, "add", "."); git(source, "commit", "-m", "TASK public symbol fixture");
            Path node = explicitPath("workbench.source.test.node"), compiler = explicitPath("workbench.source.test.compiler"), worker = explicitPath("workbench.public.symbol.task.worker");
            assertEquals(TypeScriptAnalysisLauncher.COMPILER_SHA256, sha(Files.readAllBytes(compiler)));
            assertEquals(TypeScriptAnalysisLauncher.WORKER_SHA256, sha(Files.readAllBytes(worker)));
            configuration = new TypeScriptAnalysisLauncher.Configuration(node, sha(Files.readAllBytes(node)), worker, TypeScriptAnalysisLauncher.WORKER_SHA256,
                compiler, TypeScriptAnalysisLauncher.COMPILER_SHA256, compiler.getParent(), TypeScriptAnalysisLauncher.LIBRARY_MANIFEST_SHA256);
            assertEquals(95, SourceSnapshotCapture.TrustedLibraries.load(configuration.libraryDirectory()).size());
            open(); catalog.defaults(); project = catalog.importProject(obj("path", source.toString(), "name", "TASK symbol fixture"));
            route = catalog.saveRoute(obj("name", "unused fixture route", "engine", "API", "model", "unused-fixture", "provider", "fixture", "baseUrl", "http://127.0.0.1:18901/v1", "enabled", true));
        }

        void open() throws Exception {
            store = new ExecutionStore(JSON, data.toString()); runtime = new WorkspaceRuntime(JSON, data.toString());
            catalog = new WorkbenchCatalog(store, runtime, new PlanValidator()); resources = new ResourceManager();
            authorities = QueryAuthorities.host(store, runtime);
            supervisor = new LanguageAnalysisSupervisor(store, new ExecutionNodes(store, runtime), new ManagedProcessLedger(store), resources, JSON, builder -> {
                assertEquals(configuration.node().toString(), builder.command().getFirst()); assertTrue(builder.command().contains(configuration.worker().toString()));
                int ordinal = starts.incrementAndGet(); Path trace = Files.createDirectories(evidenceDirectory.resolve("native-" + ordinal));
                Process nativeChild = builder.start(); children.add(nativeChild);
                launches.add(obj("ordinal", ordinal, "pid", nativeChild.pid(), "birth", nativeChild.info().startInstant().map(Instant::toString).orElse(""),
                    "command", builder.command(), "traceDirectory", trace.toString(), "delayedLaunchReceipt", delayNextLaunch.get()));
                Process observed = new ActualProcess(nativeChild, trace);
                if (delayNextLaunch.compareAndSet(true, false)) {
                    launchObserved.countDown();
                    if (!releaseLaunch.await(60, TimeUnit.SECONDS)) { nativeChild.destroyForcibly(); throw new IOException("isolated launch receipt release expired"); }
                }
                return observed;
            });
            queries = new PublicQueryService(store, authorities, new TextSnapshotCapture(), null, supervisor, configuration);
        }

        String prepareTask() throws Exception {
            Map<String, Object> task = catalog.createTask(obj("projectId", project.get("id"), "routeId", route.get("id"), "title", "TASK public symbols " + id(),
                "goal", "verify scoped TASK public symbol view " + id(), "mode", "LEAD", "budget", obj("maxCalls", 2, "reserveCalls", 1),
                "queryPermissions", obj("actorKind", "ROOT_STAGE", "readScopeLayers", List.of(List.of("**"))),
                "contract", obj("scope", List.of("src/**"), "acceptance", List.of("TASK source remains scoped"), "commands", List.of("git diff --exit-code"))));
            String taskId = str(task, "id"); var prepared = runtime.prepare(source.toString(), taskId, false);
            store.editTask(taskId, current -> { current.putAll(prepared); map(current, "contract").put("confirmed", true); current.put("state", "PAUSED"); }, null, "");
            Path receipt = Path.of(str(prepared, "workspace")).getParent().resolve("preparation.json");
            assertEquals("READY", object(Files.readAllBytes(receipt)).get("state"));
            assertEquals(List.of(List.of("src/**")), map(map(store.get("task", taskId), "execution"), "queryPermissions").get("readScopeLayers"));
            assertEquals(List.of(List.of("src/**")), map(map(store.get("task", taskId), "execution"), "queryPermissions").get("searchScopeLayers"));
            assertEquals(TaskQueryPolicy.POLICY_VERSION, map(map(store.get("task", taskId), "execution"), "queryPermissions").get("policyVersion"));
            assertEquals(QuerySubject.Kind.TASK_USER, authorities.resolveTaskUser(taskId).kind()); return taskId;
        }

        void assertActualInput(String queryId, String taskId, Set<String> permitted, String name, int limit) throws Exception {
            Map<String, Object> proof = store.find("publicSymbolAnalysis", queryId); assertNotNull(proof);
            Map<String, Object> session = store.list("processSession").stream().filter(value -> queryId.equals(map(value, "analysisIdentity").get("queryId"))).findFirst().orElseThrow();
            assertEquals("CLOSED", session.get("state")); assertEquals(taskId, session.get("taskId"));
            assertEquals("PUBLIC_SYMBOL_QUERY", map(session, "analysisIdentity").get("ownerKind"));
            assertEquals(proof.get("analysisViewId"), map(session, "analysisIdentity").get("analysisViewId"));
            Map<String, Object> launch = launches.stream().filter(value -> ((Number) value.get("pid")).longValue() == ((Number) session.get("pid")).longValue()).findFirst().orElseThrow();
            Path trace = Path.of(str(launch, "traceDirectory")); byte[] bytes = Files.readAllBytes(trace.resolve("stdin.json")); var wire = object(bytes);
            assertEquals(sha(bytes), map(session, "analysisIdentity").get("inputSha256"));
            assertEquals(bytes.length, num(map(session, "analysisOutcome"), "inputBytesWritten", -1));
            assertEquals(obj("operation", "symbols", "name", name, "limit", limit), wire.get("query"));
            assertEquals(95, objects(wire.get("files")).stream().filter(value -> "LIB".equals(value.get("namespace"))).count());
            assertEquals(permitted, objects(wire.get("files")).stream().filter(value -> "PROJECT".equals(value.get("namespace"))).map(value -> str(value, "path")).collect(java.util.stream.Collectors.toSet()));
            assertFalse(RetrievalLedger.json(wire).contains("NeedleOutside")); assertFalse(RetrievalLedger.json(wire).contains("NeedlePrivate"));
            var request = new LanguageAnalysisSupervisor.CapturedRequest(str(wire, "requestId"), str(wire, "snapshotId"), str(wire, "generationId"), bytes);
            new TypeScriptAnalysisProtocolV2(JSON).validateInput(request);
            Map<String, Object> output = new TypeScriptAnalysisLauncher(JSON, configuration).validate(Files.readAllBytes(trace.resolve("stdout.json")), 0, request);
            assertEquals("PARTIAL", output.get("status")); assertEquals("CONFIRMED_BINDING", output.get("semanticLevel"));
            assertEquals(proof.get("analysisViewId"), output.get("analysisViewId"));
            assertTrue(ProcessHandle.of(((Number) session.get("pid")).longValue()).map(process -> !process.isAlive()
                || !str(session, "processStartedAt").equals(process.info().startInstant().map(Instant::toString).orElse(""))).orElse(true));
        }

        void assertNoModelOrRoot() throws Exception {
            for (String kind : List.of("modelRequest", "agentRun", "operation", "taskExecution", "dispatchAction", "worker")) assertTrue(store.list(kind).isEmpty(), kind);
            for (var task : store.list("task")) {
                assertEquals(0, num(map(task, "budget"), "usedCalls", -1)); assertEquals(0, num(map(task, "budget"), "usedDevelopmentCalls", -1));
                assertEquals(0, num(map(task, "budget"), "usedReservedCalls", -1));
            }
            for (var session : store.list("processSession")) for (String field : List.of("operationId", "taskExecutionId", "dispatchActionId", "workspaceWriteLeaseId", "workerId")) assertFalse(session.containsKey(field), field);
            try (var connection = java.sql.DriverManager.getConnection("jdbc:sqlite:" + data.resolve("workbench.sqlite")); var statement = connection.createStatement()) {
                for (String table : List.of("source_authorities", "source_captures", "source_snapshots", "source_analysis_views")) {
                    try (var rows = statement.executeQuery("SELECT COUNT(*) FROM " + table)) { assertTrue(rows.next()); assertEquals(0, rows.getInt(1), table); }
                }
            }
            assertEquals(0, resources.activeModels());
        }

        void reopen() throws Exception {
            queries.close(); supervisor.close(); await(() -> resources.snapshot().getOrDefault("process", 0) == 0, 10_000); store.close(); open();
        }

        void evidence(boolean passed) throws Exception {
            var queryFacts = new ArrayList<Map<String, Object>>();
            try (var connection = java.sql.DriverManager.getConnection("jdbc:sqlite:" + data.resolve("workbench.sqlite"));
                 var statement = connection.createStatement(); var rows = statement.executeQuery("SELECT query_id FROM retrieval_queries ORDER BY created_at,query_id")) {
                while (rows.next()) queryFacts.add(store.retrievalQuery(rows.getString(1)));
            }
            JSON.writerWithDefaultPrettyPrinter().writeValue(evidenceDirectory.resolve("receipt.json").toFile(), obj("schemaVersion", 1, "scenario", scenario,
                "status", passed ? "PASSED" : "FAILED", "recordedAt", now(), "approvalScope", "EXPLICIT_TEST_FIXTURE_CONTRACT_CONFIRMATION_NOT_PRODUCTION_APPROVAL",
                "runtime", obj("node", configuration.node().toString(), "nodeSha256", configuration.nodeSha256(), "worker", configuration.worker().toString(),
                    "workerSha256", configuration.workerSha256(), "compiler", configuration.compiler().toString(), "compilerSha256", configuration.compilerSha256(),
                    "libraryDirectory", configuration.libraryDirectory().toString(), "libraryManifestSha256", configuration.libraryManifestSha256(), "libraryCount", 95),
                "nativeLaunches", launches, "queries", queryFacts, "registrations", store.list("publicSymbolAnalysis"), "sessions", store.list("processSession"),
                "tasks", store.list("task"), "modelRequestCount", store.list("modelRequest").size(), "agentRunCount", store.list("agentRun").size(),
                "operationCount", store.list("operation").size(), "resources", resources.snapshot(), "unknownScope", "CONTROLLED_DELAYED_LAUNCH_RECEIPT_OF_ACTUAL_PINNED_PROCESS"));
        }

        @Override public void close() throws Exception {
            releaseLaunch.countDown(); queries.close(); supervisor.close();
            await(() -> resources.snapshot().getOrDefault("process", 0) == 0, 10_000); store.close();
            for (Process process : children) if (process.isAlive()) { process.destroyForcibly(); process.waitFor(5, TimeUnit.SECONDS); }
        }
    }

    /**
     * 原生子进程的透明管道记录；进程身份、退出、等待和终止全部委托实际 Process。
     */
    private static final class ActualProcess extends Process {
        private final Process nativeProcess;
        private final OutputStream input;
        private final InputStream output;

        ActualProcess(Process nativeProcess, Path trace) throws IOException {
            this.nativeProcess = nativeProcess;
            OutputStream original = nativeProcess.getOutputStream(), recorded = Files.newOutputStream(trace.resolve("stdin.json"));
            input = new OutputStream() {
                @Override public void write(int value) throws IOException { original.write(value); recorded.write(value); }
                @Override public void write(byte[] bytes, int offset, int length) throws IOException { original.write(bytes, offset, length); recorded.write(bytes, offset, length); }
                @Override public void flush() throws IOException { original.flush(); recorded.flush(); }
                @Override public void close() throws IOException { try { original.close(); } finally { recorded.close(); } }
            };
            OutputStream captured = Files.newOutputStream(trace.resolve("stdout.json"));
            output = new FilterInputStream(nativeProcess.getInputStream()) {
                @Override public int read() throws IOException { int value = in.read(); if (value >= 0) captured.write(value); else captured.flush(); return value; }
                @Override public int read(byte[] bytes, int offset, int length) throws IOException {
                    int count = in.read(bytes, offset, length); if (count > 0) captured.write(bytes, offset, count); else if (count < 0) captured.flush(); return count;
                }
                @Override public void close() throws IOException { try { super.close(); } finally { captured.close(); } }
            };
        }

        @Override public OutputStream getOutputStream() { return input; }
        @Override public InputStream getInputStream() { return output; }
        @Override public InputStream getErrorStream() { return nativeProcess.getErrorStream(); }
        @Override public int waitFor() throws InterruptedException { return nativeProcess.waitFor(); }
        @Override public boolean waitFor(long timeout, TimeUnit unit) throws InterruptedException { return nativeProcess.waitFor(timeout, unit); }
        @Override public int exitValue() { return nativeProcess.exitValue(); }
        @Override public void destroy() { nativeProcess.destroy(); }
        @Override public Process destroyForcibly() { nativeProcess.destroyForcibly(); return this; }
        @Override public boolean isAlive() { return nativeProcess.isAlive(); }
        @Override public long pid() { return nativeProcess.pid(); }
        @Override public ProcessHandle toHandle() { return nativeProcess.toHandle(); }
        @Override public CompletableFuture<Process> onExit() { return nativeProcess.onExit().thenApply(ignored -> this); }
        @Override public boolean supportsNormalTermination() { return nativeProcess.supportsNormalTermination(); }
    }

    private static Map<String, Object> request(String requestId, String name, int limit) {
        return obj("requestId", requestId, "condition", obj("kind", QueryCondition.TYPESCRIPT_SYMBOL_V1, "query", name, "sourceKinds", List.of("TASK_WORKSPACE"), "limit", limit));
    }

    private static Map<String, Object> object(byte[] bytes) throws IOException { return JSON.readValue(bytes, new TypeReference<>() { }); }

    private static Path explicitPath(String property) throws Exception {
        String value = System.getProperty(property); assertNotNull(value, "Required explicit path: " + property); assertFalse(value.isBlank(), property);
        Path path = Path.of(value); assertTrue(path.isAbsolute(), property); return path.toRealPath();
    }

    private static String sha(byte[] bytes) throws Exception { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }

    private static void await(BooleanSupplier condition, long timeoutMillis) throws Exception {
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (!condition.getAsBoolean() && System.nanoTime() < end) Thread.sleep(20);
        assertTrue(condition.getAsBoolean(), "original condition did not settle within " + timeoutMillis + " ms");
    }

    private static void git(Path work, String... arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of("git", "-c", "core.longpaths=true", "-c", "core.hooksPath=/dev/null", "-c", "core.attributesFile=/dev/null", "-c", "core.excludesFile=/dev/null", "-c", "core.autocrlf=false"));
        command.addAll(List.of(arguments)); Process process = new ProcessBuilder(command).directory(work.toFile()).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(process.waitFor(20, TimeUnit.SECONDS)); assertEquals(0, process.exitValue(), output);
    }
}
