package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.core.type.TypeReference;
import dev.agentworkbench.publicsearch.QueryAuthorities;
import dev.agentworkbench.publicsearch.QueryAuthorityResolver;
import dev.agentworkbench.publicsearch.QueryCondition;
import dev.agentworkbench.publicsearch.QuerySubject;
import dev.agentworkbench.publicsearch.SymbolFollowupCondition;
import dev.agentworkbench.runtime.SourceObjectStore;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static dev.agentworkbench.Json.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.any;

/**
 * 隔离宿主夹具验证同视图证明和对象复读；不代表真实引擎结果。
 */
class PublicSymbolFollowupRegistryTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    @TempDir static Path libraryDirectory;
    @TempDir Path directory;
    private static SourceSnapshotCapture.TrustedLibraries libraries;

    @BeforeAll
    static void libraries() throws Exception {
        libraryDirectory = libraryDirectory.toRealPath();
        try (var input = PublicSymbolFollowupRegistryTest.class.getResourceAsStream("/symbols/launcher-v2/symbols.input.json")) {
            for (var file : objects(JSON.readValue(input, new TypeReference<Map<String, Object>>() { }).get("files"))) {
                if ("LIB".equals(file.get("namespace"))) Files.writeString(libraryDirectory.resolve(str(file, "path")), str(file, "content"));
            }
        }
        libraries = SourceSnapshotCapture.TrustedLibraries.load(libraryDirectory);
    }

    private final class Fixture implements AutoCloseable {
        final Path data = Files.createDirectories(directory.resolve(id())).toRealPath();
        final Path source = Files.createDirectories(data.resolve("project")).toRealPath();
        final ExecutionStore store = new ExecutionStore(JSON, data.toString());
        final QueryAuthorityResolver authorities;
        final QuerySubject subject;
        final PublicSymbolRegistry registry;
        final PublicSymbolRegistry.Prepared root;
        final String rootId = id(), candidateId = "a".repeat(64);

        Fixture(boolean legacy) throws Exception {
            Files.writeString(source.resolve("main.ts"), "export const value = 1;\n");
            store.put("executionNode", obj("id", "node", "version", 1, "enabled", true));
            store.put("repositoryBinding", obj("id", "binding", "version", 1, "enabled", true, "projectId", "project", "executionNodeId", "node", "path", source.toString()));
            store.put("project", obj("id", "project", "path", source.toString(), "repositoryBindingId", "binding", "enabled", true));
            authorities = spy(QueryAuthorities.host(store, new WorkspaceRuntime(JSON, data.toString()))); subject = authorities.resolveProjectUser("project");
            var objects = new SourceObjectStore(data); registry = new PublicSymbolRegistry(store, authorities, objects, new TypeScriptAnalysisLauncher(JSON, null));
            var condition = new QueryCondition(QueryCondition.TYPESCRIPT_SYMBOL_V1, "value", Set.of(QueryCondition.SourceKind.PROJECT_FILES), 100);
            assertTrue(store.beginRetrievalQuery(rootId, "root-" + rootId, subject, condition, Map.of(), policy(), "ASYNC_QUERY_ENQUEUED").created());
            assertTrue(store.claimRetrievalQuery(rootId, 0, subject.authorityDigest()));
            var captured = new SourceSnapshotCapture(store, objects, libraries).capturePublic(subject, rootId, id(), id());
            root = legacy ? registry.register(subject, rootId, condition, 1, captured) : registry.registerNewRoot(subject, rootId, condition, 1, captured);
            var file = root.files().stream().filter(value -> "PROJECT".equals(value.namespace())).findFirst().orElseThrow();
            var candidate = obj("ordinal", 1, "id", candidateId, "contentDigest", file.sha256(), "excerpt", "export const value = 1;",
                "location", obj("relativePath", file.path(), "sourceId", file.sourceId(), "start", 13, "length", 5, "matchedText", "value", "groupId", "fixture-group",
                    "range", obj("start", obj("line", 0, "character", 13), "end", obj("line", 0, "character", 18))),
                "attribution", obj("projectId", "project", "sourceKind", "PROJECT_FILES", "analysisViewId", root.record().get("analysisViewId")));
            var snapshot = obj("state", "PARTIAL", "sourceKind", "PROJECT_FILES", "manifestDigest", captured.manifestDigest(), "manifestJson", captured.manifestJson(),
                "coverage", Map.of(), "consistency", "OBSERVED_STABLE_CAPTURE");
            var publication = new RetrievalPublication(List.of(new RetrievalSourceBatch(captured.snapshotId(), snapshot, List.of(candidate), List.of(), Map.of())),
                Map.of(), obj("kind", "SYMBOL", "fixture", true), "PARTIAL");
            if (legacy) assertTrue(store.publishRetrievalQuery(rootId, 1, subject.authorityDigest(), publication.batches(), publication.coverage(), Map.of(), publication.result(), publication.status()));
            else assertTrue(store.publishPublicSymbolResult(root.record(), 1, subject.authorityDigest(), publication, Map.of()));
        }

        String policy() { return RetrievalLedger.digest(subject.sourcePath() + "\n" + subject.captureScope().digest()); }
        SymbolFollowupCondition.References condition() { return new SymbolFollowupCondition.References(rootId, candidateId, rootId, Set.of(QueryCondition.SourceKind.PROJECT_FILES), 100, false); }
        PublicSymbolRegistry.Prepared child() {
            String childId = id(); var condition = condition();
            assertTrue(store.beginRetrievalQuery(childId, "child-" + childId, subject, condition, Map.of(), policy(), "ASYNC_QUERY_ENQUEUED").created());
            assertTrue(store.claimRetrievalQuery(childId, 0, subject.authorityDigest()));
            return registry.registerFollowup(subject, childId, condition, 1);
        }

        void publishChild(PublicSymbolRegistry.Prepared child) {
            assertTrue(store.publishPublicSymbolResult(child.record(), 1, subject.authorityDigest(), childPublication(child), Map.of()));
        }

        RetrievalPublication childPublication(PublicSymbolRegistry.Prepared child) {
            var input = child.record(); var rootCandidate = new java.util.LinkedHashMap<>(PublicSymbolResultProof.candidates(store, rootId).getFirst());
            rootCandidate.put("id", "c".repeat(64)); rootCandidate.remove("snapshotId"); rootCandidate.remove("excerptDigest"); rootCandidate.remove("observedAt"); rootCandidate.remove("freshness");
            map(rootCandidate, "attribution").put("queryKind", SymbolFollowupCondition.TYPESCRIPT_REFERENCES_V1);
            String manifest = "{\"fixture\":true}";
            var snapshot = obj("state", "PARTIAL", "sourceKind", "PROJECT_FILES", "manifestDigest", RetrievalLedger.digest(manifest), "manifestJson", manifest,
                "coverage", Map.of(), "consistency", "OBSERVED_STABLE_CAPTURE");
            return new RetrievalPublication(List.of(new RetrievalSourceBatch(str(input, "publicationSnapshotId"), snapshot, List.of(rootCandidate), List.of(), Map.of())),
                Map.of(), obj("kind", "SYMBOL", "fixture", "CHILD_PRIVATE_FIXTURE"), "PARTIAL");
        }
        @Override public void close() throws Exception { store.close(); }
    }

    @Test
    void childUsesOriginalObjectsAndADistinctPublicationSnapshotAfterLiveEdit() throws Exception {
        try (var fixture = new Fixture(false)) {
            Files.writeString(fixture.source.resolve("main.ts"), "export const liveReplacement = 2;\n");
            var child = fixture.child(); var root = fixture.root.record(); var record = child.record();
            assertEquals(root.get("snapshotId"), record.get("snapshotId"));
            assertNotEquals(root.get("publicationSnapshotId"), record.get("publicationSnapshotId"));
            assertEquals(root.get("analysisViewId"), record.get("analysisViewId"));
            assertEquals(obj("operation", "references", "path", "main.ts", "position", obj("line", 0, "character", 13), "limit", 100, "includeDeclaration", false), record.get("wireQuery"));
            assertDoesNotThrow(() -> new TypeScriptAnalysisLauncher(JSON, null).validateInput(child.request(id(), id(), 1_000)));
            assertTrue(child.files().stream().anyMatch(file -> file.text().equals("export const value = 1;\n")));
            assertTrue(fixture.store.list("processSession").isEmpty());
        }
    }

    @Test
    void legacyRootRemainsReadableButCannotGrantFollowup() throws Exception {
        try (var fixture = new Fixture(true)) {
            assertDoesNotThrow(() -> PublicSymbolVisibility.inspect(fixture.store, fixture.authorities, fixture.subject, fixture.store.retrievalQuery(fixture.rootId)));
            assertEquals("REQUIRES_NAME_RERUN", assertThrows(ApiException.class, fixture::child).getMessage());
        }
    }

    @Test
    void requiredResultProofCannotDisappearOrBeReplacedAfterRegistration() throws Exception {
        try (var fixture = new Fixture(false)) {
            var child = fixture.child();
            fixture.store.delete("publicSymbolResult", fixture.rootId);
            assertThrows(ApiException.class, child::requireCurrent);
            assertThrows(ApiException.class, () -> PublicSymbolVisibility.inspect(fixture.store, fixture.authorities, fixture.subject, fixture.store.retrievalQuery(fixture.rootId)));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"root-input", "root-result", "parent-candidate", "child-input", "child-result", "child-candidate", "child-snapshot"})
    void everyCurrentRootParentAndChildFactIsRequiredOnRead(String mutation) throws Exception {
        try (var fixture = new Fixture(false)) {
            var child = fixture.child(); fixture.publishChild(child); String childId = str(child.record(), "id");
            assertDoesNotThrow(() -> PublicSymbolVisibility.inspect(fixture.store, fixture.authorities, fixture.subject, fixture.store.retrievalQuery(childId)));
            switch (mutation) {
                case "root-input", "root-result", "child-input", "child-result" -> {
                    String kind = mutation.endsWith("input") ? "publicSymbolAnalysis" : "publicSymbolResult";
                    String queryId = mutation.startsWith("root") ? fixture.rootId : childId;
                    var proof = fixture.store.get(kind, queryId); proof.put("proofDigest", "0".repeat(64)); fixture.store.put(kind, proof);
                }
                default -> {
                    try (var connection = java.sql.DriverManager.getConnection("jdbc:sqlite:" + fixture.data.resolve("workbench.sqlite"))) {
                        String sql = mutation.equals("child-snapshot") ? "UPDATE retrieval_snapshots SET manifest_json='{}' WHERE query_id=?"
                            : "UPDATE retrieval_candidates SET excerpt='ALTERED_PRIVATE_PAYLOAD' WHERE query_id=?";
                        try (var update = connection.prepareStatement(sql)) {
                            update.setString(1, mutation.equals("parent-candidate") ? fixture.rootId : childId); assertEquals(1, update.executeUpdate());
                        }
                    }
                }
            }
            assertThrows(ApiException.class, () -> PublicSymbolVisibility.inspect(fixture.store, fixture.authorities, fixture.subject, fixture.store.retrievalQuery(childId)));
        }
    }

    @Test
    void publishedRelationIsReadOnlyForTaskSelection() throws Exception {
        try (var fixture = new Fixture(false)) {
            var child = fixture.child(); fixture.publishChild(child);
            assertEquals(409, assertThrows(ApiException.class, () -> fixture.store.selectedRetrievalCandidates(fixture.subject,
                List.of(new TaskRetrievalSelections.Reference(str(child.record(), "id"), "c".repeat(64))))).status());
        }
    }

    @Test
    void cancelledClaimCannotPublishResultProofOrCandidateRows() throws Exception {
        try (var fixture = new Fixture(false)) {
            var child = fixture.child(); String queryId = str(child.record(), "id");
            assertTrue(fixture.store.requestRetrievalCancellation(queryId, 1, fixture.subject.authorityDigest()));
            var publication = fixture.childPublication(child);
            assertFalse(fixture.store.publishPublicSymbolResult(child.record(), 1, fixture.subject.authorityDigest(), publication, Map.of()));
            assertNull(fixture.store.find("publicSymbolResult", queryId));
            assertTrue(PublicSymbolResultProof.candidates(fixture.store, queryId).isEmpty());
            assertTrue(fixture.store.retrievalSnapshots(queryId).isEmpty());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"get", "page", "replay", "enqueue", "cancel"})
    void finalProjectionCannotUseALineageProofChangedAfterPreflight(String action) throws Exception {
        try (var fixture = new Fixture(false);
             var service = new PublicQueryService(fixture.store, fixture.authorities, new dev.agentworkbench.publicsearch.TextSnapshotCapture())) {
            var child = fixture.child(); fixture.publishChild(child); String childId = str(child.record(), "id");
            java.util.concurrent.atomic.AtomicBoolean mutated = new java.util.concurrent.atomic.AtomicBoolean();
            doAnswer(invocation -> {
                boolean finalRead = StackWalker.getInstance().walk(frames -> {
                    var list = frames.toList();
                    return list.stream().anyMatch(frame -> frame.getClassName().equals(PublicQueryService.class.getName()) && frame.getMethodName().equals("withReadableCurrent"))
                        && list.stream().noneMatch(frame -> frame.getClassName().equals(PublicSymbolVisibility.class.getName()) && frame.getMethodName().startsWith("inspect"));
                });
                if (finalRead && mutated.compareAndSet(false, true)) {
                    assertFalse(Thread.holdsLock(fixture.store));
                    var proof = fixture.store.get("publicSymbolResult", fixture.rootId); proof.put("proofDigest", "0".repeat(64)); fixture.store.put("publicSymbolResult", proof);
                }
                return invocation.callRealMethod();
            }).when(fixture.authorities).withCurrentFacts(any(QuerySubject.class), any());
            var body = obj("requestId", "child-" + childId, "operation", "references", "candidateId", fixture.candidateId, "limit", 100, "includeDeclaration", false);
            assertThrows(ApiException.class, () -> {
                switch (action) {
                    case "get" -> service.get(QuerySubject.localOwner(), "project", childId);
                    case "page" -> service.candidates(QuerySubject.localOwner(), "project", childId, 0, 100);
                    case "replay" -> service.followup(QuerySubject.localOwner(), "project", fixture.rootId, body, false);
                    case "enqueue" -> service.followup(QuerySubject.localOwner(), "project", fixture.rootId, body, true);
                    default -> service.cancel(QuerySubject.localOwner(), "project", childId, 3);
                }
            });
            assertTrue(mutated.get()); assertTrue(fixture.store.list("processSession").isEmpty());
        }
    }
}
