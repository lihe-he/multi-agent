package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.CleanupMode;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static dev.agentworkbench.Json.bool;
import static dev.agentworkbench.Json.id;
import static dev.agentworkbench.Json.map;
import static dev.agentworkbench.Json.now;
import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.Json.objects;
import static dev.agentworkbench.Json.str;
import static dev.agentworkbench.Json.strings;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;

/**
 * 真实仓库与文件检查点核对整合候选、人工采纳和中断后的持久边界。
 */
class RepositoryIntegrationQueueTest {
    @TempDir(cleanup = CleanupMode.ON_SUCCESS)
    Path directory;
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void historicalCandidateMissingContractCannotAdoptEvenWithExplicitConfirmation() throws Exception {
        try (Fixture fixture = new Fixture()) {
            TaskWorkspace task = fixture.changedTask("app.txt", "from old task\n");
            Map<String, Object> candidate = fixture.accept(task);
            String candidateId = str(candidate, "id");
            candidate.put("schemaVersion", 1);
            map(candidate, "acceptanceRecord").remove("contractId");
            fixture.store.put("repositoryIntegrationCandidate", candidate);
            fixture.store.editTask(task.id(), value -> {
                value.remove("contract");
                map(value, "acceptanceRecord").remove("contractId");
            }, null, "");
            fixture.openValidationQueue();
            Map<String, Object> preview = fixture.queue.preview(candidateId);
            assertEquals("BLOCKED", preview.get("state"));
            assertEquals("VALIDATION_CONTRACT_UNAVAILABLE", preview.get("reason"));
            assertEquals("REQUIRED", preview.get("combinationValidation"));
            assertEquals(false, preview.get("canSelect"));
            assertEquals(false, preview.get("canAdopt"));
            assertEquals(409, assertThrows(ApiException.class, () -> fixture.queue.adopt(candidateId, adoption(candidate, List.of("app.txt")))).status());
            assertEquals(0, fixture.runtime.integrationCalls.get());
            assertEquals("original app\n", Files.readString(fixture.source.resolve("app.txt")));
            assertEquals("SKIPPED", fixture.queue.skip(candidateId, "old task has no contract").get("state"));
        }
    }

    @Test
    void blockProjectionIsReconstructedForDispatchAndBothExportsAfterReopening() throws Exception {
        try (Fixture fixture = new Fixture()) {
            TaskWorkspace task = fixture.changedTask("app.txt", "头部\noriginal app\n尾部");
            Map<String, Object> candidate = fixture.accept(task);
            String candidateId = str(candidate, "id");
            fixture.openValidationQueue();
            Map<String, Object> initial = fixture.queue.preview(candidateId);
            assertEquals("TEXT_BLOCKS_V1", initial.get("codeBlockAdoption"));
            List<Map<String, Object>> blocks = objects(fixture.queue.filePreview(candidateId, "app.txt").get("blocks"));
            assertEquals(2, blocks.size());
            List<Map<String, Object>> first = List.of(obj("path", "app.txt", "ids", List.of(blocks.getFirst().get("id"))));
            List<Map<String, Object>> last = List.of(obj("path", "app.txt", "ids", List.of(blocks.getLast().get("id"))));
            String oldVersion = str(map(map(initial, "currentTarget"), "source"), "version");
            Map<String, Object> input = obj("expectedTargetVersion", oldVersion, "paths", List.of("app.txt"), "blocks", first);
            Map<String, Object> projected = fixture.queue.selectionPreview(candidateId, input);
            String digest = str(projected, "selectionDigest");
            assertNotEquals(initial.get("selectionDigest"), digest);
            assertEquals(first, projected.get("selectedBlocks"));
            String intermediate = str(objects(projected.get("partialFiles")).getFirst(), "afterBlob");
            assertThrows(ApiException.class, () -> fixture.runtime.checkpointBlobBytes(intermediate));
            input.putAll(obj("blocks", last, "selectionDigest", digest));
            assertEquals(409, assertThrows(ApiException.class, () -> fixture.queue.startValidation(candidateId, input)).status());
            input.remove("blocks");
            assertEquals(409, assertThrows(ApiException.class, () -> fixture.queue.startValidation(candidateId, input)).status());
            assertTrue(fixture.store.list("dispatchAction").isEmpty());
            input.put("blocks", first);
            Map<String, Object> start = fixture.queue.startValidation(candidateId, input);
            String validationId = str(start, "taskId");
            assertEquals("QUEUED", start.get("status"));
            assertEquals(first, start.get("selectedBlocks"));
            assertEquals(validationId, fixture.queue.startValidation(candidateId, input).get("taskId"));
            assertEquals(1, fixture.store.list("dispatchAction").size());
            fixture.reopen();
            fixture.openValidationQueue();
            Map<String, Object> restored = fixture.queue.preview(candidateId);
            assertEquals(first, restored.get("selectedBlocks"));
            assertEquals(digest, restored.get("selectionDigest"));
            Map<String, Object> child = fixture.store.get("task", validationId);
            fixture.queue.requireValidationCurrent(child);
            map(child, "integrationValidation").put("blocks", last);
            assertEquals(409, assertThrows(ApiException.class, () -> fixture.queue.requireValidationCurrent(child)).status());
            byte[] bytes = "头部\noriginal app\n".getBytes(StandardCharsets.UTF_8);
            assertArrayEquals(bytes, fixture.runtime.checkpointBlobBytes(intermediate));
            CheckpointExportHistory history = new CheckpointExportHistory(fixture.store, fixture.runtime, mapper);
            Map<String, Object> records = fixture.queue.history(task.id());
            String file = "checkpoints/objects/" + intermediate;
            assertArrayEquals(bytes, history.snapshot(task.id(), records).files().get(file));
            assertArrayEquals(bytes, history.snapshot(validationId).files().get(file));
            Path object = fixture.data.resolve(file.substring(0, "checkpoints/objects/".length())).resolve(intermediate.substring(0, 2)).resolve(intermediate);
            Files.writeString(object, "unrelated content");
            assertEquals(409, assertThrows(ApiException.class, () -> history.snapshot(task.id(), records)).status());
            assertEquals(409, assertThrows(ApiException.class, () -> history.snapshot(validationId)).status());
            assertEquals(0, fixture.runtime.integrationCalls.get());
            assertEquals("original app\n", Files.readString(fixture.source.resolve("app.txt")));
        }
    }

    @Test
    void pendingValidationIsIdempotentAndBlocksOtherSelectionsUntilWithdrawal() throws Exception {
        try (Fixture fixture = new Fixture()) {
            TaskWorkspace task = fixture.start(fixture.project, false);
            Files.writeString(task.workspace().resolve("app.txt"), "new app\n");
            Files.writeString(task.workspace().resolve("second.txt"), "new second\n");
            fixture.finish(task);
            Map<String, Object> candidate = fixture.accept(task);
            String candidateId = str(candidate, "id");
            fixture.openValidationQueue();
            Map<String, Object> initial = fixture.queue.preview(candidateId);
            String current = str(map(map(initial, "currentTarget"), "source"), "version");
            Map<String, Object> selection = obj("expectedTargetVersion", current, "paths", initial.get("selectedPaths"), "selectionDigest", initial.get("selectionDigest"));
            Map<String, Object> partial = obj("expectedTargetVersion", current, "paths", List.of("app.txt"));
            partial.put("selectionDigest", fixture.queue.selectionPreview(candidateId, partial).get("selectionDigest"));
            fixture.store.editTask(task.id(), value -> map(value, "budget").put("usedCalls", 4), null, "");
            assertEquals(409, assertThrows(ApiException.class, () -> fixture.queue.startValidation(candidateId, selection)).status());
            fixture.store.editTask(task.id(), value -> map(value, "budget").put("usedCalls", 0), null, "");
            Map<String, Object> started = fixture.queue.startValidation(candidateId, selection);
            assertEquals("QUEUED", started.get("status"));
            String validationId = str(started, "taskId");
            assertEquals(validationId, fixture.queue.startValidation(candidateId, selection).get("taskId"));
            assertEquals("OTHER_SELECTION", fixture.queue.validationStatus(candidateId, str(partial, "selectionDigest")).get("status"));
            assertEquals(409, assertThrows(ApiException.class, () -> fixture.queue.startValidation(candidateId, partial)).status());
            assertEquals(409, assertThrows(ApiException.class, () -> fixture.queue.skip(candidateId, "before withdrawal")).status());
            assertEquals(409, assertThrows(ApiException.class, () -> fixture.queue.adopt(candidateId, adoption(candidate, List.of("app.txt")))).status());
            assertEquals(1, fixture.store.list("dispatchAction").size());
            assertTrue(new TaskDispatchQueue(fixture.store).withdraw(validationId, "CANCELLED", "cancelled before claim"));
            assertEquals("CANCELLED", fixture.queue.validationStatus(candidateId, str(selection, "selectionDigest")).get("status"));
            String newId = str(fixture.queue.startValidation(candidateId, partial), "taskId");
            assertNotEquals(validationId, newId);
            assertEquals(List.of(validationId, newId), fixture.candidate(candidateId).get("validationTaskIds"));
            assertEquals(0, fixture.runtime.integrationCalls.get());
            assertEquals("original app\n", Files.readString(fixture.source.resolve("app.txt")));
        }
    }

    @Test
    void resumedExecutionKeepsChangesFromBeforeTheLatestReadyCheckpoint() throws Exception {
        try (Fixture fixture = new Fixture()) {
            TaskWorkspace task = fixture.start(fixture.project, false);
            Files.writeString(task.workspace().resolve("app.txt"), "first execution result\n");
            fixture.store.editTask(task.id(), value -> value.put("taskExecutionId", id()), null, "");
            fixture.checkpoints.capture(task.id(), "WORKSPACE_READY", "prepare", "");
            Files.writeString(task.workspace().resolve("second.txt"), "resumed execution result\n");
            fixture.finish(task);

            Map<String, Object> candidate = fixture.accept(task);

            assertEquals("PENDING", candidate.get("state"), candidate.toString());
            assertEquals(task.initialCheckpointId(), map(candidate, "baselineCheckpoint").get("id"));
            assertEquals(List.of("app.txt", "second.txt"), paths(candidate));
            assertEquals(fixture.task(task).get("version"), map(candidate, "resultCheckpoint").get("version"));
            assertEquals("original app\n", Files.readString(fixture.source.resolve("app.txt")));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"VERSION", "EXECUTION"})
    void staleResultCheckpointIsPersistedAsBlocked(String mismatch) throws Exception {
        try (Fixture fixture = new Fixture()) {
            TaskWorkspace task = fixture.start(fixture.project, false);
            Files.writeString(task.workspace().resolve("app.txt"), "checkpoint result\n");
            fixture.finish(task);
            if ("VERSION".equals(mismatch)) {
                Files.writeString(task.workspace().resolve("app.txt"), "accepted later result\n");
                fixture.store.editTask(task.id(), value -> value.put("version", fixture.runtime.fingerprint(task.workspace().toString())), null, "");
            } else {
                fixture.store.editTask(task.id(), value -> value.put("taskExecutionId", id()), null, "");
            }

            Map<String, Object> candidate = fixture.accept(task);

            assertEquals("BLOCKED", candidate.get("state"));
            assertEquals("RESULT_VERSION_MISMATCH", candidate.get("reason"));
            assertEquals(candidate, fixture.candidate(str(candidate, "id")));
            assertFalse(bool(fixture.queue.preview(str(candidate, "id")), "canAdopt", true));
            assertEquals(0, fixture.runtime.integrationCalls.get());
        }
    }

    @Test
    void missingFinalCheckpointStillCommitsBlockedCandidateWithAcceptance() throws Exception {
        try (Fixture fixture = new Fixture()) {
            TaskWorkspace task = fixture.start(fixture.project, false);
            Files.writeString(task.workspace().resolve("app.txt"), "result without final checkpoint\n");
            fixture.store.editTask(task.id(), value -> value.put("version", fixture.runtime.fingerprint(task.workspace().toString())), null, "");

            Map<String, Object> candidate = fixture.accept(task);
            fixture.reopen();

            assertEquals("COMPLETED", fixture.task(task).get("state"));
            assertEquals("BLOCKED", fixture.candidate(str(candidate, "id")).get("state"));
            assertEquals("REQUIRED_CHECKPOINT_MISSING", fixture.candidate(str(candidate, "id")).get("reason"));
            assertEquals(candidate.get("id"), fixture.task(task).get("repositoryIntegrationCandidateId"));
        }
    }

    @Test
    void unchangedTaskDoesNotBlockTheNextCandidate() throws Exception {
        try (Fixture fixture = new Fixture()) {
            TaskWorkspace unchanged = fixture.start(fixture.project, false);
            fixture.finish(unchanged);
            Map<String, Object> empty = fixture.accept(unchanged);
            TaskWorkspace next = fixture.changedTask("app.txt", "next result\n");
            Map<String, Object> candidate = fixture.accept(next);

            assertEquals("NO_CHANGES", empty.get("state"));
            assertTrue(paths(empty).isEmpty());
            assertEquals("", fixture.queue.preview(str(candidate, "id")).get("blockerCandidateId"));
            assertTrue(bool(fixture.queue.preview(str(candidate, "id")), "canSelect", false));
            assertEquals(2L, ((Number) candidate.get("queuePosition")).longValue());
        }
    }

    @Test
    void acceptanceAndCandidateRollbackTogetherWhenCandidateInsertFails() throws Exception {
        try (Fixture fixture = new Fixture()) {
            TaskWorkspace task = fixture.changedTask("app.txt", "candidate content\n");
            try (var connection = DriverManager.getConnection("jdbc:sqlite:" + fixture.data.resolve("workbench.sqlite"));
                    var statement = connection.createStatement()) {
                statement.execute("CREATE TRIGGER integration_candidate_fault BEFORE INSERT ON entities WHEN new.kind='repositoryIntegrationCandidate' BEGIN SELECT RAISE(ABORT,'candidate persistence fault'); END");
            }

            assertThrows(ApiException.class, () -> fixture.accept(task));
            fixture.reopen();

            assertEquals("AWAITING_ACCEPTANCE", fixture.task(task).get("state"));
            assertTrue(map(fixture.task(task), "acceptanceRecord").isEmpty());
            assertTrue(fixture.store.list("repositoryIntegrationCandidate").isEmpty());
            assertTrue(fixture.store.list("repositoryIntegrationQueue").isEmpty());
            assertEquals("original app\n", Files.readString(fixture.source.resolve("app.txt")));
        }
    }

    @Test
    void aliasesAcrossProjectsSharePersistentQueueOrderAndHead() throws Exception {
        try (Fixture fixture = new Fixture()) {
            TaskWorkspace first = fixture.changedTask("app.txt", "first result\n");
            Map<String, Object> firstCandidate = fixture.accept(first);
            Map<String, Object> aliasProject = fixture.catalog.nodes().bindImportedProject(obj("id", id(), "name", "alias project", "path", fixture.source.toString()));
            assertNotEquals(fixture.project.get("repositoryBindingId"), aliasProject.get("repositoryBindingId"));
            TaskWorkspace second = fixture.start(aliasProject, false);
            Files.writeString(second.workspace().resolve("second.txt"), "second result\n");
            fixture.finish(second);
            Map<String, Object> secondCandidate = fixture.accept(second);
            fixture.reopen();

            assertEquals(firstCandidate.get("queueKey"), secondCandidate.get("queueKey"));
            assertEquals(1L, ((Number) firstCandidate.get("queuePosition")).longValue());
            assertEquals(2L, ((Number) secondCandidate.get("queuePosition")).longValue());
            List<Map<String, Object>> page = objects(fixture.queue.page(str(aliasProject, "repositoryBindingId"), 0, 50).get("candidates"));
            assertEquals(List.of(firstCandidate.get("id"), secondCandidate.get("id")), page.stream().map(item -> item.get("id")).toList());
            Map<String, Object> firstPage = fixture.queue.page(str(aliasProject, "repositoryBindingId"), 0, 1);
            assertTrue(bool(firstPage, "hasMore", false));
            long cursor = ((Number) firstPage.get("nextPosition")).longValue();
            Map<String, Object> secondPage = fixture.queue.page(str(aliasProject, "repositoryBindingId"), cursor, 1);
            assertFalse(bool(secondPage, "hasMore", true));
            assertEquals(secondCandidate.get("id"), objects(secondPage.get("candidates")).getFirst().get("id"));
            Map<String, Object> blocked = fixture.queue.preview(str(secondCandidate, "id"));
            assertEquals(firstCandidate.get("id"), blocked.get("blockerCandidateId"));
            assertFalse(bool(blocked, "canAdopt", true));
            assertEquals(409, assertThrows(ApiException.class, () -> fixture.queue.adopt(str(secondCandidate, "id"), adoption(secondCandidate, List.of("second.txt")))).status());
            assertEquals(0, fixture.runtime.integrationCalls.get());

            fixture.queue.skip(str(firstCandidate, "id"), "first result is intentionally not adopted");
            assertTrue(bool(fixture.queue.preview(str(secondCandidate, "id")), "canSelect", false));
            assertEquals("ADOPTED", fixture.queue.adopt(str(secondCandidate, "id"), adoption(secondCandidate, List.of("second.txt"))).get("state"));
            assertEquals("original app\n", Files.readString(fixture.source.resolve("app.txt")));
            assertEquals("second result\n", Files.readString(fixture.source.resolve("second.txt")));
        }
    }

    @Test
    void movedPhysicalRepositoryKeepsUnknownHeadAcrossNewBindingAndRestart() throws Exception {
        try (Fixture fixture = new Fixture()) {
            TaskWorkspace first = fixture.changedTask("app.txt", "unconfirmed original result\n");
            Map<String, Object> firstCandidate = fixture.accept(first);
            fixture.interruptUnfinishedIntent(first, firstCandidate);
            Map<String, Object> originalSnapshot = fixture.runtime.integrationSnapshot(fixture.source.toString());
            Path moved = directory.resolve("moved integration source");
            Files.move(fixture.source, moved);
            fixture.source = moved.toRealPath();
            Map<String, Object> movedBinding = fixture.catalog.nodes().saveBinding(obj(
                "projectId", fixture.project.get("id"), "executionNodeId", fixture.project.get("executionNodeId"),
                "name", "Moved repository binding", "path", fixture.source.toString(), "enabled", true));
            fixture.project = obj("id", fixture.project.get("id"), "name", fixture.project.get("name"), "path", fixture.source.toString(),
                "repositoryBindingId", movedBinding.get("id"), "executionNodeId", movedBinding.get("executionNodeId"));
            Map<String, Object> movedSnapshot = fixture.runtime.integrationSnapshot(fixture.source.toString());
            assertNotEquals(originalSnapshot.get("commonDirectory"), movedSnapshot.get("commonDirectory"));
            assertEquals(originalSnapshot.get("commonDirectoryIdentity"), movedSnapshot.get("commonDirectoryIdentity"));
            TaskWorkspace later = fixture.changedTask("second.txt", "later result after directory move\n");
            Map<String, Object> laterCandidate = fixture.accept(later);
            fixture.reopen();

            assertEquals(firstCandidate.get("queueKey"), laterCandidate.get("queueKey"));
            assertEquals(2L, ((Number) laterCandidate.get("queuePosition")).longValue());
            List<Map<String, Object>> candidates = objects(fixture.queue.page(str(fixture.project, "repositoryBindingId"), 0, 50).get("candidates"));
            assertEquals(List.of(firstCandidate.get("id"), laterCandidate.get("id")), candidates.stream().map(item -> item.get("id")).toList());
            assertEquals("ADOPTION_UNKNOWN", fixture.candidate(str(firstCandidate, "id")).get("state"));
            Map<String, Object> blocked = fixture.queue.preview(str(laterCandidate, "id"));
            assertEquals(firstCandidate.get("id"), blocked.get("blockerCandidateId"));
            assertFalse(bool(blocked, "canAdopt", true));
            assertEquals(409, assertThrows(ApiException.class, () -> fixture.queue.adopt(str(laterCandidate, "id"), adoption(laterCandidate, List.of("second.txt")))).status());
            byte[] indexBefore = Files.readAllBytes(fixture.source.resolve(".git/index"));
            Map<String, Object> targetBefore = fixture.runtime.integrationSnapshot(fixture.source.toString());
            Map<String, Object> reconciliationPreview = fixture.queue.reconciliationPreview(str(firstCandidate, "id"), str(movedBinding, "id"));
            Map<String, Object> input = reconciliationInput(firstCandidate, movedBinding, reconciliationPreview, "Checked the moved repository and closed the unknown write without applying files");
            assertEquals(movedBinding.get("id"), map(reconciliationPreview, "binding").get("id"));
            assertEquals(movedBinding.get("version"), map(reconciliationPreview, "binding").get("version"));
            Map<String, Object> foreignProject = fixture.catalog.nodes().bindImportedProject(obj(
                "id", id(), "name", "Foreign project at the moved repository", "path", fixture.source.toString()));
            Map<String, Object> foreignBinding = fixture.store.get("repositoryBinding", str(foreignProject, "repositoryBindingId"));
            Map<String, Object> foreignInput = reconciliationInput(firstCandidate, foreignBinding, reconciliationPreview,
                "A different project cannot close the original unknown write");
            assertEquals(409, assertThrows(ApiException.class,
                () -> fixture.queue.reconciliationPreview(str(firstCandidate, "id"), str(foreignBinding, "id"))).status());
            assertEquals(409, assertThrows(ApiException.class, () -> fixture.queue.reconcile(str(firstCandidate, "id"), foreignInput)).status());
            Map<String, Object> forgedVersion = reconciliationInput(firstCandidate, movedBinding, reconciliationPreview,
                "An invented binding version cannot close the original unknown write");
            forgedVersion.put("expectedBindingVersion", ((Number) movedBinding.get("version")).intValue() + 1);
            assertEquals(409, assertThrows(ApiException.class, () -> fixture.queue.reconcile(str(firstCandidate, "id"), forgedVersion)).status());
            assertEquals("ADOPTION_UNKNOWN", fixture.candidate(str(firstCandidate, "id")).get("state"));
            assertEquals("UNKNOWN", fixture.store.get("repositoryIntegrationAttempt", str(firstCandidate, "activeAttemptId")).get("state"));
            assertEquals(targetBefore, fixture.runtime.integrationSnapshot(fixture.source.toString()));
            assertArrayEquals(indexBefore, Files.readAllBytes(fixture.source.resolve(".git/index")));

            Map<String, Object> resolution = fixture.queue.reconcile(str(firstCandidate, "id"), input);

            assertEquals("SKIPPED", resolution.get("state"));
            assertEquals(false, resolution.get("filesWritten"));
            assertEquals("RECONCILED", map(resolution, "attempt").get("state"));
            assertEquals(movedBinding.get("id"), map(map(map(resolution, "attempt"), "reconciliation"), "binding").get("id"));
            String attemptId = str(firstCandidate, "activeAttemptId");
            fixture.reopen();
            assertEquals("SKIPPED", fixture.candidate(str(firstCandidate, "id")).get("state"));
            assertEquals("RECONCILED", fixture.store.get("repositoryIntegrationAttempt", attemptId).get("state"));
            assertEquals(targetBefore, fixture.runtime.integrationSnapshot(fixture.source.toString()));
            assertArrayEquals(indexBefore, Files.readAllBytes(fixture.source.resolve(".git/index")));
            assertEquals("original app\n", Files.readString(fixture.source.resolve("app.txt")));
            assertEquals("original second\n", Files.readString(fixture.source.resolve("second.txt")));
            assertEquals(0, fixture.runtime.integrationCalls.get());
            assertTrue(bool(fixture.queue.preview(str(laterCandidate, "id")), "canSelect", false));
        }
    }

    @Test
    void replacementAtOriginalPathCannotBypassUnresolvedPhysicalRepositoryHead() throws Exception {
        try (Fixture fixture = new Fixture()) {
            TaskWorkspace first = fixture.changedTask("app.txt", "unconfirmed replaced repository result\n");
            Map<String, Object> firstCandidate = fixture.accept(first);
            fixture.interruptUnfinishedIntent(first, firstCandidate);
            Map<String, Object> originalSnapshot = fixture.runtime.integrationSnapshot(fixture.source.toString());
            Path retainedSource = directory.resolve("retained original source");
            Files.move(fixture.source, retainedSource);
            Files.createDirectories(fixture.source);
            fixture.initializeSource();
            Map<String, Object> replacementSnapshot = fixture.runtime.integrationSnapshot(fixture.source.toString());
            assertEquals(originalSnapshot.get("commonDirectory"), replacementSnapshot.get("commonDirectory"));
            assertNotEquals(originalSnapshot.get("commonDirectoryIdentity"), replacementSnapshot.get("commonDirectoryIdentity"));
            fixture.project = fixture.catalog.nodes().bindImportedProject(obj("id", id(), "name", "replacement project", "path", fixture.source.toString()));
            TaskWorkspace later = fixture.changedTask("second.txt", "replacement repository candidate\n");
            Map<String, Object> laterCandidate = fixture.accept(later);
            fixture.reopen();

            assertNotEquals(firstCandidate.get("queueKey"), laterCandidate.get("queueKey"));
            assertEquals(1L, ((Number) laterCandidate.get("queuePosition")).longValue());
            assertEquals("ADOPTION_UNKNOWN", fixture.candidate(str(firstCandidate, "id")).get("state"));
            Map<String, Object> preview = fixture.queue.preview(str(laterCandidate, "id"));
            assertEquals(firstCandidate.get("id"), preview.get("blockerCandidateId"));
            assertFalse(bool(preview, "canAdopt", true));
            assertEquals(409, assertThrows(ApiException.class, () -> fixture.queue.adopt(str(laterCandidate, "id"), adoption(laterCandidate, List.of("second.txt")))).status());
            Map<String, Object> retainedBefore = fixture.runtime.integrationSnapshot(retainedSource.toString());
            byte[] retainedIndex = Files.readAllBytes(retainedSource.resolve(".git/index"));
            Map<String, Object> replacementBefore = fixture.runtime.integrationSnapshot(fixture.source.toString());
            byte[] replacementIndex = Files.readAllBytes(fixture.source.resolve(".git/index"));
            Map<String, Object> foreignBinding = fixture.store.get("repositoryBinding", str(fixture.project, "repositoryBindingId"));
            assertEquals(409, assertThrows(ApiException.class,
                () -> fixture.queue.reconciliationPreview(str(firstCandidate, "id"), str(foreignBinding, "id"))).status());
            Map<String, Object> originalBinding = fixture.store.get("repositoryBinding", str(firstCandidate, "repositoryBindingId"));
            assertEquals(409, assertThrows(ApiException.class,
                () -> fixture.queue.reconciliationPreview(str(firstCandidate, "id"), str(originalBinding, "id"))).status());
            Map<String, Object> retargetedOriginalBinding = fixture.catalog.nodes().saveBinding(obj(
                "id", originalBinding.get("id"), "expectedVersion", originalBinding.get("version"),
                "projectId", originalBinding.get("projectId"), "executionNodeId", originalBinding.get("executionNodeId"),
                "name", originalBinding.get("name"), "path", fixture.source.toString(), "enabled", true));
            Map<String, Object> replacementInput = reconciliationInput(firstCandidate, retargetedOriginalBinding,
                obj("currentTarget", replacementBefore), "The original project binding now points to a replacement repository");
            Map<String, Object> forgedReplacementVersion = obj();
            forgedReplacementVersion.putAll(replacementInput);
            forgedReplacementVersion.put("expectedBindingVersion", ((Number) retargetedOriginalBinding.get("version")).intValue() + 1);
            assertEquals(409, assertThrows(ApiException.class,
                () -> fixture.queue.reconcile(str(firstCandidate, "id"), forgedReplacementVersion)).status());
            assertEquals(409, assertThrows(ApiException.class,
                () -> fixture.queue.reconcile(str(firstCandidate, "id"), replacementInput)).status());
            Map<String, Object> foreignInput = reconciliationInput(firstCandidate, foreignBinding,
                obj("currentTarget", replacementBefore), "A replacement project cannot close the original unknown write");
            assertEquals(409, assertThrows(ApiException.class, () -> fixture.queue.reconcile(str(firstCandidate, "id"), foreignInput)).status());

            assertEquals("ADOPTION_UNKNOWN", fixture.candidate(str(firstCandidate, "id")).get("state"));
            assertEquals("UNKNOWN", fixture.store.get("repositoryIntegrationAttempt", str(fixture.candidate(str(firstCandidate, "id")), "activeAttemptId")).get("state"));
            assertEquals(replacementBefore, fixture.runtime.integrationSnapshot(fixture.source.toString()));
            assertEquals(retainedBefore, fixture.runtime.integrationSnapshot(retainedSource.toString()));
            assertArrayEquals(replacementIndex, Files.readAllBytes(fixture.source.resolve(".git/index")));
            assertArrayEquals(retainedIndex, Files.readAllBytes(retainedSource.resolve(".git/index")));
            assertEquals("original app\n", Files.readString(fixture.source.resolve("app.txt")));
            assertEquals("original second\n", Files.readString(fixture.source.resolve("second.txt")));
            assertEquals(0, fixture.runtime.integrationCalls.get());
        }
    }

    @Test
    void knownPhysicalRepositoryMovedIntoUnknownRepositoryPathKeepsForeignHeadBlocked() throws Exception {
        try (Fixture fixture = new Fixture()) {
            Path occupiedPath = fixture.source;
            TaskWorkspace original = fixture.changedTask("app.txt", "unknown original repository result\n");
            Map<String, Object> originalCandidate = fixture.accept(original);
            fixture.interruptUnfinishedIntent(original, originalCandidate);
            fixture.source = Files.createDirectories(directory.resolve("known second repository")).toRealPath();
            fixture.initializeSource();
            fixture.project = fixture.catalog.nodes().bindImportedProject(obj("id", id(), "name", "known second project", "path", fixture.source.toString()));
            TaskWorkspace historical = fixture.changedTask("app.txt", "discarded historical second result\n");
            Map<String, Object> historicalCandidate = fixture.accept(historical);
            fixture.queue.skip(str(historicalCandidate, "id"), "This historical result must remain unapplied");
            Map<String, Object> secondSnapshot = fixture.runtime.integrationSnapshot(fixture.source.toString());
            assertNotEquals(originalCandidate.get("queueKey"), historicalCandidate.get("queueKey"));
            Files.move(occupiedPath, directory.resolve("retained unknown repository"));
            Files.move(fixture.source, occupiedPath);
            fixture.source = occupiedPath.toRealPath();
            fixture.project = fixture.catalog.nodes().bindImportedProject(obj("id", id(), "name", "relocated second project", "path", fixture.source.toString()));
            TaskWorkspace later = fixture.changedTask("second.txt", "relocated known repository result\n");
            Map<String, Object> laterCandidate = fixture.accept(later);
            fixture.reopen();
            Map<String, Object> before = fixture.runtime.integrationSnapshot(fixture.source.toString());
            byte[] index = Files.readAllBytes(fixture.source.resolve(".git/index"));
            assertEquals(secondSnapshot.get("commonDirectoryIdentity"), before.get("commonDirectoryIdentity"));
            assertEquals(historicalCandidate.get("queueKey"), laterCandidate.get("queueKey"));
            assertEquals(2L, ((Number) laterCandidate.get("queuePosition")).longValue());

            Map<String, Object> preview = fixture.queue.preview(str(laterCandidate, "id"));

            assertNotEquals(originalCandidate.get("queueKey"), laterCandidate.get("queueKey"));
            assertEquals(originalCandidate.get("id"), preview.get("blockerCandidateId"));
            assertFalse(bool(preview, "canAdopt", true));
            Map<String, Object> page = fixture.queue.page(str(fixture.project, "repositoryBindingId"), 1, 1);
            assertEquals(List.of(laterCandidate.get("id")), objects(page.get("candidates")).stream().map(item -> item.get("id")).toList());
            List<Map<String, Object>> blockers = objects(page.get("blockingCandidates"));
            assertEquals(List.of(originalCandidate.get("id")), blockers.stream().map(item -> item.get("id")).toList());
            assertEquals("ADOPTION_UNKNOWN", blockers.getFirst().get("state"));
            assertEquals(originalCandidate.get("taskId"), blockers.getFirst().get("taskId"));
            assertEquals(originalCandidate.get("queueKey"), blockers.getFirst().get("queueKey"));
            assertNotEquals(page.get("queueKey"), blockers.getFirst().get("queueKey"));
            assertEquals(409, assertThrows(ApiException.class, () -> fixture.queue.adopt(str(laterCandidate, "id"), adoption(laterCandidate, List.of("second.txt")))).status());
            assertEquals("ADOPTION_UNKNOWN", fixture.candidate(str(originalCandidate, "id")).get("state"));
            assertEquals("SKIPPED", fixture.candidate(str(historicalCandidate, "id")).get("state"));
            assertEquals(before, fixture.runtime.integrationSnapshot(fixture.source.toString()));
            assertEquals("original app\n", Files.readString(fixture.source.resolve("app.txt")));
            assertEquals("original second\n", Files.readString(fixture.source.resolve("second.txt")));
            assertArrayEquals(index, Files.readAllBytes(fixture.source.resolve(".git/index")));
            assertEquals(0, fixture.runtime.integrationCalls.get());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"EMPTY", "NULL", "STRING", "MIXED", "DUPLICATE", "FOREIGN", "STRING_REVIEW", "UNKNOWN_FIELD"})
    void malformedSelectionCannotExpandToAllFilesOrWriteAnything(String malformed) throws Exception {
        try (Fixture fixture = new Fixture()) {
            TaskWorkspace task = fixture.changedTask("app.txt", "agent result\n");
            Map<String, Object> candidate = fixture.accept(task);
            Map<String, Object> before = fixture.runtime.integrationSnapshot(fixture.source.toString());
            Map<String, Object> input = adoption(candidate, List.of("app.txt"));
            switch (malformed) {
                case "EMPTY" -> input.put("paths", List.of());
                case "NULL" -> input.put("paths", null);
                case "STRING" -> input.put("paths", "app.txt");
                case "MIXED" -> input.put("paths", List.of("app.txt", 42));
                case "DUPLICATE" -> input.put("paths", List.of("app.txt", "app.txt"));
                case "FOREIGN" -> input.put("paths", List.of("second.txt"));
                case "STRING_REVIEW" -> input.put("confirmReview", "true");
                case "UNKNOWN_FIELD" -> input.put("force", true);
                default -> throw new IllegalArgumentException("Unknown malformed selection fixture");
            }

            assertEquals(400, assertThrows(ApiException.class, () -> fixture.queue.adopt(str(candidate, "id"), input)).status());

            assertEquals(before, fixture.runtime.integrationSnapshot(fixture.source.toString()));
            assertEquals("PENDING", fixture.candidate(str(candidate, "id")).get("state"));
            assertEquals(0, fixture.runtime.integrationCalls.get());
            assertTrue(fixture.store.list("repositoryIntegrationAttempt").isEmpty());
        }
    }

    @Test
    void partialAdoptionPreservesStagingAndUnselectedFilesAndCanContinue() throws Exception {
        try (Fixture fixture = new Fixture()) {
            Files.writeString(fixture.source.resolve("app.txt"), "user staged app\n");
            git(fixture.source, "add", "app.txt");
            Files.writeString(fixture.source.resolve("app.txt"), "user unstaged app\n");
            Files.writeString(fixture.source.resolve("notes.txt"), "user untracked notes\n");
            String staged = git(fixture.source, "diff", "--cached", "--binary");
            byte[] originalIndex = Files.readAllBytes(fixture.source.resolve(".git/index"));
            TaskWorkspace task = fixture.start(fixture.project, true);
            Files.writeString(task.workspace().resolve("app.txt"), "agent selected app\n");
            Files.writeString(task.workspace().resolve("second.txt"), "agent remaining second\n");
            fixture.finish(task);
            Map<String, Object> candidate = fixture.accept(task);

            Map<String, Object> partial = fixture.queue.adopt(str(candidate, "id"), adoption(candidate, List.of("app.txt")));

            assertEquals("PARTIALLY_ADOPTED", partial.get("state"));
            Map<String, Object> remaining = fixture.candidate(str(candidate, "id"));
            assertEquals(List.of("app.txt"), strings(remaining.get("adoptedPaths")));
            assertEquals(List.of("second.txt"), strings(remaining.get("remainingPaths")));
            assertEquals("agent selected app\n", Files.readString(fixture.source.resolve("app.txt")));
            assertEquals("original second\n", Files.readString(fixture.source.resolve("second.txt")));
            assertEquals("user untracked notes\n", Files.readString(fixture.source.resolve("notes.txt")));
            assertEquals(staged, git(fixture.source, "diff", "--cached", "--binary"));
            assertArrayEquals(originalIndex, Files.readAllBytes(fixture.source.resolve(".git/index")));
            assertTrue(bool(fixture.queue.preview(str(candidate, "id")), "canSelect", false));

            Map<String, Object> completed = fixture.queue.adopt(str(candidate, "id"), adoption(remaining, List.of("second.txt")));

            assertEquals("ADOPTED", completed.get("state"));
            assertEquals("PASSED", completed.get("revalidation"));
            assertEquals(List.of("app.txt", "second.txt"), strings(map(completed, "candidate").get("adoptedPaths")));
            assertEquals("agent remaining second\n", Files.readString(fixture.source.resolve("second.txt")));
            assertEquals("user untracked notes\n", Files.readString(fixture.source.resolve("notes.txt")));
            assertArrayEquals(originalIndex, Files.readAllBytes(fixture.source.resolve(".git/index")));
        }
    }

    @Test
    void partialPredecessorKeepsWaitingCandidatePendingUntilRemainingFilesAreSkipped() throws Exception {
        try (Fixture fixture = new Fixture()) {
            TaskWorkspace first = fixture.start(fixture.project, false);
            Files.writeString(first.workspace().resolve("app.txt"), "first app\n");
            Files.writeString(first.workspace().resolve("extra.txt"), "unselected extra\n");
            fixture.finish(first);
            TaskWorkspace second = fixture.changedTask("second.txt", "second result\n");
            Map<String, Object> firstCandidate = fixture.accept(first);
            Map<String, Object> secondCandidate = fixture.accept(second);
            String firstId = str(firstCandidate, "id");
            String secondId = str(secondCandidate, "id");
            assertEquals(firstCandidate.get("targetSnapshot"), secondCandidate.get("targetSnapshot"));

            Map<String, Object> partial = fixture.queue.adopt(firstId, adoption(firstCandidate, List.of("app.txt")));
            assertEquals("PARTIALLY_ADOPTED", partial.get("state"));
            Map<String, Object> waiting = fixture.queue.preview(secondId);
            assertEquals(firstId, waiting.get("blockerCandidateId"));
            assertFalse(bool(waiting, "canAdopt", true));
            assertEquals("PENDING", fixture.candidate(secondId).get("state"));
            assertEquals(409, assertThrows(ApiException.class,
                () -> fixture.queue.adopt(secondId, adoption(secondCandidate, List.of("second.txt")))).status());
            assertEquals(1, fixture.runtime.integrationCalls.get());
            fixture.reopen();
            assertEquals("PENDING", fixture.candidate(secondId).get("state"));
            assertEquals(firstId, fixture.queue.preview(secondId).get("blockerCandidateId"));

            fixture.queue.skip(firstId, "Keep the adopted app change only");
            Map<String, Object> preview = fixture.queue.preview(secondId);
            assertEquals("READY", preview.get("state"));
            assertEquals(map(partial, "target").get("snapshot"), preview.get("currentTarget"));
            assertEquals(preview.get("currentTarget"), map(preview, "candidate").get("targetSnapshot"));
            assertEquals("first app\n", Files.readString(fixture.source.resolve("app.txt")));
            assertFalse(Files.exists(fixture.source.resolve("extra.txt")));
            assertEquals("original second\n", Files.readString(fixture.source.resolve("second.txt")));
        }
    }

    @Test
    void appliedPredecessorRequiresFreshTargetAndRecordsCombinedVersion() throws Exception {
        try (Fixture fixture = new Fixture()) {
            TaskWorkspace first = fixture.changedTask("app.txt", "first app\n");
            TaskWorkspace second = fixture.changedTask("second.txt", "second result\n");
            Map<String, Object> firstCandidate = fixture.accept(first);
            Map<String, Object> secondCandidate = fixture.accept(second);
            String secondId = str(secondCandidate, "id");
            Map<String, Object> oldRequest = adoption(secondCandidate, List.of("second.txt"));
            byte[] originalIndex = Files.readAllBytes(fixture.source.resolve(".git/index"));
            assertEquals(firstCandidate.get("targetSnapshot"), secondCandidate.get("targetSnapshot"));
            Map<String, Object> firstResult = fixture.queue.adopt(str(firstCandidate, "id"), adoption(firstCandidate, List.of("app.txt")));
            assertEquals("ADOPTED", firstResult.get("state"));
            fixture.reopen();

            Map<String, Object> preview = fixture.queue.preview(secondId);
            assertEquals("READY", preview.get("state"));
            assertTrue(bool(preview, "canSelect", false));
            assertEquals(List.of("second.txt"), strings(preview.get("adoptablePaths")));
            assertEquals(1, strings(preview.get("predecessorAttemptIds")).size());
            assertEquals(false, map(preview, "evidenceScope").get("originalVerificationAppliesToCurrentCombination"));
            assertEquals("REQUIRED", map(preview, "evidenceScope").get("revalidation"));
            Map<String, Object> currentTarget = map(firstResult, "target");
            assertEquals(currentTarget.get("snapshot"), preview.get("currentTarget"));
            assertEquals(preview.get("currentTarget"), map(preview, "candidate").get("targetSnapshot"));
            assertNotEquals(oldRequest.get("expectedTargetVersion"), currentTarget.get("version"));
            assertEquals(409, assertThrows(ApiException.class, () -> fixture.queue.adopt(secondId, oldRequest)).status());
            assertTrue(objects(fixture.queue.history(second.id()).get("attempts")).isEmpty());
            assertEquals("original second\n", Files.readString(fixture.source.resolve("second.txt")));

            Map<String, Object> adopted = fixture.queue.adopt(secondId, adoption(map(preview, "candidate"), List.of("second.txt")));
            String combinedVersion = fixture.runtime.fingerprint(fixture.source.toString());
            assertEquals("ADOPTED", adopted.get("state"));
            assertEquals("PASSED", adopted.get("revalidation"));
            assertEquals(combinedVersion, map(adopted, "target").get("version"));
            assertNotEquals(firstCandidate.get("acceptedVersion"), combinedVersion);
            assertNotEquals(secondCandidate.get("acceptedVersion"), combinedVersion);
            assertEquals("first app\n", Files.readString(fixture.source.resolve("app.txt")));
            assertEquals("second result\n", Files.readString(fixture.source.resolve("second.txt")));
            assertArrayEquals(originalIndex, Files.readAllBytes(fixture.source.resolve(".git/index")));
            fixture.reopen();
            assertEquals(secondCandidate.get("acceptanceRecord"), fixture.task(second).get("acceptanceRecord"));
            assertEquals(secondCandidate.get("acceptedVersion"), fixture.candidate(secondId).get("acceptedVersion"));
            assertEquals("PASSED", fixture.candidate(secondId).get("revalidation"));
            List<Map<String, Object>> attempts = objects(fixture.queue.history(second.id()).get("attempts"));
            assertEquals(1, attempts.size());
            assertEquals("APPLIED", attempts.getFirst().get("state"));
            assertEquals(currentTarget.get("snapshot"), attempts.getFirst().get("expectedTarget"));
            assertEquals(combinedVersion, map(attempts.getFirst(), "result").get("version"));
            assertFalse(str(attempts.getFirst(), "selectionDigest").isBlank());
        }
    }

    @Test
    void externalChangesAfterAppliedPredecessorKeepWaitingCandidateStale() throws Exception {
        try (Fixture fixture = new Fixture()) {
            TaskWorkspace first = fixture.changedTask("app.txt", "first app\n");
            TaskWorkspace second = fixture.changedTask("second.txt", "second result\n");
            Map<String, Object> firstCandidate = fixture.accept(first);
            Map<String, Object> secondCandidate = fixture.accept(second);
            String secondId = str(secondCandidate, "id");
            fixture.queue.adopt(str(firstCandidate, "id"), adoption(firstCandidate, List.of("app.txt")));
            Files.writeString(fixture.source.resolve("user.txt"), "external modification\n");

            Map<String, Object> preview = fixture.queue.preview(secondId);
            assertEquals("STALE", preview.get("state"));
            assertFalse(bool(preview, "canAdopt", true));
            assertEquals(409, assertThrows(ApiException.class,
                () -> fixture.queue.adopt(secondId, adoption(secondCandidate, List.of("second.txt")))).status());
            assertTrue(objects(fixture.queue.history(second.id()).get("attempts")).isEmpty());
            assertEquals("external modification\n", Files.readString(fixture.source.resolve("user.txt")));
            assertEquals("first app\n", Files.readString(fixture.source.resolve("app.txt")));
            assertEquals("original second\n", Files.readString(fixture.source.resolve("second.txt")));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"MISSING", "REPLACED"})
    void adoptionRequiresOriginalTaskCandidateLinkAfterPreview(String mutation) throws Exception {
        try (Fixture fixture = new Fixture()) {
            TaskWorkspace task = fixture.changedTask("app.txt", "candidate app\n");
            Map<String, Object> candidate = fixture.accept(task);
            String candidateId = str(candidate, "id");
            assertEquals(candidateId, fixture.task(task).get("repositoryIntegrationCandidateId"));
            assertTrue(bool(fixture.queue.preview(candidateId), "canSelect", false));
            fixture.store.editTask(task.id(), value -> {
                if ("MISSING".equals(mutation)) value.remove("repositoryIntegrationCandidateId");
                else value.put("repositoryIntegrationCandidateId", id());
            }, null, "");

            assertEquals(409, assertThrows(ApiException.class,
                () -> fixture.queue.adopt(candidateId, adoption(candidate, List.of("app.txt")))).status());
            assertFalse(bool(fixture.queue.preview(candidateId), "canAdopt", true));
            assertTrue(objects(fixture.queue.history(task.id()).get("attempts")).isEmpty());
            assertEquals(0, fixture.runtime.integrationCalls.get());
            assertEquals("original app\n", Files.readString(fixture.source.resolve("app.txt")));
        }
    }

    @Test
    void missingTaskCandidateLinkAfterWriteKeepsAttemptUnknown() throws Exception {
        try (Fixture fixture = new Fixture()) {
            TaskWorkspace task = fixture.changedTask("app.txt", "candidate app\n");
            Map<String, Object> candidate = fixture.accept(task);
            String candidateId = str(candidate, "id");
            fixture.runtime.afterApply = () -> fixture.store.editTask(task.id(),
                value -> value.remove("repositoryIntegrationCandidateId"), null, "");

            assertEquals(409, assertThrows(ApiException.class,
                () -> fixture.queue.adopt(candidateId, adoption(candidate, List.of("app.txt")))).status());
            assertEquals("candidate app\n", Files.readString(fixture.source.resolve("app.txt")));
            fixture.reopen();
            assertEquals("ADOPTION_UNKNOWN", fixture.candidate(candidateId).get("state"));
            List<Map<String, Object>> attempts = objects(fixture.queue.history(task.id()).get("attempts"));
            assertEquals(1, attempts.size());
            assertEquals("UNKNOWN", attempts.getFirst().get("state"));
            assertEquals(List.of("app.txt"), strings(attempts.getFirst().get("writtenPaths")));
            assertEquals(409, assertThrows(ApiException.class,
                () -> fixture.queue.adopt(candidateId, adoption(candidate, List.of("app.txt")))).status());
            assertEquals(0, fixture.runtime.integrationCalls.get());
        }
    }

    @Test
    void taskAcceptedAfterAppliedPredecessorLinksPredecessorChainAndAdoptsCleanly() throws Exception {
        try (Fixture fixture = new Fixture()) {
            TaskWorkspace first = fixture.changedTask("app.txt", "first app\n");
            TaskWorkspace second = fixture.changedTask("second.txt", "second result\n");
            Map<String, Object> firstCandidate = fixture.accept(first);
            Map<String, Object> firstResult = fixture.queue.adopt(str(firstCandidate, "id"), adoption(firstCandidate, List.of("app.txt")));
            assertEquals("ADOPTED", firstResult.get("state"));

            Map<String, Object> secondCandidate = fixture.accept(second);
            String secondId = str(secondCandidate, "id");
            assertEquals("PENDING", secondCandidate.get("state"));
            assertEquals(1, strings(secondCandidate.get("predecessorAttemptIds")).size());
            assertEquals("REQUIRED", secondCandidate.get("revalidation"));
            Map<String, Object> preview = fixture.queue.preview(secondId);
            assertEquals("READY", preview.get("state"));
            assertTrue(bool(preview, "canSelect", false));
            Map<String, Object> adopted = fixture.queue.adopt(secondId, adoption(map(preview, "candidate"), List.of("second.txt")));
            assertEquals("ADOPTED", adopted.get("state"));
            assertEquals("first app\n", Files.readString(fixture.source.resolve("app.txt")));
            assertEquals("second result\n", Files.readString(fixture.source.resolve("second.txt")));
        }
    }

    @Test
    void taskAcceptedAfterExternalChangeBlocksWhilePreservingCheckpointsAndFilePreview() throws Exception {
        try (Fixture fixture = new Fixture()) {
            TaskWorkspace task = fixture.changedTask("app.txt", "candidate app\n");
            Files.writeString(fixture.source.resolve("external.txt"), "edited outside queue\n");
            Map<String, Object> candidate = fixture.accept(task);
            assertEquals("BLOCKED", candidate.get("state"));
            assertEquals("TARGET_CHANGED_BEFORE_REGISTRATION", candidate.get("reason"));
            assertFalse(map(candidate, "baselineCheckpoint").isEmpty());
            assertFalse(map(candidate, "resultCheckpoint").isEmpty());
            Map<String, Object> filePreview = fixture.queue.filePreview(str(candidate, "id"), "app.txt");
            assertEquals("candidate app\n", str(map(filePreview, "after"), "text"));
        }
    }

    @Test
    void semanticWarningDetectsSameDirectoryPackageLockMismatchAndIgnoresOtherDirectory() throws Exception {
        try (Fixture fixture = new Fixture()) {
            Files.writeString(fixture.source.resolve("package.json"),
                "{\"name\":\"root\",\"version\":\"1.0.0\",\"dependencies\":{\"alpha\":\"^1.0.0\"}}\n");
            Files.writeString(fixture.source.resolve("package-lock.json"),
                "{\"name\":\"root\",\"lockfileVersion\":3,\"packages\":{\"\":{\"name\":\"root\",\"dependencies\":{\"alpha\":\"^1.0.0\"}}}}\n");
            Files.createDirectories(fixture.source.resolve("sub"));
            Files.writeString(fixture.source.resolve("sub/package.json"),
                "{\"name\":\"sub\",\"version\":\"1.0.0\",\"dependencies\":{\"alpha\":\"^1.0.0\"}}\n");
            git(fixture.source, "add", "package.json", "package-lock.json", "sub/package.json");
            git(fixture.source, "commit", "-m", "add package manifests");

            TaskWorkspace mismatched = fixture.changedTask("package.json",
                "{\"name\":\"root\",\"version\":\"1.0.0\",\"dependencies\":{\"alpha\":\"^2.0.0\"}}\n");
            Map<String, Object> candidate = fixture.accept(mismatched);
            Map<String, Object> preview = fixture.queue.preview(str(candidate, "id"));
            assertEquals("READY", preview.get("state"));
            assertEquals("CHECKED", map(preview, "semanticCoverage").get("status"));
            List<Map<String, Object>> warnings = objects(preview.get("semanticWarnings"));
            assertEquals(1, warnings.size());
            assertEquals("PACKAGE_LOCK_DEPENDENCY_MISMATCH", warnings.getFirst().get("kind"));
            assertEquals("./dependencies/alpha", warnings.getFirst().get("resource"));
            assertEquals("^2.0.0", warnings.getFirst().get("manifestSpec"));
            assertEquals("^1.0.0", warnings.getFirst().get("lockfileSpec"));

            TaskWorkspace otherDir = fixture.changedTask("sub/package.json",
                "{\"name\":\"sub\",\"version\":\"1.0.0\",\"dependencies\":{\"alpha\":\"^3.0.0\"}}\n");
            Map<String, Object> subCandidate = fixture.accept(otherDir);
            fixture.queue.skip(str(candidate, "id"), "Skip root manifest test candidate");
            Map<String, Object> subPreview = fixture.queue.preview(str(subCandidate, "id"));
            assertTrue(objects(subPreview.get("semanticWarnings")).isEmpty());
        }
    }

    @Test
    void onlySelectedConfigBlocksReachTheIndependentReview() throws Exception {
        try (Fixture fixture = new Fixture()) {
            String path = "config.json";
            String original = """
                {
                  "port": 80,
                  "active": true,
                  "legacy": "old value"
                }
                """;
            Files.writeString(fixture.source.resolve(path), original);
            git(fixture.source, "add", path);
            git(fixture.source, "commit", "-m", "configuration defaults");
            String firstChange = original.replace("80", "\"80\"");
            TaskWorkspace task = fixture.changedTask(path, firstChange.replace("legacy", "current"));
            String id = str(fixture.accept(task), "id");
            fixture.openValidationQueue();
            Map<String, Object> all = fixture.queue.preview(id);
            assertEquals(2, objects(all.get("semanticWarnings")).size());
            List<Map<String, Object>> blocks = objects(fixture.queue.filePreview(id, path).get("blocks"));
            assertEquals(2, blocks.size());
            Map<String, Object> input = obj("expectedTargetVersion", map(map(all, "currentTarget"), "source").get("version"),
                "paths", List.of(path), "blocks", List.of(obj("path", path, "ids", List.of(blocks.getFirst().get("id")))));
            Map<String, Object> preview = fixture.queue.selectionPreview(id, input);
            List<Map<String, Object>> warnings = objects(preview.get("semanticWarnings"));
            assertEquals(1, warnings.size());
            assertEquals("CONFIG_TYPE_CHANGED", warnings.getFirst().get("kind"));
            assertEquals(sha256(firstChange), warnings.getFirst().get("afterSha256"));
            assertFalse(warnings.toString().contains("old value"));
            input.put("selectionDigest", preview.get("selectionDigest"));
            Map<String, Object> start = fixture.queue.startValidation(id, input);
            fixture.reopen();
            Map<String, Object> validation = fixture.store.get("task", str(start, "taskId"));
            assertEquals(warnings, map(validation, "integrationValidation").get("semanticWarnings"));
            assertEquals(preview.get("semanticCoverage"), map(validation, "integrationValidation").get("semanticCoverage"));
            assertEquals(original, Files.readString(fixture.source.resolve(path)));
        }
    }

    @Test
    void partialApiSelectionBindsOnlyTheChosenOperationChangesToReview() throws Exception {
        try (Fixture fixture = new Fixture()) {
            String path = "openapi.json";
            String original = """
                {"openapi":"3.1.0","paths":{"/orders":{"post":{
                  "requestBody":{"content":{"application/json":{"schema":{"type":"number"}}}},
                  "operationId":"submit",
                  "responses":{"200":{"content":{"application/json":{"schema":{"type":"integer"}}}}}
                }}}}
                """;
            Files.writeString(fixture.source.resolve(path), original);
            git(fixture.source, "add", path);
            git(fixture.source, "commit", "-m", "order API");
            String request = original.replace("\"number\"", "\"integer\"");
            String result = request.replace("\"responses\":{\"200\"", "\"responses\":{\"201\"");
            String id = str(fixture.accept(fixture.changedTask(path, result)), "id");
            fixture.openValidationQueue();
            var all = fixture.queue.preview(id);
            assertEquals(List.of("OPENAPI_REQUEST_SCHEMA_CHANGED", "OPENAPI_RESPONSE_REMOVED"),
                objects(all.get("semanticWarnings")).stream().map(warning -> warning.get("kind")).toList());
            var blocks = objects(fixture.queue.filePreview(id, path).get("blocks"));
            assertEquals(2, blocks.size());
            var input = obj("expectedTargetVersion", map(map(all, "currentTarget"), "source").get("version"),
                "paths", List.of(path), "blocks", List.of(obj("path", path, "ids", List.of(blocks.getFirst().get("id")))));
            var preview = fixture.queue.selectionPreview(id, input);
            var warnings = objects(preview.get("semanticWarnings"));
            assertEquals(1, warnings.size());
            assertEquals("OPENAPI_REQUEST_SCHEMA_CHANGED", warnings.getFirst().get("kind"));
            assertEquals(sha256(request), warnings.getFirst().get("afterSha256"));
            input.put("selectionDigest", all.get("selectionDigest"));
            assertEquals(409, assertThrows(ApiException.class, () -> fixture.queue.startValidation(id, input)).status());
            input.put("selectionDigest", preview.get("selectionDigest"));
            var start = fixture.queue.startValidation(id, input);
            fixture.reopen();
            var validation = map(fixture.store.get("task", str(start, "taskId")), "integrationValidation");
            assertEquals(preview.get("selectionDigest"), validation.get("selectionDigest"));
            assertEquals(warnings, validation.get("semanticWarnings"));
            assertEquals(preview.get("semanticCoverage"), validation.get("semanticCoverage"));
            assertEquals(original, Files.readString(fixture.source.resolve(path)));
        }
    }

    @Test
    void partialMigrationUsesOnlySelectedSqlForReviewAndSurvivesRestart() throws Exception {
        try (Fixture fixture = new Fixture()) {
            String path = "db/migration/V5__orders.sql";
            String original = """
                CREATE TABLE orders (id int, buyer int);
                CREATE TABLE stores (id int);
                CREATE TABLE legacy (id int);
                """;
            Files.createDirectories(fixture.source.resolve("db/migration"));
            Files.writeString(fixture.source.resolve(path), original);
            git(fixture.source, "add", path);
            git(fixture.source, "commit", "-m", "order tables");
            String selected = original.replace("buyer int", "buyer int REFERENCES users(id)");
            String proposed = selected.replace("CREATE TABLE legacy (id int);", "DROP TABLE legacy;");
            String id = str(fixture.accept(fixture.changedTask(path, proposed)), "id");
            fixture.openValidationQueue();
            var all = fixture.queue.preview(id);
            var blocks = objects(fixture.queue.filePreview(id, path).get("blocks"));
            assertEquals(2, blocks.size());
            assertEquals(List.of("SQL_MIGRATION_REWRITTEN", "SQL_TABLE_DROPPED", "SQL_CONSTRAINT_ADDED"),
                objects(all.get("semanticWarnings")).stream().map(warning -> warning.get("kind")).toList());
            var input = obj("expectedTargetVersion", map(map(all, "currentTarget"), "source").get("version"),
                "paths", List.of(path), "blocks", List.of(obj("path", path, "ids", List.of(blocks.getFirst().get("id")))));
            var preview = fixture.queue.selectionPreview(id, input);
            var warnings = objects(preview.get("semanticWarnings"));
            assertEquals(List.of("SQL_MIGRATION_REWRITTEN", "SQL_CONSTRAINT_ADDED"),
                warnings.stream().map(warning -> warning.get("kind")).toList());
            assertEquals(path + " · orders.buyer · FOREIGN_KEY", warnings.getLast().get("resource"));
            assertEquals(sha256(selected), warnings.getLast().get("afterSha256"));
            assertEquals("CHECKED", map(preview, "semanticCoverage").get("status"));
            input.put("selectionDigest", all.get("selectionDigest"));
            assertEquals(409, assertThrows(ApiException.class, () -> fixture.queue.startValidation(id, input)).status());
            input.put("selectionDigest", preview.get("selectionDigest"));
            var start = fixture.queue.startValidation(id, input);
            fixture.reopen();
            var validation = map(fixture.store.get("task", str(start, "taskId")), "integrationValidation");
            assertEquals(preview.get("selectionDigest"), validation.get("selectionDigest"));
            assertEquals(warnings, validation.get("semanticWarnings"));
            assertEquals(preview.get("semanticCoverage"), validation.get("semanticCoverage"));
            assertEquals(original, Files.readString(fixture.source.resolve(path)));
        }
    }

    @Test
    void migrationNamesAreComparedAfterApplyingOnlySelectedChanges() throws Exception {
        try (Fixture fixture = new Fixture()) {
            String old = "db/migration/V01_02_00__products.sql";
            String next = "db/migration/V1.2__orders.sql";
            String other = "billing/db/migration/V1_2__invoices.sql";
            Files.createDirectories(fixture.source.resolve("db/migration"));
            Files.createDirectories(fixture.source.resolve("billing/db/migration"));
            Files.writeString(fixture.source.resolve(old), "CREATE TABLE products (id INT);\n");
            Files.writeString(fixture.source.resolve(other), "CREATE TABLE invoices (id INT);\n");
            git(fixture.source, "add", ".");
            git(fixture.source, "commit", "-m", "record module migrations");
            TaskWorkspace task = fixture.start(fixture.project, false);
            Files.delete(task.workspace().resolve(old));
            Files.writeString(task.workspace().resolve(next), "CREATE TABLE orders (id INT);\n");
            fixture.finish(task);
            Map<String, Object> candidate = fixture.accept(task);
            String id = str(candidate, "id");
            Map<String, Object> all = fixture.queue.preview(id);
            List<Map<String, Object>> warnings = objects(all.get("semanticWarnings"));
            assertEquals(1, warnings.size());
            assertEquals("SQL_MIGRATION_REMOVED", warnings.getFirst().get("kind"));
            Map<String, Object> input = adoption(candidate, List.of(next));
            input.remove("confirmReview");
            Map<String, Object> selected = fixture.queue.selectionPreview(id, input);
            assertEquals("CHECKED", map(selected, "semanticCoverage").get("status"));
            assertNotEquals(all.get("selectionDigest"), selected.get("selectionDigest"));
            warnings = objects(selected.get("semanticWarnings"));
            assertEquals(1, warnings.size());
            assertEquals("SQL_MIGRATION_VERSION_CONFLICT", warnings.getFirst().get("kind"));
            assertEquals("db/migration · V1.2", warnings.getFirst().get("resource"));
            assertEquals(old, warnings.getFirst().get("conflictingPath"));
            assertEquals(next, warnings.getFirst().get("path"));
            assertTrue(Files.exists(fixture.source.resolve(old)));
            assertFalse(Files.exists(fixture.source.resolve(next)));
        }
    }

    @Test
    void incompleteMigrationInventoryCannotReuseTheOriginalReviewSelection() throws Exception {
        try (Fixture fixture = new Fixture()) {
            String path = "db/migration/V2__orders.sql";
            TaskWorkspace task = fixture.start(fixture.project, false);
            Files.createDirectories(task.workspace().resolve("db/migration"));
            Files.writeString(task.workspace().resolve(path), "CREATE TABLE orders (id INT);\n");
            fixture.finish(task);
            Map<String, Object> candidate = fixture.accept(task);
            String id = str(candidate, "id");
            fixture.openValidationQueue();
            var checked = fixture.queue.preview(id);
            assertEquals("CHECKED", map(checked, "semanticCoverage").get("status"));
            Map<String, Object> input = adoption(candidate, List.of(path));
            input.remove("confirmReview");
            input.put("selectionDigest", checked.get("selectionDigest"));
            fixture.runtime.migrationIndexUnavailable = true;
            var incomplete = fixture.queue.preview(id);
            assertEquals(checked.get("currentTarget"), incomplete.get("currentTarget"));
            assertEquals("INSUFFICIENT_COVERAGE", map(incomplete, "semanticCoverage").get("status"));
            assertNotEquals(checked.get("selectionDigest"), incomplete.get("selectionDigest"));
            assertEquals(409, assertThrows(ApiException.class, () -> fixture.queue.startValidation(id, input)).status());
            assertTrue(fixture.store.list("dispatchAction").isEmpty());
            fixture.runtime.migrationIndexUnavailable = false;
            Map<String, Object> start = fixture.queue.startValidation(id, input);
            assertEquals("QUEUED", start.get("status"));
            fixture.queue.requireValidationCurrent(fixture.store.get("task", str(start, "taskId")));
            assertFalse(Files.exists(fixture.source.resolve(path)));
        }
    }

    @Test
    void partialSelectionUsesTargetLockfileAndBindsTheExactAdoption() throws Exception {
        try (Fixture fixture = new Fixture()) {
            String manifest = "{\"dependencies\":{\"alpha\":\"1\"}}";
            String lockfile = "{\"lockfileVersion\":3,\"packages\":{\"\":" + manifest + "}}";
            Files.writeString(fixture.source.resolve("package.json"), manifest);
            Files.writeString(fixture.source.resolve("package-lock.json"), lockfile);
            git(fixture.source, "add", ".");
            git(fixture.source, "commit", "-m", "paired versions");
            TaskWorkspace task = fixture.start(fixture.project, false);
            Files.writeString(task.workspace().resolve("package.json"), manifest.replace('1', '2'));
            Files.writeString(task.workspace().resolve("package-lock.json"), lockfile.replace('1', '2'));
            fixture.finish(task);
            Map<String, Object> candidate = fixture.accept(task);
            String candidateId = str(candidate, "id");
            Map<String, Object> all = fixture.queue.preview(candidateId);
            assertTrue(objects(all.get("semanticWarnings")).isEmpty());
            Map<String, Object> input = adoption(candidate, List.of("package.json"));
            input.remove("confirmReview");
            Map<String, Object> selected = fixture.queue.selectionPreview(candidateId, input);
            assertEquals(input.get("paths"), selected.get("selectedPaths"));
            assertNotEquals(all.get("selectionDigest"), selected.get("selectionDigest"));
            Map<String, Object> warning = objects(selected.get("semanticWarnings")).getFirst();
            assertEquals("1", warning.get("lockfileSpec"));
            assertEquals("2", warning.get("manifestSpec"));
            assertEquals(sha256(lockfile), warning.get("lockfileSha256"));
            input.put("paths", List.of("package.json", "package-lock.json"));
            assertEquals(all.get("selectionDigest"), fixture.queue.selectionPreview(candidateId, input).get("selectionDigest"));
            input.put("paths", List.of("package.json"));
            input.put("confirmReview", true);
            input.put("selectionDigest", all.get("selectionDigest"));
            assertEquals(409, assertThrows(ApiException.class, () -> fixture.queue.adopt(candidateId, input)).status());
            assertEquals(manifest, Files.readString(fixture.source.resolve("package.json")));
            assertTrue(objects(fixture.queue.history(task.id()).get("attempts")).isEmpty());
            input.put("selectionDigest", selected.get("selectionDigest"));
            Map<String, Object> receipt = fixture.queue.adopt(candidateId, input);
            assertEquals("PARTIALLY_ADOPTED", receipt.get("state"));
            assertEquals(selected.get("semanticWarnings"), receipt.get("semanticWarnings"));
            assertEquals(selected.get("semanticCoverage"), receipt.get("semanticCoverage"));
            assertEquals(lockfile, Files.readString(fixture.source.resolve("package-lock.json")));
            Map<String, Object> attempt = objects(fixture.queue.history(task.id()).get("attempts")).getFirst();
            assertEquals(selected.get("selectionDigest"), attempt.get("selectionDigest"));
            assertEquals(selected.get("semanticWarnings"), attempt.get("semanticWarnings"));
            assertTrue(objects(fixture.queue.preview(candidateId).get("semanticWarnings")).isEmpty());
        }
    }

    @Test
    void differentStartRefReportsFileConflictsAndAllowsIndependentPartialAdoption() throws Exception {
        try (Fixture fixture = new Fixture()) {
            git(fixture.source, "switch", "-c", "alternate-baseline");
            Files.writeString(fixture.source.resolve("app.txt"), "different branch baseline\n");
            git(fixture.source, "add", "app.txt");
            git(fixture.source, "commit", "-m", "alternate baseline for integration");
            git(fixture.source, "switch", "main");
            TaskWorkspace task = fixture.start(fixture.project, false, "refs/heads/alternate-baseline");
            assertEquals("different branch baseline\n", Files.readString(task.workspace().resolve("app.txt")));
            Files.writeString(task.workspace().resolve("app.txt"), "result on different baseline\n");
            Files.writeString(task.workspace().resolve("second.txt"), "independent second result\n");
            fixture.finish(task);
            Map<String, Object> candidate = fixture.accept(task);
            Map<String, Object> before = fixture.runtime.integrationSnapshot(fixture.source.toString());
            byte[] index = Files.readAllBytes(fixture.source.resolve(".git/index"));

            Map<String, Object> preview = fixture.queue.preview(str(candidate, "id"));

            assertTrue(bool(preview, "canSelect", false));
            assertTrue(objects(preview.get("conflicts")).isEmpty());
            assertEquals(List.of("second.txt"), strings(preview.get("adoptablePaths")));
            List<Map<String, Object>> fileConflicts = objects(preview.get("fileConflicts"));
            assertEquals(List.of("app.txt"), fileConflicts.stream().map(item -> str(item, "path")).toList());
            assertTrue(fileConflicts.stream().allMatch(item -> !str(item, "reason").isBlank()));
            assertEquals(409, assertThrows(ApiException.class, () -> fixture.queue.adopt(str(candidate, "id"), adoption(candidate, List.of("app.txt")))).status());
            assertEquals(before, fixture.runtime.integrationSnapshot(fixture.source.toString()));
            assertTrue(fixture.store.list("repositoryIntegrationAttempt").isEmpty());
            assertEquals("PENDING", fixture.candidate(str(candidate, "id")).get("state"));

            Map<String, Object> partial = fixture.queue.adopt(str(candidate, "id"), adoption(candidate, List.of("second.txt")));

            assertEquals("PARTIALLY_ADOPTED", partial.get("state"));
            assertEquals("original app\n", Files.readString(fixture.source.resolve("app.txt")));
            assertEquals("independent second result\n", Files.readString(fixture.source.resolve("second.txt")));
            assertArrayEquals(index, Files.readAllBytes(fixture.source.resolve(".git/index")));
            Map<String, Object> remaining = fixture.candidate(str(candidate, "id"));
            assertEquals(List.of("second.txt"), strings(remaining.get("adoptedPaths")));
            assertEquals(List.of("app.txt"), strings(remaining.get("remainingPaths")));
            Map<String, Object> remainingPreview = fixture.queue.preview(str(candidate, "id"));
            assertFalse(bool(remainingPreview, "canAdopt", true));
            assertTrue(strings(remainingPreview.get("adoptablePaths")).isEmpty());
            assertEquals(List.of("app.txt"), objects(remainingPreview.get("fileConflicts")).stream().map(item -> str(item, "path")).toList());
            Map<String, Object> afterPartial = fixture.runtime.integrationSnapshot(fixture.source.toString());
            int calls = fixture.runtime.integrationCalls.get();
            assertEquals(409, assertThrows(ApiException.class, () -> fixture.queue.adopt(str(candidate, "id"), adoption(remaining, List.of("app.txt")))).status());
            assertEquals(afterPartial, fixture.runtime.integrationSnapshot(fixture.source.toString()));
            assertEquals(calls, fixture.runtime.integrationCalls.get());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"app.txt", "second.txt"})
    void failedSnapshotDoesNotAdvanceOrExpireAPendingSuccessor(String path) throws Exception {
        try (Fixture fixture = new Fixture()) {
            TaskWorkspace first = fixture.changedTask("app.txt", "first result\n");
            TaskWorkspace second = fixture.changedTask(path, "second result\n");
            Map<String, Object> head = fixture.accept(first);
            Map<String, Object> successor = fixture.accept(second);
            String id = str(successor, "id");
            fixture.queue.adopt(str(head, "id"), adoption(head, List.of("app.txt")));
            for (int read : List.of(1, 2)) {
                fixture.runtime.failSnapshotRead = read;
                ApiException error = assertThrows(ApiException.class, () -> fixture.queue.preview(id));
                assertEquals(409, error.status());
                assertTrue(error.getMessage().contains("重新预览"));
                assertEquals(successor, fixture.candidate(id));
                assertTrue(objects(fixture.queue.history(second.id()).get("attempts")).isEmpty());
            }
            fixture.reopen();
            Map<String, Object> retry = fixture.queue.preview(id);
            assertEquals(path.equals("app.txt") ? "STALE" : "READY", retry.get("state"));
            assertFalse(bool(retry, "canAdopt", true));
            assertEquals("first result\n", Files.readString(fixture.source.resolve("app.txt")));
            assertEquals("original second\n", Files.readString(fixture.source.resolve("second.txt")));
        }
    }

    @Test
    void previewPersistsStaleWhenTargetChanges() throws Exception {
        try (Fixture fixture = new Fixture()) {
            TaskWorkspace task = fixture.changedTask("app.txt", "agent app\n");
            Map<String, Object> candidate = fixture.accept(task);
            Files.writeString(fixture.source.resolve("second.txt"), "user changed target\n");

            Map<String, Object> preview = fixture.queue.preview(str(candidate, "id"));

            assertEquals("STALE", preview.get("state"));
            assertFalse(bool(preview, "canAdopt", true));
            assertFalse(objects(preview.get("conflicts")).isEmpty());
            assertEquals("STALE", fixture.candidate(str(candidate, "id")).get("state"));
            assertEquals(409, assertThrows(ApiException.class, () -> fixture.queue.adopt(str(candidate, "id"), adoption(candidate, List.of("app.txt")))).status());
            assertEquals("original app\n", Files.readString(fixture.source.resolve("app.txt")));
            assertEquals("user changed target\n", Files.readString(fixture.source.resolve("second.txt")));
            assertEquals(0, fixture.runtime.integrationCalls.get());
        }
    }

    @Test
    void revokedBindingPreventsOriginalRepositoryWrites() throws Exception {
        try (Fixture fixture = new Fixture()) {
            TaskWorkspace task = fixture.changedTask("app.txt", "agent app\n");
            Map<String, Object> candidate = fixture.accept(task);
            Map<String, Object> binding = fixture.store.get("repositoryBinding", str(fixture.project, "repositoryBindingId"));
            binding.put("enabled", false);
            fixture.store.put("repositoryBinding", binding);

            assertEquals(409, assertThrows(ApiException.class, () -> fixture.queue.adopt(str(candidate, "id"), adoption(candidate, List.of("app.txt")))).status());

            assertEquals("STALE", fixture.candidate(str(candidate, "id")).get("state"));
            assertEquals("original app\n", Files.readString(fixture.source.resolve("app.txt")));
            assertEquals(0, fixture.runtime.integrationCalls.get());
        }
    }

    @Test
    void filePreviewReadsOriginalCheckpointTextAndHashesAfterWorkspacesChange() throws Exception {
        try (Fixture fixture = new Fixture()) {
            TaskWorkspace task = fixture.start(fixture.project, false);
            String resultText = "任务已验收的完整内容\n";
            Files.writeString(task.workspace().resolve("app.txt"), resultText);
            Files.writeString(task.workspace().resolve("added.txt"), "新增文件内容\n");
            Files.write(task.workspace().resolve("binary.dat"), new byte[] {0, -1, 13, 10});
            Files.delete(task.workspace().resolve("second.txt"));
            fixture.finish(task);
            Map<String, Object> candidate = fixture.accept(task);
            Files.writeString(task.workspace().resolve("app.txt"), "later isolated workspace change\n");
            Files.writeString(fixture.source.resolve("app.txt"), "later user target change\n");

            Map<String, Object> preview = fixture.queue.filePreview(str(candidate, "id"), "app.txt");

            assertEquals(candidate.get("id"), preview.get("candidateId"));
            assertEquals("app.txt", preview.get("path"));
            assertEquals("UTF8_TEXT", map(preview, "before").get("format"));
            assertEquals("original app\n", map(preview, "before").get("text"));
            assertEquals(sha256("original app\n"), map(preview, "before").get("sha256"));
            assertEquals("UTF8_TEXT", map(preview, "after").get("format"));
            assertEquals(resultText, map(preview, "after").get("text"));
            assertEquals(sha256(resultText), map(preview, "after").get("sha256"));
            Map<String, Object> added = fixture.queue.filePreview(str(candidate, "id"), "added.txt");
            assertEquals("ABSENT", map(added, "before").get("format"));
            assertEquals("新增文件内容\n", map(added, "after").get("text"));
            Map<String, Object> deleted = fixture.queue.filePreview(str(candidate, "id"), "second.txt");
            assertEquals("original second\n", map(deleted, "before").get("text"));
            assertEquals("ABSENT", map(deleted, "after").get("format"));
            Map<String, Object> binary = fixture.queue.filePreview(str(candidate, "id"), "binary.dat");
            assertEquals("BINARY", map(binary, "after").get("format"));
            assertFalse(map(binary, "after").containsKey("text"));
            assertEquals(404, assertThrows(ApiException.class, () -> fixture.queue.filePreview(str(candidate, "id"), "../app.txt")).status());
            assertEquals("later user target change\n", Files.readString(fixture.source.resolve("app.txt")));
            assertEquals(0, fixture.runtime.integrationCalls.get());
        }
    }

    @Test
    void interruptedRealWriteRetainsProgressAndBlocksLaterCandidateAfterRestart() throws Exception {
        try (Fixture fixture = new Fixture()) {
            TaskWorkspace first = fixture.start(fixture.project, false);
            Files.writeString(first.workspace().resolve("app.txt"), "partially written app\n");
            Files.writeString(first.workspace().resolve("second.txt"), "unwritten second\n");
            fixture.finish(first);
            Map<String, Object> candidate = fixture.accept(first);
            TaskWorkspace later = fixture.changedTask("second.txt", "later result\n");
            Map<String, Object> laterCandidate = fixture.accept(later);
            fixture.runtime.failAfterFirstWrite = true;

            assertEquals(409, assertThrows(ApiException.class, () -> fixture.queue.adopt(str(candidate, "id"), adoption(candidate, List.of("app.txt", "second.txt")))).status());

            assertEquals("ADOPTION_UNKNOWN", fixture.candidate(str(candidate, "id")).get("state"));
            assertEquals("partially written app\n", Files.readString(fixture.source.resolve("app.txt")));
            assertEquals("original second\n", Files.readString(fixture.source.resolve("second.txt")));
            Map<String, Object> attempt = fixture.store.list("repositoryIntegrationAttempt").getFirst();
            assertEquals("UNKNOWN", attempt.get("state"));
            assertEquals(List.of("app.txt"), strings(attempt.get("attemptedPaths")));
            assertEquals(List.of("app.txt"), strings(attempt.get("writtenPaths")));
            fixture.reopen();

            assertEquals("ADOPTION_UNKNOWN", fixture.candidate(str(candidate, "id")).get("state"));
            assertEquals(0, fixture.runtime.integrationCalls.get());
            Map<String, Object> preview = fixture.queue.preview(str(laterCandidate, "id"));
            assertEquals(candidate.get("id"), preview.get("blockerCandidateId"));
            assertFalse(bool(preview, "canAdopt", true));
            assertEquals(409, assertThrows(ApiException.class, () -> fixture.queue.skip(str(candidate, "id"), "cannot discard unknown effects")).status());
            assertEquals(409, assertThrows(ApiException.class, () -> fixture.queue.adopt(str(candidate, "id"), adoption(candidate, List.of("second.txt")))).status());
            assertEquals(0, fixture.runtime.integrationCalls.get());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"BINDING_REVOKED", "TARGET_CHANGED"})
    void mutationAfterRuntimeReturnsKeepsAttemptUnknownAndHeadBlocked(String mutation) throws Exception {
        try (Fixture fixture = new Fixture()) {
            TaskWorkspace first = fixture.changedTask("app.txt", "written before final receipt\n");
            Map<String, Object> candidate = fixture.accept(first);
            TaskWorkspace later = fixture.changedTask("second.txt", "later queued result\n");
            Map<String, Object> laterCandidate = fixture.accept(later);
            fixture.runtime.afterApply = () -> {
                if ("BINDING_REVOKED".equals(mutation)) {
                    Map<String, Object> binding = fixture.store.get("repositoryBinding", str(fixture.project, "repositoryBindingId"));
                    binding.put("enabled", false);
                    fixture.store.put("repositoryBinding", binding);
                } else {
                    try {
                        Files.writeString(fixture.source.resolve("second.txt"), "user changed after runtime return\n");
                    } catch (IOException exception) {
                        throw new UncheckedIOException(exception);
                    }
                }
            };

            assertEquals(409, assertThrows(ApiException.class, () -> fixture.queue.adopt(str(candidate, "id"), adoption(candidate, List.of("app.txt")))).status());

            assertEquals("written before final receipt\n", Files.readString(fixture.source.resolve("app.txt")));
            assertEquals("BINDING_REVOKED".equals(mutation) ? "original second\n" : "user changed after runtime return\n", Files.readString(fixture.source.resolve("second.txt")));
            assertEquals("ADOPTION_UNKNOWN", fixture.candidate(str(candidate, "id")).get("state"));
            Map<String, Object> attempt = fixture.store.list("repositoryIntegrationAttempt").getFirst();
            assertEquals("UNKNOWN", attempt.get("state"));
            assertEquals(List.of("app.txt"), strings(attempt.get("attemptedPaths")));
            assertEquals(List.of("app.txt"), strings(attempt.get("writtenPaths")));
            assertEquals(1, fixture.runtime.integrationCalls.get());
            fixture.reopen();

            assertEquals("ADOPTION_UNKNOWN", fixture.candidate(str(candidate, "id")).get("state"));
            assertEquals("UNKNOWN", fixture.store.get("repositoryIntegrationAttempt", str(attempt, "id")).get("state"));
            Map<String, Object> preview = fixture.queue.preview(str(laterCandidate, "id"));
            assertEquals(candidate.get("id"), preview.get("blockerCandidateId"));
            assertFalse(bool(preview, "canAdopt", true));
            assertEquals(409, assertThrows(ApiException.class, () -> fixture.queue.adopt(str(laterCandidate, "id"), adoption(laterCandidate, List.of("second.txt")))).status());
            assertEquals(0, fixture.runtime.integrationCalls.get());
        }
    }

    @Test
    void restartConvertsUnfinishedIntentToUnknownWithoutReplaying() throws Exception {
        try (Fixture fixture = new Fixture()) {
            TaskWorkspace task = fixture.changedTask("app.txt", "agent app\n");
            Map<String, Object> candidate = fixture.accept(task);
            Map<String, Object> attempt = obj("id", id(), "candidateId", candidate.get("id"), "taskId", task.id(),
                "queueKey", candidate.get("queueKey"), "state", "ADOPTING", "createdAt", now(),
                "attemptedPaths", List.of("app.txt"), "writtenPaths", List.of(), "ownerCoreSessionId", fixture.store.coreSessionId());
            candidate.putAll(obj("state", "ADOPTING", "activeAttemptId", attempt.get("id")));
            fixture.store.commitRecords(Map.of("repositoryIntegrationCandidate", List.of(candidate), "repositoryIntegrationAttempt", List.of(attempt)), task.id(), null, "");

            fixture.reopen();

            assertEquals("ADOPTION_UNKNOWN", fixture.candidate(str(candidate, "id")).get("state"));
            assertEquals("UNKNOWN", fixture.store.get("repositoryIntegrationAttempt", str(attempt, "id")).get("state"));
            assertEquals("original app\n", Files.readString(fixture.source.resolve("app.txt")));
            assertEquals(0, fixture.runtime.integrationCalls.get());
        }
    }

    @Test
    void manualReconciliationRequiresCurrentSnapshotAndClosesUnknownWithoutWriting() throws Exception {
        try (Fixture fixture = new Fixture()) {
            TaskWorkspace first = fixture.changedTask("app.txt", "unconfirmed first result\n");
            Map<String, Object> candidate = fixture.accept(first);
            TaskWorkspace later = fixture.changedTask("second.txt", "later result\n");
            Map<String, Object> laterCandidate = fixture.accept(later);
            Map<String, Object> attempt = obj("id", id(), "candidateId", candidate.get("id"), "taskId", first.id(),
                "queueKey", candidate.get("queueKey"), "state", "ADOPTING", "createdAt", now(),
                "attemptedPaths", List.of("app.txt"), "writtenPaths", List.of(), "ownerCoreSessionId", fixture.store.coreSessionId());
            candidate.putAll(obj("state", "ADOPTING", "activeAttemptId", attempt.get("id")));
            fixture.store.commitRecords(Map.of("repositoryIntegrationCandidate", List.of(candidate), "repositoryIntegrationAttempt", List.of(attempt)), first.id(), null, "");
            fixture.reopen();
            Map<String, Object> binding = fixture.store.get("repositoryBinding", str(candidate, "repositoryBindingId"));
            Map<String, Object> preview = fixture.queue.reconciliationPreview(str(candidate, "id"), str(binding, "id"));
            Map<String, Object> input = reconciliationInput(candidate, binding, preview,
                "All original paths were checked; leave the remaining result unapplied");
            assertEquals("CLOSE_REMAINING_WITHOUT_WRITING", preview.get("resolution"));
            assertEquals(candidate.get("id"), fixture.queue.preview(str(laterCandidate, "id")).get("blockerCandidateId"));
            Map<String, Object> missingNote = obj("bindingId", binding.get("id"), "expectedBindingVersion", binding.get("version"),
                "expectedAttemptId", attempt.get("id"), "expectedTargetSnapshot", preview.get("currentTarget"), "filesChecked", true);
            assertEquals(400, assertThrows(ApiException.class, () -> fixture.queue.reconcile(str(candidate, "id"), missingNote)).status());
            for (String field : List.of("bindingId", "expectedBindingVersion")) {
                Map<String, Object> missingBindingField = obj();
                missingBindingField.putAll(input);
                missingBindingField.remove(field);
                assertEquals(400, assertThrows(ApiException.class, () -> fixture.queue.reconcile(str(candidate, "id"), missingBindingField)).status());
            }
            for (Object invalidVersion : List.of(0, -1, 1.5, "1")) {
                Map<String, Object> invalidBindingVersion = obj();
                invalidBindingVersion.putAll(input);
                invalidBindingVersion.put("expectedBindingVersion", invalidVersion);
                assertEquals(400, assertThrows(ApiException.class, () -> fixture.queue.reconcile(str(candidate, "id"), invalidBindingVersion)).status());
            }
            input.put("filesChecked", "true");
            assertEquals(400, assertThrows(ApiException.class, () -> fixture.queue.reconcile(str(candidate, "id"), input)).status());
            input.put("filesChecked", true);
            input.put("expectedAttemptId", id());
            assertEquals(409, assertThrows(ApiException.class, () -> fixture.queue.reconcile(str(candidate, "id"), input)).status());
            input.put("expectedAttemptId", attempt.get("id"));
            Files.writeString(fixture.source.resolve("second.txt"), "user changed after inspection\n");
            assertEquals(409, assertThrows(ApiException.class, () -> fixture.queue.reconcile(str(candidate, "id"), input)).status());
            assertEquals("ADOPTION_UNKNOWN", fixture.candidate(str(candidate, "id")).get("state"));
            Files.writeString(fixture.source.resolve("second.txt"), "original second\n");
            input.put("expectedTargetSnapshot", fixture.queue.reconciliationPreview(str(candidate, "id"), str(binding, "id")).get("currentTarget"));
            Map<String, Object> before = fixture.runtime.integrationSnapshot(fixture.source.toString());

            Map<String, Object> resolution = fixture.queue.reconcile(str(candidate, "id"), input);

            assertEquals("SKIPPED", resolution.get("state"));
            assertEquals(false, resolution.get("filesWritten"));
            assertEquals("RECONCILED", map(resolution, "attempt").get("state"));
            assertEquals("USER", map(map(resolution, "attempt"), "reconciliation").get("actor"));
            assertEquals(before, fixture.runtime.integrationSnapshot(fixture.source.toString()));
            assertEquals("original app\n", Files.readString(fixture.source.resolve("app.txt")));
            assertEquals(0, fixture.runtime.integrationCalls.get());
            assertEquals("", fixture.queue.preview(str(laterCandidate, "id")).get("blockerCandidateId"));
            assertTrue(bool(fixture.queue.preview(str(laterCandidate, "id")), "canSelect", false));
            assertEquals(409, assertThrows(ApiException.class, () -> fixture.queue.reconcile(str(candidate, "id"), input)).status());
        }
    }

    private String sha256(String text) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
    }

    private List<String> paths(Map<String, Object> candidate) {
        return objects(candidate.get("changedPaths")).stream().map(item -> str(item, "path")).toList();
    }

    private Map<String, Object> adoption(Map<String, Object> candidate, List<String> paths) {
        return obj("expectedTargetVersion", map(map(candidate, "targetSnapshot"), "source").get("version"), "paths", paths, "confirmReview", true);
    }

    private Map<String, Object> reconciliationInput(Map<String, Object> candidate, Map<String, Object> binding,
            Map<String, Object> preview, String note) {
        return obj("bindingId", binding.get("id"), "expectedBindingVersion", binding.get("version"),
            "expectedAttemptId", candidate.get("activeAttemptId"), "expectedTargetSnapshot", preview.get("currentTarget"),
            "filesChecked", true, "note", note);
    }

    private record TaskWorkspace(String id, Path workspace, String initialCheckpointId) { }

    private final class Fixture implements AutoCloseable {
        Path source = Files.createDirectories(directory.resolve("中文 integration source")).toRealPath();
        final Path data = directory.resolve("data");
        Map<String, Object> project;
        ExecutionStore store;
        FaultRuntime runtime;
        WorkbenchCatalog catalog;
        CheckpointLedger checkpoints;
        RepositoryIntegrationQueue queue;

        Fixture() throws Exception {
            initializeSource();
            open();
            project = catalog.importProject(obj("name", "integration source", "path", source.toString()));
        }

        void initializeSource() throws Exception {
            git(source, "init", "--initial-branch=main");
            git(source, "config", "user.name", "Integration Fixture");
            git(source, "config", "user.email", "integration@example.invalid");
            Files.writeString(source.resolve(".gitattributes"), "* text eol=lf\n");
            Files.writeString(source.resolve("app.txt"), "original app\n");
            Files.writeString(source.resolve("second.txt"), "original second\n");
            git(source, "add", ".");
            git(source, "commit", "-m", "original integration fixture");
        }

        void open() throws Exception {
            store = new ExecutionStore(mapper, data.toString());
            runtime = new FaultRuntime(data);
            catalog = new WorkbenchCatalog(store, runtime, new PlanValidator());
            checkpoints = new CheckpointLedger(store, catalog, runtime);
            // 文件写入故障测试只替换独立复审结果，真实验证、版本及原件由 ReviewFilesIntegrationTest 覆盖。
            var validations = spy(validationService());
            doReturn(obj("validationTaskId", "fixture-validation")).when(validations).approval(anyMap(), anyMap(), anyMap());
            doNothing().when(validations).requireResult(anyMap(), anyMap(), anyMap(), anyMap(), anyMap());
            queue = new RepositoryIntegrationQueue(store, runtime, catalog.nodes(), validations);
            queue.recover();
        }

        private RepositoryIntegrationValidation validationService() {
            return new RepositoryIntegrationValidation(store, runtime, catalog, new TaskDispatchQueue(store),
                task -> { throw new AssertionError("No completed Worker execution in this fixture"); });
        }

        void openValidationQueue() {
            queue = new RepositoryIntegrationQueue(store, runtime, catalog.nodes(), validationService());
        }

        void reopen() throws Exception {
            store.close();
            open();
        }

        TaskWorkspace start(Map<String, Object> selectedProject, boolean includeChanges) throws Exception {
            return start(selectedProject, includeChanges, "HEAD");
        }

        TaskWorkspace start(Map<String, Object> selectedProject, boolean includeChanges, String ref) throws Exception {
            String taskId = id();
            Map<String, Object> execution = catalog.nodes().snapshot(str(selectedProject, "id"),
                obj("repositoryBindingId", selectedProject.get("repositoryBindingId")), 1);
            String sourcePath = str(execution, "sourcePath");
            Map<String, Object> selection = runtime.selectWorkspace(sourcePath, obj("strategy", "CLONE", "ref", ref), includeChanges, 1);
            Map<String, Object> task = obj("id", taskId, "projectId", selectedProject.get("id"), "title", "integration task", "goal", "integration " + taskId,
                "state", "RUNNING", "execution", execution, "taskExecutionId", id(), "dispatchActionId", id(), "workspaceSelection", selection,
                "contract", obj("id", id(), "version", 1, "confirmed", true, "commands", List.of("node verify.mjs")),
                "context", List.of(), "plan", List.of(), "evidence", List.of(), "budget", obj("maxCalls", 4, "usedCalls", 0), "createdAt", now(), "updatedAt", now());
            task.putAll(runtime.prepareSelected(sourcePath, taskId, includeChanges, selection));
            store.createTask(task);
            Map<String, Object> baseline = checkpoints.capture(taskId, "WORKSPACE_READY", "prepare", "");
            assertEquals("READY", baseline.get("status"));
            return new TaskWorkspace(taskId, Path.of(str(task, "workspace")), str(baseline, "id"));
        }

        TaskWorkspace changedTask(String path, String content) throws Exception {
            TaskWorkspace task = start(project, false);
            Files.writeString(task.workspace().resolve(path), content);
            finish(task);
            return task;
        }

        void finish(TaskWorkspace task) {
            store.editTask(task.id(), value -> value.putAll(obj("state", "AWAITING_ACCEPTANCE", "version", runtime.fingerprint(task.workspace().toString()))), null, "");
            assertEquals("READY", checkpoints.capture(task.id(), "EXECUTION_END", "delivery", "").get("status"));
        }

        Map<String, Object> accept(TaskWorkspace task) {
            synchronized (store) {
                Map<String, Object> accepted = task(task);
                accepted.putAll(obj("state", "COMPLETED", "acceptedAt", now(), "acceptanceRecord", obj("id", id(), "version", accepted.get("version"),
                    "contractId", map(accepted, "contract").get("id"), "contractVersion", 1, "actor", "USER", "createdAt", now())));
                Map<String, List<Map<String, Object>>> records = queue.acceptanceRecords(accepted);
                records.put("task", List.of(accepted));
                store.commitRecords(records, task.id(), "ACCEPTED", "User accepted the fixed result and queued its candidate");
                return candidate(str(accepted, "repositoryIntegrationCandidateId"));
            }
        }

        void interruptUnfinishedIntent(TaskWorkspace task, Map<String, Object> candidate) throws Exception {
            Map<String, Object> attempt = obj("id", id(), "candidateId", candidate.get("id"), "taskId", task.id(),
                "queueKey", candidate.get("queueKey"), "state", "ADOPTING", "createdAt", now(),
                "attemptedPaths", List.of("app.txt"), "writtenPaths", List.of(), "ownerCoreSessionId", store.coreSessionId());
            candidate.putAll(obj("state", "ADOPTING", "activeAttemptId", attempt.get("id")));
            store.commitRecords(Map.of("repositoryIntegrationCandidate", List.of(candidate), "repositoryIntegrationAttempt", List.of(attempt)), task.id(), null, "");
            reopen();
            assertEquals("ADOPTION_UNKNOWN", candidate(str(candidate, "id")).get("state"));
        }

        Map<String, Object> task(TaskWorkspace task) { return store.get("task", task.id()); }

        Map<String, Object> candidate(String candidateId) { return store.get("repositoryIntegrationCandidate", candidateId); }

        @Override
        public void close() throws Exception { store.close(); }
    }

    private final class FaultRuntime extends WorkspaceRuntime {
        final AtomicInteger integrationCalls = new AtomicInteger();
        int failSnapshotRead;
        boolean migrationIndexUnavailable;
        boolean failAfterFirstWrite;
        Runnable afterApply = () -> { };

        FaultRuntime(Path data) { super(mapper, data.toString()); }

        @Override
        public Map<String, Object> integrationSnapshot(String path) {
            if (failSnapshotRead > 0 && --failSnapshotRead == 0) throw new IllegalArgumentException("Git temporarily unavailable");
            return super.integrationSnapshot(path);
        }

        @Override
        public List<String> integrationSqlFiles(String projectPath, Set<String> directories) {
            if (migrationIndexUnavailable) throw new IllegalStateException("Cannot read migration list");
            return super.integrationSqlFiles(projectPath, directories);
        }

        @Override
        public Map<String, Object> applyIntegrationFiles(String source, List<Map<String, Object>> changes, List<String> paths,
                Map<String, Object> expected, Consumer<Map<String, Object>> progress) {
            integrationCalls.incrementAndGet();
            Map<String, Object> result = super.applyIntegrationFiles(source, changes, paths, expected, value -> {
                progress.accept(value);
                if (failAfterFirstWrite && !strings(value.get("writtenPaths")).isEmpty()) throw new IllegalStateException("Controlled interruption after first actual file write");
            });
            afterApply.run();
            return result;
        }
    }

    private String git(Path workingDirectory, String... arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of("git", "--no-optional-locks", "-c", "core.hooksPath=/dev/null", "-c", "core.autocrlf=false"));
        command.addAll(List.of(arguments));
        Process process = new ProcessBuilder(command).directory(workingDirectory.toFile()).redirectErrorStream(true).start();
        process.getOutputStream().close();
        if (!process.waitFor(20, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            process.waitFor(5, TimeUnit.SECONDS);
            throw new IllegalStateException("Integration fixture Git timed out");
        }
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, process.exitValue(), output);
        return output;
    }
}
