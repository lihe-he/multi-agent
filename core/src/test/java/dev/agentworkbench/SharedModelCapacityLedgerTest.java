package dev.agentworkbench;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.ResourceManager.LeaseSnapshot;
import dev.agentworkbench.ResourceManager.ResourceOwner;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static dev.agentworkbench.Json.map;
import static dev.agentworkbench.Json.num;
import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.Json.objects;
import static dev.agentworkbench.Json.str;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SharedModelCapacityLedgerTest {
    @TempDir Path directory;
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void actualEquivalentEndpointsShareOneCapacityKeyWithoutLocalIdsLabelsOrCredentials() {
        String key = SharedModelCapacityLedger.capacityKey(route("https://EXAMPLE.test:443/v1/", "Model-A"));
        assertEquals(key, SharedModelCapacityLedger.capacityKey(route("https://example.test/v1", "Model-A")));
        Map<String, Object> anotherLocalRoute = route("https://example.test/v1/chat/completions", "Model-A");
        anotherLocalRoute.putAll(obj("id", "other-local-route", "provider", "other label", "apiKey", "secret-not-persisted"));
        assertEquals(key, SharedModelCapacityLedger.capacityKey(anotherLocalRoute));
        assertNotEquals(key, SharedModelCapacityLedger.capacityKey(route("https://example.test/v1", "model-a")));
        assertNotEquals(key, SharedModelCapacityLedger.capacityKey(route("https://other.test/v1", "Model-A")));
        assertEquals(SharedModelCapacityLedger.capacityKey(route("http://LOCALHOST:80/v1", "fixture")),
            SharedModelCapacityLedger.capacityKey(route("http://localhost/v1/", "fixture")));
        for (String invalid : List.of("http://example.test/v1", "https://name:secret@example.test/v1", "https://example.test/v1?key=secret", "https://example.test/v1#secret")) {
            assertEquals(409, assertThrows(ApiException.class, () -> SharedModelCapacityLedger.capacityKey(route(invalid, "fixture"))).status());
        }
    }

    @Test
    void independentLedgerClientsAtomicallyShareModelAndServiceCapacities() {
        SharedModelCapacityLedger first = ledger(), second = ledger();
        assertEquals(first.ledgerId(), second.ledgerId());
        String firstKey = key("first"), secondKey = key("second"), thirdKey = key("third");
        LeaseSnapshot a = snapshot("a", "route-a"), b = snapshot("b", "route-b"), c = snapshot("c", "route-c");
        Map<String, Object> referenceA = first.tryPrepare("data-a", "core-a", firstKey, a, "route-a", 1);
        assertNotNull(referenceA);
        assertNull(second.tryPrepare("data-b", "core-b", firstKey, b, "route-b", 1));
        assertNotNull(second.tryPrepare("data-b", "core-b", secondKey, b, "route-b", 1));
        assertNull(first.tryPrepare("data-c", "core-c", thirdKey, c, "route-c", 1));
        assertEquals(2, num(first.diagnostics(200), "usedModel", -1));
        assertEquals(referenceA, first.tryPrepare("data-a", "core-a", firstKey, a, "route-a", 1));
        assertEquals(409, assertThrows(ApiException.class, () -> second.tryPrepare("data-other", "core-a", firstKey, a, "route-a", 1)).status());
        first.abort("data-a", "core-a", a.leaseId(), a);
        assertNotNull(second.tryPrepare("data-c", "core-c", thirdKey, c, "route-c", 1));
        assertEquals(2, num(second.diagnostics(200), "usedModel", -1));
    }

    @Test
    void startupWaitsBeforePublishingAnEmptyAnchorAndRechecksTheLedgerAfterRelease() throws Exception {
        Path shared = Files.createDirectory(directory.resolve("shared"));
        var other = new SharedModelCapacityLedger(mapper, directory.resolve("another"));
        CountDownLatch started = new CountDownLatch(1);
        CompletableFuture<SharedModelCapacityLedger> waiting;
        try (FileChannel channel = FileChannel.open(shared.resolve("initialization.guard"), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
             FileLock held = channel.lock()) {
            waiting = CompletableFuture.supplyAsync(() -> {
                started.countDown();
                return ledger();
            });
            assertTrue(started.await(5, TimeUnit.SECONDS));
            assertThrows(TimeoutException.class, () -> waiting.get(300, TimeUnit.MILLISECONDS));
            assertFalse(Files.exists(shared.resolve("initialization.lock")));
            assertFalse(Files.exists(shared.resolve("model-capacity.sqlite")));
            assertEquals(other.ledgerId(), new SharedModelCapacityLedger(mapper, directory.resolve("another")).ledgerId());
        }
        var first = waiting.get(10, TimeUnit.SECONDS);
        assertEquals(first.ledgerId(), ledger().ledgerId());
        assertEquals(Files.readString(shared.resolve("ledger-id")), Files.readString(shared.resolve("initialization.lock")));
    }

    @Test
    void invalidStartupGuardCannotPublishLedgerIdentityAndLaterStartupCanRetry() throws Exception {
        Path shared = Files.createDirectory(directory.resolve("shared"));
        Path invalid = Files.createDirectory(shared.resolve("initialization.guard"));
        assertEquals(503, assertThrows(ApiException.class, this::ledger).status());
        assertFalse(Files.exists(shared.resolve("initialization.lock")));
        assertFalse(Files.exists(shared.resolve("model-capacity.sqlite")));
        Files.delete(invalid);
        assertEquals(ledger().ledgerId(), ledger().ledgerId());
    }

    @Test
    void lostAnchorWithExistingDatabaseStaysMissingUntilOriginalIsRestored() throws Exception {
        var first = ledger();
        Path shared = directory.resolve("shared");
        Path anchor = shared.resolve("initialization.lock");
        Path original = Files.move(anchor, directory.resolve("original-anchor"));
        assertEquals(503, assertThrows(ApiException.class, this::ledger).status());
        assertFalse(Files.exists(anchor));
        Files.move(original, anchor);
        assertEquals(first.ledgerId(), ledger().ledgerId());
    }

    @Test
    void abandonedEmptyAnchorNeverAuthorizesAReplacementLedger() throws Exception {
        Path shared = Files.createDirectory(directory.resolve("shared"));
        Path anchor = Files.createFile(shared.resolve("initialization.lock"));
        assertEquals(503, assertThrows(ApiException.class, this::ledger).status());
        assertEquals(0, Files.size(anchor));
        assertFalse(Files.exists(shared.resolve("model-capacity.sqlite")));
        assertFalse(Files.exists(shared.resolve("ledger-id")));
    }

    @Test
    void simultaneousFirstInitializationCreatesOneIdentityAndKeepsEveryOriginalReservation() throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        List<CompletableFuture<SharedModelCapacityLedger>> startups = new ArrayList<>();
        for (int index = 0; index < 8; index++) {
            startups.add(CompletableFuture.supplyAsync(() -> {
                try { assertTrue(start.await(5, TimeUnit.SECONDS)); }
                catch (InterruptedException exception) { throw new RuntimeException(exception); }
                return ledger();
            }));
        }
        start.countDown();
        SharedModelCapacityLedger first = startups.getFirst().get(10, TimeUnit.SECONDS);
        LeaseSnapshot remote = snapshot("first-start", "route");
        Map<String, Object> reservation = null;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (reservation == null && System.nanoTime() < deadline) {
            reservation = first.tryPrepare("data", "core", key("service"), remote, "route", 1);
            if (reservation == null) Thread.sleep(10);
        }
        assertNotNull(reservation);
        for (CompletableFuture<SharedModelCapacityLedger> startup : startups) {
            SharedModelCapacityLedger client = startup.get(10, TimeUnit.SECONDS);
            assertEquals(first.ledgerId(), client.ledgerId());
            assertEquals(1, num(client.diagnostics(200), "usedModel", -1));
            assertEquals(remote.leaseId(), str(objects(client.diagnostics(200).get("items")).getFirst(), "leaseId"));
        }
    }

    @Test
    void simultaneousClientsNeverGrantMoreThanTwoModelReservations() throws Exception {
        List<SharedModelCapacityLedger> clients = new ArrayList<>();
        for (int index = 0; index < 8; index++) clients.add(ledger());
        CountDownLatch start = new CountDownLatch(1);
        List<CompletableFuture<Map<String, Object>>> attempts = new ArrayList<>();
        for (int index = 0; index < clients.size(); index++) {
            int current = index;
            attempts.add(CompletableFuture.supplyAsync(() -> {
                try { assertTrue(start.await(5, TimeUnit.SECONDS)); }
                catch (InterruptedException exception) { throw new RuntimeException(exception); }
                return clients.get(current).tryPrepare("data-" + current, "core-" + current, key("service-" + current), snapshot("lease-" + current, "route-" + current), "route-" + current, 1);
            }));
        }
        start.countDown();
        int granted = 0;
        for (CompletableFuture<Map<String, Object>> attempt : attempts) if (attempt.get(10, TimeUnit.SECONDS) != null) granted++;
        assertTrue(granted > 0 && granted <= 2);
        assertEquals(granted, num(clients.getFirst().diagnostics(200), "usedModel", -1));
        for (int index = 0; index < clients.size() && num(clients.getFirst().diagnostics(200), "usedModel", -1) < 2; index++) {
            clients.get(index).tryPrepare("retry-data-" + index, "retry-core-" + index, key("retry-service-" + index), snapshot("retry-lease-" + index, "retry-route-" + index), "retry-route-" + index, 1);
        }
        assertEquals(2, num(clients.getFirst().diagnostics(200), "usedModel", -1));
    }

    @Test
    void busyLedgerReturnsWithoutWaitingOrCreatingAReservation() throws Exception {
        SharedModelCapacityLedger ledger = ledger();
        Path database = directory.resolve("shared/model-capacity.sqlite");
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + database); Statement statement = connection.createStatement()) {
            statement.execute("BEGIN IMMEDIATE");
            assertTimeoutPreemptively(Duration.ofSeconds(1), () -> assertNull(ledger.tryPrepare("data", "core", key("service"), snapshot("lease", "route"), "route", 1)));
            statement.execute("ROLLBACK");
        }
        assertEquals(0, num(ledger.diagnostics(200), "usedModel", -1));
    }

    @Test
    void unknownSurvivesNewLedgerClientAndOnlyOriginalOwnerCanProjectItsOriginalRelease() {
        SharedModelCapacityLedger ledger = ledger();
        LeaseSnapshot remote = snapshot("lease", "route");
        Map<String, Object> shared = ledger.tryPrepare("data", "core", key("service"), remote, "route", 7);
        Map<String, Object> local = localRecord(remote, shared, "route", 7);
        ledger.bind("data", "core", local);
        assertThrows(ApiException.class, () -> ledger.abort("data", "core", remote.leaseId(), remote));
        local.putAll(obj("state", "UNKNOWN", "version", 2));
        ledger.project("data", local);
        SharedModelCapacityLedger restarted = ledger();
        restarted.recover("data", "new-core", List.of(local));
        assertEquals(1, num(restarted.diagnostics(200), "usedModel", -1));
        assertEquals("UNKNOWN", str(objects(restarted.diagnostics(200).get("items")).getFirst(), "state"));
        local.putAll(obj("state", "RELEASED", "version", 3, "releaseReason", "USER_RECONCILED",
            "reconciliation", obj("remoteExecutionChecked", true, "note", "checked original request")));
        assertEquals(409, assertThrows(ApiException.class, () -> restarted.project("different-data", local)).status());
        Map<String, Object> changedRequest = new LinkedHashMap<>(local);
        changedRequest.put("modelRequestId", "another-request");
        assertEquals(409, assertThrows(ApiException.class, () -> restarted.project("data", changedRequest)).status());
        assertEquals(1, num(restarted.diagnostics(200), "usedModel", -1));
        restarted.project("data", local);
        restarted.project("data", local);
        assertEquals(0, num(restarted.diagnostics(200), "usedModel", -1));
        local.putAll(obj("state", "UNKNOWN", "version", 2));
        assertThrows(ApiException.class, () -> restarted.project("data", local));
    }

    @Test
    void recoveryPromotesCommittedPreparedAndReleasesOnlyOwnerUnboundPrepared() {
        SharedModelCapacityLedger ledger = ledger();
        LeaseSnapshot committed = snapshot("committed", "route-a"), unbound = snapshot("unbound", "route-b");
        Map<String, Object> shared = ledger.tryPrepare("data-a", "core-a", key("a"), committed, "route-a", 1);
        Map<String, Object> local = localRecord(committed, shared, "route-a", 1);
        assertNotNull(ledger.tryPrepare("data-b", "core-b", key("b"), unbound, "route-b", 1));
        ledger.recover("data-a", "core-a-restarted", List.of(local));
        assertEquals(2, num(ledger.diagnostics(200), "usedModel", -1));
        assertEquals("UNKNOWN", objects(ledger.diagnostics(200).get("items")).stream().filter(item -> committed.leaseId().equals(str(item, "leaseId"))).findFirst().orElseThrow().get("state"));
        ledger.recover("data-b", "core-b-restarted", List.of());
        assertEquals(1, num(ledger.diagnostics(200), "usedModel", -1));
        assertThrows(ApiException.class, () -> ledger.recover("data-a", "another-core", List.of()));
        assertEquals(1, num(ledger.diagnostics(200), "usedModel", -1));
    }

    @Test
    void recoveryRejectsWholeBatchBeforeReleasingAnOwnerOrphanWhenBoundRecordIsMissing() {
        SharedModelCapacityLedger ledger = ledger();
        LeaseSnapshot bound = snapshot("bound", "route-a"), orphan = snapshot("orphan", "route-b");
        Map<String, Object> shared = ledger.tryPrepare("data", "core", key("a"), bound, "route-a", 1);
        ledger.bind("data", "core", localRecord(bound, shared, "route-a", 1));
        ledger.tryPrepare("data", "core", key("b"), orphan, "route-b", 1);
        assertThrows(ApiException.class, () -> ledger.recover("data", "restarted", List.of()));
        assertEquals(2, num(ledger.diagnostics(200), "usedModel", -1));
    }

    @Test
    void abortIsIdempotentOnlyForUnboundOriginalGrantAndDoesNotAffectAnotherOwner() {
        SharedModelCapacityLedger ledger = ledger();
        LeaseSnapshot remote = snapshot("lease", "route");
        ledger.abort("data", "core", "not-created", remote);
        ledger.tryPrepare("data", "core", key("service"), remote, "route", 1);
        assertThrows(ApiException.class, () -> ledger.abort("other-data", "core", remote.leaseId(), remote));
        assertThrows(ApiException.class, () -> ledger.abort("data", "other-core", remote.leaseId(), remote));
        ledger.abort("data", "core", remote.leaseId(), remote);
        ledger.abort("data", "core", remote.leaseId(), remote);
        assertEquals(0, num(ledger.diagnostics(200), "usedModel", -1));
    }

    @Test
    void deletedDatabaseCannotBeRecreatedByExistingOrNewClientWhileMarkerRemains() throws Exception {
        SharedModelCapacityLedger ledger = ledger();
        Files.delete(directory.resolve("shared/model-capacity.sqlite"));
        assertEquals(503, assertThrows(ApiException.class, () -> ledger.diagnostics(200)).status());
        assertEquals(503, assertThrows(ApiException.class, this::ledger).status());
        assertFalse(Files.exists(directory.resolve("shared/model-capacity.sqlite")));
    }

    @Test
    void missingDatabaseAndMarkerCannotCreateAnEmptyLedgerWhenInitializationAnchorSurvives() throws Exception {
        SharedModelCapacityLedger ledger = ledger();
        LeaseSnapshot remote = snapshot("unknown", "route");
        Map<String, Object> local = localRecord(remote, ledger.tryPrepare("data", "core", key("service"), remote, "route", 1), "route", 1);
        ledger.bind("data", "core", local);
        local.putAll(obj("state", "UNKNOWN", "version", 2));
        ledger.project("data", local);
        Path database = directory.resolve("shared/model-capacity.sqlite"), marker = directory.resolve("shared/ledger-id");
        Files.delete(database);
        Files.delete(marker);
        assertTrue(Files.size(directory.resolve("shared/initialization.lock")) > 0);
        assertEquals(503, assertThrows(ApiException.class, () -> ledger.diagnostics(200)).status());
        assertEquals(503, assertThrows(ApiException.class, this::ledger).status());
        assertFalse(Files.exists(database));
        assertFalse(Files.exists(marker));
    }

    @Test
    void renamedOldDatabaseSnapshotWithTheSameLedgerIdIsRejectedByExistingAndNewClients() throws Exception {
        SharedModelCapacityLedger ledger = ledger();
        Path database = directory.resolve("shared/model-capacity.sqlite"), oldSnapshot = directory.resolve("old-snapshot.sqlite");
        String originalLedgerId = ledger.ledgerId();
        Files.copy(database, oldSnapshot);
        LeaseSnapshot remote = snapshot("unknown", "route");
        Map<String, Object> local = localRecord(remote, ledger.tryPrepare("data", "core", key("service"), remote, "route", 1), "route", 1);
        ledger.bind("data", "core", local);
        local.putAll(obj("state", "UNKNOWN", "version", 2));
        ledger.project("data", local);
        assertEquals(1, num(ledger.diagnostics(200), "usedModel", -1));
        Path retainedOriginal = directory.resolve("original-with-unknown.sqlite");
        Files.move(database, retainedOriginal);
        Files.move(oldSnapshot, database);
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + database); Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT metadata.ledger_id FROM shared_capacity_metadata AS metadata WHERE metadata.id=1")) {
            assertTrue(rows.next());
            assertEquals(originalLedgerId, rows.getString(1));
        }
        assertEquals(503, assertThrows(ApiException.class, () -> ledger.diagnostics(200)).status());
        assertEquals(503, assertThrows(ApiException.class, () -> ledger.tryPrepare("other-data", "other-core", key("other-service"), snapshot("other", "other-route"), "other-route", 1)).status());
        assertEquals(503, assertThrows(ApiException.class, this::ledger).status());
        Files.move(database, directory.resolve("rejected-old-snapshot.sqlite"));
        Files.move(retainedOriginal, database);
        SharedModelCapacityLedger recovered = ledger();
        assertEquals(originalLedgerId, recovered.ledgerId());
        assertEquals(1, num(recovered.diagnostics(200), "usedModel", -1));
        assertEquals("UNKNOWN", str(objects(recovered.diagnostics(200).get("items")).getFirst(), "state"));
    }

    @Test
    void markerCannotBlessAReplacedDatabaseWhoseMetadataPinsTheOriginalPhysicalIdentity() throws Exception {
        SharedModelCapacityLedger ledger = ledger();
        Path database = directory.resolve("shared/model-capacity.sqlite"), replacement = directory.resolve("replacement.sqlite");
        String originalIdentity = SharedModelCapacityLedger.physicalFileIdentity(database.toRealPath(), false);
        Files.copy(database, replacement);
        Files.move(replacement, database, StandardCopyOption.REPLACE_EXISTING);
        String replacedIdentity = SharedModelCapacityLedger.physicalFileIdentity(database.toRealPath(), false);
        assertNotEquals(originalIdentity, replacedIdentity);
        Path marker = directory.resolve("shared/ledger-id");
        Map<String, Object> updatedMarker = mapper.readValue(Files.readString(marker, StandardCharsets.UTF_8), new TypeReference<Map<String, Object>>() { });
        updatedMarker.put("databaseIdentity", replacedIdentity);
        Files.writeString(marker, mapper.writeValueAsString(updatedMarker), StandardCharsets.UTF_8);
        Files.writeString(directory.resolve("shared/initialization.lock"), mapper.writeValueAsString(updatedMarker), StandardCharsets.UTF_8);
        assertEquals(503, assertThrows(ApiException.class, () -> ledger.diagnostics(200)).status());
        assertEquals(503, assertThrows(ApiException.class, this::ledger).status());
    }

    @Test
    void replacedMarkerAndCorruptedDatabaseFailClosedWithoutLeakingDatabaseText() throws Exception {
        SharedModelCapacityLedger ledger = ledger();
        Files.writeString(directory.resolve("shared/ledger-id"), UUID.randomUUID().toString(), StandardCharsets.UTF_8);
        assertEquals(503, assertThrows(ApiException.class, () -> ledger.tryPrepare("data", "core", key("service"), snapshot("lease", "route"), "route", 1)).status());
        assertEquals(503, assertThrows(ApiException.class, this::ledger).status());
        Path corrupt = directory.resolve("corrupt");
        Files.createDirectories(corrupt);
        Files.writeString(corrupt.resolve("model-capacity.sqlite"), "PRIVATE_DATABASE_TEXT", StandardCharsets.UTF_8);
        ApiException exception = assertThrows(ApiException.class, () -> new SharedModelCapacityLedger(mapper, corrupt));
        assertEquals(503, exception.status());
        assertFalse(exception.getMessage().contains("PRIVATE_DATABASE_TEXT"));
    }

    @Test
    void corruptedStoredSnapshotOrBindingBlocksWholeLedgerBeforeNewAdmission() throws Exception {
        List<Consumer<Map<String, Object>>> corruptions = List.of(
            record -> map(record, "remoteLease").put("requestId", "replaced-original-request"),
            record -> map(map(record, "remoteLease"), "owner").put("taskId", "replaced-task"),
            record -> map(map(record, "remoteLease"), "resources").put("model", 2),
            record -> record.put("routeVersion", 0),
            record -> record.put("state", "UNKNOWN"),
            record -> record.put("projectionDigest", "unbound-record-must-not-have-a-projection")
        );
        for (int index = 0; index < corruptions.size(); index++) {
            Path damaged = directory.resolve("damaged-" + index);
            SharedModelCapacityLedger ledger = new SharedModelCapacityLedger(mapper, damaged);
            ledger.tryPrepare("data", "core", key("original"), snapshot("original", "route"), "route", 1);
            Path database = damaged.resolve("model-capacity.sqlite");
            try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + database);
                 Statement statement = connection.createStatement()) {
                Map<String, Object> record;
                try (ResultSet rows = statement.executeQuery("SELECT reservation.body FROM shared_model_reservations AS reservation")) {
                    assertTrue(rows.next());
                    record = mapper.readValue(rows.getString(1), new TypeReference<Map<String, Object>>() { });
                }
                corruptions.get(index).accept(record);
                try (PreparedStatement update = connection.prepareStatement("UPDATE shared_model_reservations SET state=?,body=?")) {
                    update.setString(1, str(record, "state"));
                    update.setString(2, mapper.writeValueAsString(record));
                    assertEquals(1, update.executeUpdate());
                }
            }
            assertEquals(503, assertThrows(ApiException.class, () -> ledger.diagnostics(200)).status());
            assertEquals(503, assertThrows(ApiException.class, () -> ledger.tryPrepare("new-data", "new-core", key("new-service"), snapshot("new", "new-route"), "new-route", 1)).status());
            assertEquals(503, assertThrows(ApiException.class, () -> new SharedModelCapacityLedger(mapper, damaged)).status());
        }
    }

    @Test
    void diagnosticsIsReadOnlyBoundedAndDoesNotClearUnknownOrExposeEndpointAndCredentials() throws Exception {
        SharedModelCapacityLedger ledger = ledger();
        LeaseSnapshot a = snapshot("a", "route-a"), b = snapshot("b", "route-b");
        Map<String, Object> shared = ledger.tryPrepare("data", "core", key("a"), a, "route-a", 1);
        Map<String, Object> local = localRecord(a, shared, "route-a", 1);
        ledger.bind("data", "core", local);
        local.putAll(obj("state", "UNKNOWN", "version", 2));
        ledger.project("data", local);
        ledger.tryPrepare("other-data", "other-core", key("b"), b, "route-b", 1);
        String before = mapper.writeValueAsString(ledger.diagnostics(200).get("items"));
        Map<String, Object> diagnostics = ledger.diagnostics(1);
        assertEquals(2, num(diagnostics, "total", -1));
        assertEquals(1, num(diagnostics, "returned", -1));
        assertEquals(true, diagnostics.get("hasMore"));
        assertEquals(before, mapper.writeValueAsString(ledger.diagnostics(200).get("items")));
        assertFalse(mapper.writeValueAsString(diagnostics).contains("example.test"));
        assertThrows(ApiException.class, () -> ledger.diagnostics(0));
    }

    private SharedModelCapacityLedger ledger() { return new SharedModelCapacityLedger(mapper, directory.resolve("shared")); }
    private String key(String model) { return SharedModelCapacityLedger.capacityKey(route("https://example.test/v1", model)); }
    private Map<String, Object> route(String baseUrl, String model) { return obj("id", "local-route", "engine", "API", "provider", "label", "baseUrl", baseUrl, "model", model); }

    private LeaseSnapshot snapshot(String id, String routeId) {
        ResourceOwner owner = ResourceOwner.agent("task-" + id, "execution-" + id, "run-" + id, "operation-" + id);
        return new LeaseSnapshot("lease-" + id, "request-" + id, owner, Map.of("model", 1, "route:" + routeId, 1), 2, Instant.parse("2026-12-09T00:00:00Z"));
    }

    private Map<String, Object> localRecord(LeaseSnapshot remote, Map<String, Object> shared, String routeId, int routeVersion) {
        ResourceOwner owner = remote.owner();
        Map<String, Object> serializedOwner = obj("ownerId", owner.ownerId(), "taskId", owner.taskId(), "taskExecutionId", owner.taskExecutionId(), "agentRunId", owner.agentRunId(), "operationId", owner.operationId());
        Map<String, Object> serializedRemote = obj("leaseId", remote.leaseId(), "requestId", remote.requestId(), "owner", serializedOwner, "resources", remote.resources(), "sequence", remote.sequence(), "grantedAt", remote.grantedAt().toString());
        Map<String, Object> serializedLocal = obj("leaseId", "local-" + remote.leaseId(), "requestId", remote.requestId(), "owner", serializedOwner,
            "resources", Map.of("process", 1), "sequence", 1, "grantedAt", remote.grantedAt().toString());
        return obj("id", remote.leaseId(), "modelRequestId", "model-" + remote.requestId(), "taskId", owner.taskId(), "rootTaskId", owner.taskId(), "projectId", "project",
            "taskExecutionId", owner.taskExecutionId(), "dispatchActionId", "dispatch-" + remote.leaseId(), "agentRunId", owner.agentRunId(), "routeId", routeId,
            "routeVersion", routeVersion, "engine", "API", "unit", "API_REQUEST", "source", obj("ownerCoreSessionId", shared.get("ownerCoreSessionId"), "operationId", owner.operationId()),
            "remoteLease", serializedRemote, "localProcessLease", serializedLocal, "sharedCapacity", shared, "state", "HELD", "version", 1);
    }
}
