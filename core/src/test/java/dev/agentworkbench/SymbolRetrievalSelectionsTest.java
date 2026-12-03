package dev.agentworkbench;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.publicsearch.QueryAuthorityResolver;
import dev.agentworkbench.publicsearch.QueryCondition;
import dev.agentworkbench.publicsearch.QuerySubject;
import dev.agentworkbench.publicsearch.TaskQueryPolicy;
import dev.agentworkbench.publicsearch.TextSnapshotCapture;
import dev.agentworkbench.runtime.SourceObjectStore;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import static dev.agentworkbench.Json.*;
import static dev.agentworkbench.RetrievalLedger.digest;
import static dev.agentworkbench.RetrievalLedger.json;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 固定登记与候选夹具只验证符号选材边界；实际 worker 产生绑定的证明由公共查询往返提供。
 */
class SymbolRetrievalSelectionsTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String PATH = "src/selected.ts", TEXT = "// 😀 retained source\r\nexport const selected = dependency;\r\nselected;\r\n";
    private static final Map<String, Object> RECEIVER = obj("capabilities", List.of("read", "search"), "readScopeLayers", List.of(List.of("**")), "searchScopeLayers", List.of(List.of("**")));
    private static SourceSnapshotCapture.TrustedLibraries libraries;
    @TempDir static Path libraryDirectory;
    @TempDir Path temporary;

    @BeforeAll
    static void libraries() throws Exception {
        libraryDirectory = libraryDirectory.toRealPath();
        try (var input = SymbolRetrievalSelectionsTest.class.getResourceAsStream("/symbols/launcher-v2/symbols.input.json")) {
            Map<String, Object> fixture = JSON.readValue(input, new TypeReference<>() { });
            for (var file : objects(fixture.get("files"))) if ("LIB".equals(file.get("namespace"))) Files.writeString(libraryDirectory.resolve(str(file, "path")), str(file, "content"), StandardCharsets.UTF_8);
        }
        libraries = SourceSnapshotCapture.TrustedLibraries.load(libraryDirectory);
    }

    private final class Fixture implements AutoCloseable {
        final Path data = Files.createDirectories(temporary.resolve(UUID.randomUUID().toString())).toRealPath();
        final Path source = Files.createDirectories(data.resolve("project")).toRealPath(), workspace = Files.createDirectories(data.resolve("workspace")).toRealPath();
        final ExecutionStore store = new ExecutionStore(JSON, data.toString());
        final SourceObjectStore objects = new SourceObjectStore(data);
        final Map<String, Object> contract = obj("id", "contract", "version", 1, "confirmed", true, "permissions", List.of("read", "search", "write"), "scope", List.of("**"));
        final Map<String, Object> execution = obj("version", 1, "repositoryBindingId", "binding", "bindingVersion", 1, "executionNodeId", "node", "nodeVersion", 1, "sourcePath", source.toString(), "queryPermissions", TaskQueryPolicy.snapshot(contract, 1));
        final QueryAuthorityResolver authorities;
        final TaskRetrievalSelections selections;
        final String queryId = id();
        Map<String, Object> record, candidate;

        Fixture() throws Exception {
            store.put("executionNode", obj("id", "node", "version", 1, "enabled", true));
            store.put("repositoryBinding", obj("id", "binding", "version", 1, "projectId", "project", "executionNodeId", "node", "path", source.toString(), "enabled", true));
            store.put("project", obj("id", "project", "path", source.toString(), "repositoryBindingId", "binding", "enabled", true));
            store.put("task", obj("id", "task", "projectId", "project", "workspace", workspace.toString(), "version", "a".repeat(64), "execution", execution, "contract", contract));
            var facts = new QueryAuthorityResolver.Facts() {
                @Override public Map<String, Object> project(String id) { return store.get("project", id); }
                @Override public Map<String, Object> task(String id) { return store.get("task", id); }
                @Override public Map<String, Object> binding(String id) { return store.get("repositoryBinding", id); }
                @Override public Map<String, Object> node(String id) { return store.get("executionNode", id); }
                @Override public Object monitor() { return store; }
            };
            authorities = new QueryAuthorityResolver(facts, value -> {
                try { return Path.of(value).toRealPath().toString(); } catch (IOException failure) { throw new UncheckedIOException(failure); }
            }, requested -> obj("taskId", requested.taskId(), "sourcePath", source.toString(), "path", workspace.toString(), "fixture", "ready-workspace"));
            selections = new TaskRetrievalSelections(store, authorities, new TextSnapshotCapture());
            write(PATH, TEXT); write("src/dependency.ts", "export const dependency = 7;\n"); write("package.json", "{\"type\":\"commonjs\"}");
            QuerySubject project = authorities.resolveProjectUser("project");
            var condition = new QueryCondition(QueryCondition.TYPESCRIPT_SYMBOL_V1, "selected", Set.of(QueryCondition.SourceKind.PROJECT_FILES), 20);
            store.beginRetrievalQuery(queryId, "symbol-selection-fixture", project, condition, obj("items", List.of()), digest(project.sourcePath() + "\n" + project.captureScope().digest()), "SYNCHRONOUS_QUERY_CREATED");
            assertTrue(store.transitionRetrievalQuery(queryId, 0, "QUEUED", project.authorityDigest(), "CAPTURING", "FIXTURE_CAPTURE"));
            var captured = new SourceSnapshotCapture(store, objects, libraries).capturePublic(project, queryId, id(), id());
            var registry = new PublicSymbolRegistry(store, authorities, objects, new TypeScriptAnalysisLauncher(JSON, null));
            var prepared = registry.register(project, queryId, condition, 1, captured); record = prepared.record();
            Map<String, Object> manifest = JSON.readValue(captured.manifestJson(), new TypeReference<>() { });
            Map<String, Object> file = objects(manifest.get("files")).stream().filter(value -> "PROJECT".equals(value.get("namespace")) && PATH.equals(value.get("path"))).findFirst().orElseThrow();
            int start = TEXT.indexOf("selected"), length = "selected".length(), lineStart = TEXT.indexOf('\n') + 1;
            String line = TEXT.substring(lineStart, TEXT.indexOf('\r', lineStart)), generationId = id();
            String symbolId = "ts:" + digest(json(obj("generationId", generationId, "snapshotId", record.get("snapshotId"), "analysisViewId", record.get("analysisViewId"),
                "sourceId", file.get("sourceId"), "sha256", file.get("contentSha256"), "start", start, "length", length, "kind", "const", "containerName", "")));
            var location = obj("relativePath", PATH, "line", 2, "startCharacter", start, "endCharacter", start + length,
                "startByte", TEXT.substring(0, start).getBytes(StandardCharsets.UTF_8).length, "endByte", TEXT.substring(0, start + length).getBytes(StandardCharsets.UTF_8).length,
                "matchedText", "selected", "lineSha256", digest(line), "linePreviewTruncated", false, "symbolId", symbolId, "groupId", "tsg:" + "b".repeat(64),
                "sourceId", file.get("sourceId"), "range", obj("start", obj("line", 1, "character", start - lineStart), "end", obj("line", 1, "character", start + length - lineStart)), "start", start, "length", length);
            candidate = obj("ordinal", 1, "id", digest(queryId + "\n" + record.get("analysisViewId") + "\n" + symbolId), "contentDigest", file.get("contentSha256"), "excerpt", line, "location", location,
                "attribution", obj("projectId", "project", "sourceKind", "PROJECT_FILES", "queryKind", QueryCondition.TYPESCRIPT_SYMBOL_V1, "analysisViewId", record.get("analysisViewId"),
                    "queryDigest", record.get("queryDigest"), "symbolName", "selected", "symbolKind", "const", "generationId", generationId, "containerName", "", "semanticLevel", "CONFIRMED_BINDING"));
            var snapshot = obj("state", "PARTIAL", "sourceKind", "PROJECT_FILES", "manifestDigest", captured.manifestDigest(), "manifestJson", captured.manifestJson(), "coverage", manifest.get("coverage"), "consistency", "OBSERVED_STABLE_CAPTURE");
            assertTrue(store.publishRetrievalQuery(queryId, 1, project.authorityDigest(), captured.snapshotId(), snapshot, List.of(candidate), List.of(), obj(), obj(), obj(), "PARTIAL"));
        }

        void write(String path, String text) throws IOException {
            for (Path root : List.of(source, workspace)) { Path file = root.resolve(path); Files.createDirectories(file.getParent()); Files.writeString(file, text, StandardCharsets.UTF_8); }
        }
        List<Map<String, Object>> refs() { return List.of(obj("queryId", queryId, "candidateId", candidate.get("id"))); }
        List<Map<String, Object>> freeze() { return selections.freeze("project", contract, execution, refs()); }
        void task(List<Map<String, Object>> frozen) { var task = store.get("task", "task"); task.put("retrievalSelection", frozen); store.put("task", task); }
        TaskRetrievalSelections observed(TextSnapshotCapture.Observation observation) { return new TaskRetrievalSelections(store, authorities, new TextSnapshotCapture(TextSnapshotCapture.Limits.defaults(), observation)); }
        void mutateCandidate(Consumer<Map<String, Object>> mutate) throws Exception {
            var changed = JSON.readValue(json(candidate), new TypeReference<Map<String, Object>>() { }); mutate.accept(changed);
            try (var connection = DriverManager.getConnection("jdbc:sqlite:" + data.resolve("workbench.sqlite")); var update = connection.prepareStatement("UPDATE retrieval_candidates SET location_json=?,attribution_json=?,excerpt=?,excerpt_digest=? WHERE query_id=?")) {
                update.setString(1, json(changed.get("location"))); update.setString(2, json(changed.get("attribution"))); update.setString(3, str(changed, "excerpt")); update.setString(4, digest(str(changed, "excerpt"))); update.setString(5, queryId); assertEquals(1, update.executeUpdate());
            }
        }
        @Override public void close() throws Exception { store.close(); }
    }

    @Test
    void symbolSelectionFreezesRangeAndWholeViewThenMaterializesOriginalObservationWithoutModelCalls() throws Exception {
        try (var fixture = new Fixture()) {
            var frozen = fixture.freeze(); fixture.task(frozen); var materialized = fixture.selections.materialize("task", RECEIVER);
            assertEquals(QueryCondition.TYPESCRIPT_SYMBOL_V1, frozen.getFirst().get("queryKind")); assertEquals(fixture.record.get("analysisViewId"), frozen.getFirst().get("analysisViewId"));
            assertEquals(map(fixture.candidate, "location").get("symbolId"), map(frozen.getFirst(), "location").get("symbolId"));
            assertFalse(frozen.getFirst().containsKey("excerpt")); assertEquals(fixture.candidate.get("excerpt"), materialized.getFirst().get("excerpt"));
            assertEquals("CAPTURED_SYMBOL_VIEW_WITH_UNPROVEN_DEPENDENCY_CLOSURE", materialized.getFirst().get("observationScope"));
            assertTrue(fixture.store.list("modelRequest").isEmpty()); assertTrue(fixture.store.list("agentRun").isEmpty());
        }
    }

    @Test
    void necessaryUnselectedDependencyAndMetadataMustBeInsideDraftAndReceiverScopeBeforeReading() throws Exception {
        try (var fixture = new Fixture()) {
            var narrow = new LinkedHashMap<>(fixture.contract); narrow.put("scope", List.of(PATH));
            AtomicInteger reads = new AtomicInteger(); var tracked = fixture.observed(new TextSnapshotCapture.Observation() { @Override public void beforeRead(String path) { reads.incrementAndGet(); } });
            assertEquals(403, assertThrows(ApiException.class, () -> tracked.freeze("project", narrow, fixture.execution, fixture.refs())).status()); assertEquals(0, reads.get());
            var frozen = fixture.freeze(); fixture.task(frozen);
            var receiver = obj("capabilities", List.of("read", "search"), "readScopeLayers", List.of(List.of(PATH)), "searchScopeLayers", List.of(List.of("**")));
            assertEquals(403, assertThrows(ApiException.class, () -> tracked.materialize("task", receiver)).status()); assertEquals(0, reads.get());
        }
    }

    @Test
    void changingUnselectedDependencyOrPackageMetadataInvalidatesEntireSelectionInProjectAndClone() throws Exception {
        for (String path : List.of("src/dependency.ts", "package.json")) for (boolean clone : List.of(false, true)) {
            try (var fixture = new Fixture()) {
                var frozen = fixture.freeze(); fixture.task(frozen);
                Files.writeString((clone ? fixture.workspace : fixture.source).resolve(path), path.endsWith("json") ? "{\"type\":\"module\"}" : "export const dependency = 999;\n");
                assertEquals(409, assertThrows(ApiException.class, () -> fixture.selections.materialize("task", RECEIVER)).status());
                assertEquals(frozen, fixture.store.get("task", "task").get("retrievalSelection")); assertTrue(fixture.store.list("modelRequest").isEmpty());
            }
        }
    }

    @Test
    void missingOrChangedProofDescriptorAndCandidateRangeCannotBecomeSelectedEvidence() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.store.delete("publicSymbolAnalysis", fixture.queryId); assertEquals(409, assertThrows(ApiException.class, fixture::freeze).status());
        }
        try (var fixture = new Fixture()) {
            var changed = fixture.store.get("publicSymbolAnalysis", fixture.queryId); changed.put("descriptorJson", "{}");
            var proof = new LinkedHashMap<>(changed); proof.remove("proofDigest"); changed.put("proofDigest", digest(json(proof))); fixture.store.put("publicSymbolAnalysis", changed);
            assertEquals(409, assertThrows(ApiException.class, fixture::freeze).status());
        }
        try (var fixture = new Fixture()) {
            fixture.mutateCandidate(row -> map(row, "location").put("startByte", 0)); assertEquals(409, assertThrows(ApiException.class, fixture::freeze).status());
        }
        try (var fixture = new Fixture()) {
            fixture.mutateCandidate(row -> map(row, "attribution").put("analysisViewId", "sha256:" + "f".repeat(64))); assertEquals(409, assertThrows(ApiException.class, fixture::freeze).status());
        }
    }

    @Test
    void proofChangedDuringWholeViewReadingRejectsBeforeConsumerOrBudgetCanRun() throws Exception {
        try (var fixture = new Fixture()) {
            var frozen = fixture.freeze(); fixture.task(frozen); AtomicBoolean changed = new AtomicBoolean(), consumed = new AtomicBoolean();
            var tracked = fixture.observed(new TextSnapshotCapture.Observation() {
                @Override public void afterRead(String path) {
                    if (changed.compareAndSet(false, true)) { var record = fixture.store.get("publicSymbolAnalysis", fixture.queryId); record.put("createdAt", "changed"); fixture.store.put("publicSymbolAnalysis", record); }
                }
            });
            assertEquals(409, assertThrows(ApiException.class, () -> tracked.materializeAndApply("task", RECEIVER, new Object(), items -> { consumed.set(true); return items; })).status());
            assertTrue(changed.get()); assertFalse(consumed.get()); assertTrue(fixture.store.list("modelRequest").isEmpty());
        }
    }

    @Test
    void referenceRangeCannotReuseTheCapturedDeclarationIdentity() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.mutateCandidate(row -> {
                int start = TEXT.lastIndexOf("selected"), length = "selected".length(); var place = map(row, "location");
                place.put("line", 3); place.put("start", start); place.put("length", length);
                place.put("startCharacter", start); place.put("endCharacter", start + length);
                place.put("startByte", TEXT.substring(0, start).getBytes(StandardCharsets.UTF_8).length);
                place.put("endByte", TEXT.substring(0, start + length).getBytes(StandardCharsets.UTF_8).length);
                place.put("range", obj("start", obj("line", 2, "character", 0), "end", obj("line", 2, "character", length)));
                place.put("lineSha256", digest("selected;")); row.put("excerpt", "selected;");
            });
            AtomicInteger reads = new AtomicInteger(); var tracked = fixture.observed(new TextSnapshotCapture.Observation() { @Override public void beforeRead(String path) { reads.incrementAndGet(); } });
            assertEquals(409, assertThrows(ApiException.class, () -> tracked.freeze("project", fixture.contract, fixture.execution, fixture.refs())).status());
            assertEquals(0, reads.get());
        }
    }

    @Test
    void originalProjectDirectoryReplacementFailsEvenWhenEveryInputByteMatches() throws Exception {
        try (var fixture = new Fixture()) {
            var frozen = fixture.freeze(); fixture.task(frozen);
            Files.move(fixture.source, fixture.data.resolve("previous-project")); Files.createDirectories(fixture.source);
            fixture.write(PATH, TEXT); fixture.write("src/dependency.ts", "export const dependency = 7;\n"); fixture.write("package.json", "{\"type\":\"commonjs\"}");
            AtomicInteger reads = new AtomicInteger(); var tracked = fixture.observed(new TextSnapshotCapture.Observation() { @Override public void beforeRead(String path) { reads.incrementAndGet(); } });
            assertEquals(409, assertThrows(ApiException.class, () -> tracked.materialize("task", RECEIVER)).status()); assertEquals(0, reads.get());
            assertTrue(fixture.store.list("modelRequest").isEmpty());
        }
    }
}
