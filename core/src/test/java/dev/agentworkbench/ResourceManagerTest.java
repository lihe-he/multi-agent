package dev.agentworkbench;

import dev.agentworkbench.ResourceManager.DependencyWait;
import dev.agentworkbench.ResourceManager.LeaseSnapshot;
import dev.agentworkbench.ResourceManager.ResourceCycleException;
import dev.agentworkbench.ResourceManager.ResourceOwner;
import org.junit.jupiter.api.Test;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ResourceManagerTest {
    private final ResourceManager resources = new ResourceManager();

    @Test
    void restoresOriginalDeclaredIdentitiesAtomicallyAndIdempotently() {
        String key = "declared:00000000-0000-0000-0000-000000000001";
        resources.configureDeclaredCapacities(Map.of(key, 2));
        LeaseSnapshot first = new LeaseSnapshot("original-lease-one", "original-request-one", owner("one"), Map.of(key, 1), 19, Instant.parse("2026-12-05T06:00:00Z"));
        LeaseSnapshot second = new LeaseSnapshot("original-lease-two", "original-request-two", owner("two"), Map.of(key, 1), 29, Instant.parse("2026-12-05T06:00:01Z"));
        var restored = resources.restoreDeclaredLeases(List.of(first, second));
        assertEquals(Map.of(key, 2), resources.snapshot());
        assertEquals(List.of(first, second), resources.diagnostics().holders());
        assertEquals(restored, resources.restoreDeclaredLeases(List.of(first, second)));
        assertEquals(Map.of(key, 2), resources.snapshot());
        assertEquals(409, assertThrows(ApiException.class, () -> resources.configureDeclaredCapacities(Map.of(key, 3))).status());
        restored.get(first.leaseId()).close();
        try (var next = resources.acquire(owner("next"), Map.of(key, 1), () -> false)) {
            assertTrue(next.snapshot().sequence() > second.sequence());
            assertNotEquals(first.requestId(), next.requestId());
        }
        restored.get(second.leaseId()).close();
        assertTrue(resources.snapshot().isEmpty());
    }

    @Test
    void restoreRejectsOverCapacityAndAliasesWithoutPartialOccupancy() {
        String key = "declared:00000000-0000-0000-0000-000000000001";
        resources.configureDeclaredCapacities(Map.of(key, 1));
        LeaseSnapshot first = new LeaseSnapshot("lease-one", "request-one", owner("one"), Map.of(key, 1), 1, Instant.now());
        LeaseSnapshot second = new LeaseSnapshot("lease-two", "request-two", owner("two"), Map.of(key, 1), 2, Instant.now());
        assertThrows(ApiException.class, () -> resources.restoreDeclaredLeases(List.of(first, second)));
        assertTrue(resources.snapshot().isEmpty());
        assertTrue(resources.diagnostics().holders().isEmpty());
        LeaseSnapshot alias = new LeaseSnapshot("lease-two", first.requestId(), owner("two"), Map.of(key, 1), 2, Instant.now());
        assertThrows(ApiException.class, () -> resources.restoreDeclaredLeases(List.of(first, alias)));
        assertTrue(resources.diagnostics().holders().isEmpty());
        resources.restoreDeclaredLeases(List.of(first));
        assertThrows(ApiException.class, () -> resources.restoreDeclaredLeases(List.of(alias)));
        assertEquals(List.of(first), resources.diagnostics().holders());
    }

    @Test
    void failedRestorationFencesNewAndAlreadyWaitingAdmissionsButKeepsOriginalHolder() throws Exception {
        AtomicBoolean cancelled = new AtomicBoolean();
        try (var original = resources.acquire(owner("holder"), Map.of("model", 2), () -> false)) {
            CompletableFuture<ApiException> waiting = CompletableFuture.supplyAsync(() ->
                assertThrows(ApiException.class, () -> resources.acquire(owner("waiter"), Map.of("model", 1), cancelled::get)));
            try {
                await(() -> !resources.diagnostics().waiters().isEmpty());
                resources.blockAdmission("original reservation source is incomplete");
                assertEquals(503, waiting.get(2, TimeUnit.SECONDS).status());
                assertEquals(503, assertThrows(ApiException.class, () -> resources.acquire(owner("new"), Map.of("tool", 1), () -> false)).status());
                assertTrue(resources.admission().blocked());
                assertEquals("original reservation source is incomplete", resources.diagnostics().admission().reason());
                assertEquals(List.of(original.snapshot()), resources.diagnostics().holders());
                assertTrue(resources.diagnostics().waiters().isEmpty());
                assertEquals(2, resources.activeModels());
            } finally {
                cancelled.set(true);
            }
        }
    }

    @Test
    void bundleWaitExposesItsOriginalOwnerAndHoldsNoPartialResources() throws Exception {
        ResourceOwner holder = owner("holder"), waiter = owner("waiter");
        AtomicBoolean cancelled = new AtomicBoolean();
        try (var occupied = resources.acquire(holder, Map.of("model", 2), () -> false)) {
            CompletableFuture<Boolean> waiting = CompletableFuture.supplyAsync(() -> {
                try (var ignored = resources.acquire(waiter, Map.of("write:database", 1, "model", 1), cancelled::get)) {
                    return false;
                } catch (CancellationException exception) {
                    return true;
                }
            });
            try {
                await(() -> !resources.diagnostics().blocked().isEmpty());
                var diagnostics = resources.diagnostics();
                assertEquals(waiter, diagnostics.waiters().getFirst().owner());
                assertEquals(Map.of("model", 1), diagnostics.blocked().getFirst().missing());
                assertEquals(occupied.leaseId(), diagnostics.blocked().getFirst().holders().getFirst().leaseId());
                assertEquals(0, resources.snapshot().getOrDefault("write:database", 0));
                try (var database = resources.acquire(owner("independent"), Map.of("write:database", 1), () -> false)) {
                    assertEquals(1, resources.snapshot().get("write:database"));
                }
                cancelled.set(true);
                assertTrue(waiting.get(2, TimeUnit.SECONDS));
                assertTrue(resources.diagnostics().waiters().isEmpty());
                assertEquals(2, resources.activeModels());
                assertEquals(List.of(occupied.leaseId()), resources.diagnostics().holders().stream().map(lease -> lease.leaseId()).toList());
            } finally {
                cancelled.set(true);
            }
        }
        assertEquals(0, resources.activeModels());
        assertTrue(resources.diagnostics().holders().isEmpty());
    }

    @Test
    void reverseHeldClaimsRejectOnlyTheNewestWaitWithoutClosingEitherLease() throws Exception {
        ResourceOwner databaseOwner = owner("database-owner"), modelOwner = owner("model-owner");
        AtomicBoolean cancelled = new AtomicBoolean();
        try (var database = resources.acquire(databaseOwner, Map.of("write:database", 1), () -> false);
             var models = resources.acquire(modelOwner, Map.of("model", 2), () -> false)) {
            CompletableFuture<Map<String, Integer>> waiting = acquireSnapshot(databaseOwner.withOperation("next-model"), Map.of("model", 2), cancelled::get);
            try {
                await(() -> !resources.diagnostics().waiters().isEmpty());
                String originalRequest = resources.diagnostics().waiters().getFirst().requestId();
                ResourceCycleException rejected = assertTimeoutPreemptively(Duration.ofSeconds(1), () ->
                    assertThrows(ResourceCycleException.class, () -> resources.acquire(modelOwner.withOperation("next-database"), Map.of("write:database", 1), () -> false)));
                assertFalse(rejected.requestId().isBlank());
                assertTrue(rejected.waitId().isEmpty());
                assertEquals("RESOURCE", rejected.cycle().rejectedKind());
                assertEquals(modelOwner.ownerId(), rejected.cycle().owner().ownerId());
                assertEquals(2, rejected.cycle().edges().size());
                assertEquals(List.of(originalRequest), resources.diagnostics().waiters().stream().map(request -> request.requestId()).toList());
                assertEquals(Map.of("model", 2, "write:database", 1), resources.snapshot());
                assertEquals(2, resources.diagnostics().holders().size());
                assertFalse(waiting.isDone());
                models.close();
                assertEquals(2, waiting.get(2, TimeUnit.SECONDS).get("model"));
                assertEquals(1, resources.snapshot().get("write:database"));
                assertTrue(resources.diagnostics().waiters().isEmpty());
            } finally {
                cancelled.set(true);
            }
        }
        assertTrue(resources.diagnostics().holders().isEmpty());
    }

    @Test
    void capacityTwoRemainsRunnableWhenTheOtherModelHolderCanFinish() throws Exception {
        ResourceOwner first = owner("first"), second = owner("second");
        AtomicBoolean cancelled = new AtomicBoolean();
        try (var firstLease = resources.acquire(first, Map.of("model", 1, "write:database", 1), () -> false);
             var secondLease = resources.acquire(second, Map.of("model", 1), () -> false)) {
            CompletableFuture<Map<String, Integer>> waiting = acquireSnapshot(first.withOperation("additional-model"), Map.of("model", 1), cancelled::get);
            try {
                await(() -> !resources.diagnostics().waiters().isEmpty());
                assertFalse(waiting.isDone());
                assertTrue(resources.diagnostics().rejectedCycles().isEmpty());
                secondLease.close();
                assertEquals(2, waiting.get(2, TimeUnit.SECONDS).get("model"));
                assertEquals(1, resources.activeModels());
                assertTrue(resources.diagnostics().rejectedCycles().isEmpty());
            } finally {
                cancelled.set(true);
            }
        }
        assertEquals(0, resources.activeModels());
    }

    @Test
    void capacityTwoDeadlockReportsBothOwnersInsteadOfAnArtificialSelfEdge() throws Exception {
        ResourceOwner first = owner("first"), second = owner("second");
        AtomicBoolean cancelled = new AtomicBoolean();
        try (var firstLease = resources.acquire(first, Map.of("model", 1, "write:database", 1), () -> false);
             var secondLease = resources.acquire(second, Map.of("model", 1), () -> false)) {
            CompletableFuture<Map<String, Integer>> waiting = acquireSnapshot(second, Map.of("write:database", 1), cancelled::get);
            try {
                await(() -> !resources.diagnostics().waiters().isEmpty());
                ResourceCycleException rejected = assertThrows(ResourceCycleException.class, () -> resources.acquire(first, Map.of("model", 1), () -> false));
                assertEquals(2, rejected.cycle().edges().size());
                assertEquals(List.of(first.ownerId(), second.ownerId()), rejected.cycle().edges().stream().map(edge -> edge.owner().ownerId()).sorted().toList());
                assertTrue(rejected.cycle().edges().stream().allMatch(edge -> !edge.owner().ownerId().equals(edge.target().ownerId())));
                assertEquals(2, resources.activeModels());
                assertEquals(2, resources.diagnostics().holders().size());
                firstLease.close();
                assertEquals(1, waiting.get(2, TimeUnit.SECONDS).get("write:database"));
            } finally {
                cancelled.set(true);
            }
        }
        assertTrue(resources.diagnostics().holders().isEmpty());
    }

    @Test
    void exclusiveSelfReentryIsRejectedWithTheOriginalLeaseIntact() {
        ResourceOwner owner = owner("self");
        try (var lease = resources.acquire(owner, Map.of("write:database", 1), () -> false)) {
            ResourceCycleException rejected = assertThrows(ResourceCycleException.class, () -> resources.acquire(owner.withOperation("reentry"), Map.of("write:database", 1), () -> false));
            var edge = rejected.cycle().edges().getFirst();
            assertEquals(owner.ownerId(), edge.owner().ownerId());
            assertEquals(owner.ownerId(), edge.target().ownerId());
            assertEquals(List.of(lease.leaseId()), edge.leaseIds());
            assertEquals(1, resources.snapshot().get("write:database"));
            assertTrue(resources.diagnostics().waiters().isEmpty());
        }
    }

    @Test
    void childResourceRequestReportsItsMixedDependencyCycle() {
        ResourceOwner parent = owner("parent"), child = owner("child");
        try (var database = resources.acquire(parent, Map.of("write:database", 1), () -> false);
             var waiting = resources.dependencyWait(parent, child, "wait_agent")) {
            ResourceCycleException rejected = assertThrows(ResourceCycleException.class, () -> resources.acquire(child, Map.of("write:database", 1), () -> false));
            assertEquals(2, rejected.cycle().edges().size());
            assertEquals(List.of("DEPENDENCY", "RESOURCE"), rejected.cycle().edges().stream().map(edge -> edge.kind()).sorted().toList());
            assertEquals(waiting.waitId(), resources.diagnostics().dependencyWaits().getFirst().waitId());
            assertTrue(resources.diagnostics().waiters().isEmpty());
            assertEquals(1, resources.snapshot().get("write:database"));
            assertEquals(database.leaseId(), resources.diagnostics().holders().getFirst().leaseId());
        }
        assertTrue(resources.diagnostics().dependencyWaits().isEmpty());
    }

    @Test
    void newestDependencyIsRejectedWhileAnOlderChildResourceWaitRemainsRegistered() throws Exception {
        ResourceOwner parent = owner("parent"), child = owner("child");
        AtomicBoolean cancelled = new AtomicBoolean();
        try (var database = resources.acquire(parent, Map.of("write:database", 1), () -> false)) {
            CompletableFuture<Map<String, Integer>> childWait = acquireSnapshot(child, Map.of("write:database", 1), cancelled::get);
            try {
                await(() -> !resources.diagnostics().waiters().isEmpty());
                ResourceCycleException rejected = assertThrows(ResourceCycleException.class, () -> resources.dependencyWait(parent, child, "wait_agent"));
                assertTrue(rejected.requestId().isEmpty());
                assertFalse(rejected.waitId().isBlank());
                assertEquals("DEPENDENCY", rejected.cycle().rejectedKind());
                assertTrue(resources.diagnostics().dependencyWaits().isEmpty());
                assertEquals(1, resources.diagnostics().waiters().size());
                database.close();
                assertEquals(1, childWait.get(2, TimeUnit.SECONDS).get("write:database"));
            } finally {
                cancelled.set(true);
            }
        }
    }

    @Test
    void dependencyHandlesRemoveOnlyTheirOriginalWaitIds() {
        ResourceOwner parent = owner("parent");
        try (DependencyWait first = resources.dependencyWait(parent, owner("first-child"), "wait_agent");
             DependencyWait second = resources.dependencyWait(parent.withOperation("second-wait"), owner("second-child"), "dependsOn")) {
            assertNotEquals(first.waitId(), second.waitId());
            first.close();
            first.close();
            assertEquals(List.of(second.waitId()), resources.diagnostics().dependencyWaits().stream().map(wait -> wait.waitId()).toList());
        }
        assertTrue(resources.diagnostics().dependencyWaits().isEmpty());
    }

    @Test
    void dependencyOnlyCycleRejectsOnlyItsNewestHandle() {
        ResourceOwner first = owner("first"), second = owner("second");
        try (var waiting = resources.dependencyWait(first, second, "dependsOn")) {
            ResourceCycleException rejected = assertThrows(ResourceCycleException.class, () -> resources.dependencyWait(second, first, "dependsOn"));
            assertEquals(2, rejected.cycle().edges().size());
            assertTrue(rejected.cycle().edges().stream().allMatch(edge -> "DEPENDENCY".equals(edge.kind())));
            assertEquals(List.of(waiting.waitId()), resources.diagnostics().dependencyWaits().stream().map(wait -> wait.waitId()).toList());
            assertTrue(resources.diagnostics().holders().isEmpty());
        }
        assertTrue(resources.diagnostics().dependencyWaits().isEmpty());
    }

    @Test
    void cancellingOneConcurrentRequestKeepsTheOtherRequestOfTheSameOwner() throws Exception {
        ResourceOwner waiterOwner = owner("same-owner");
        AtomicBoolean firstCancelled = new AtomicBoolean(), secondCancelled = new AtomicBoolean();
        try (var holder = resources.acquire(owner("holder"), Map.of("model", 2), () -> false)) {
            CompletableFuture<Boolean> first = CompletableFuture.supplyAsync(() -> {
                try (var ignored = resources.acquire(waiterOwner.withOperation("first"), Map.of("model", 1), firstCancelled::get)) {
                    return false;
                } catch (CancellationException exception) {
                    return true;
                }
            });
            CompletableFuture<Map<String, Integer>> second = acquireSnapshot(waiterOwner.withOperation("second"), Map.of("model", 1), secondCancelled::get);
            try {
                await(() -> resources.diagnostics().waiters().size() == 2);
                var secondRequest = resources.diagnostics().waiters().stream().filter(request -> "second".equals(request.owner().operationId())).findFirst().orElseThrow();
                firstCancelled.set(true);
                assertTrue(first.get(2, TimeUnit.SECONDS));
                assertEquals(List.of(secondRequest.requestId()), resources.diagnostics().waiters().stream().map(request -> request.requestId()).toList());
                assertFalse(second.isDone());
                holder.close();
                assertEquals(1, second.get(2, TimeUnit.SECONDS).get("model"));
                assertTrue(resources.diagnostics().waiters().isEmpty());
            } finally {
                firstCancelled.set(true);
                secondCancelled.set(true);
            }
        }
        assertTrue(resources.diagnostics().holders().isEmpty());
    }

    @Test
    void cancelledRegisteredRequestNeverGrantsAfterTheOriginalHolderCloses() throws Exception {
        AtomicBoolean cancelled = new AtomicBoolean();
        AtomicInteger grants = new AtomicInteger();
        try (var holder = resources.acquire(owner("holder"), Map.of("model", 2), () -> false)) {
            CompletableFuture<Boolean> waiter = CompletableFuture.supplyAsync(() -> {
                try (var ignored = resources.acquire(owner("cancelled"), Map.of("model", 1), cancelled::get)) {
                    grants.incrementAndGet();
                    return false;
                } catch (CancellationException exception) {
                    return true;
                }
            });
            try {
                await(() -> !resources.diagnostics().waiters().isEmpty());
                cancelled.set(true);
                assertTrue(waiter.get(2, TimeUnit.SECONDS));
                assertTrue(resources.diagnostics().waiters().isEmpty());
                assertEquals(2, resources.activeModels());
                holder.close();
                assertEquals(0, grants.get());
                assertTrue(resources.diagnostics().holders().isEmpty());
            } finally {
                cancelled.set(true);
            }
        }
    }

    @Test
    void olderWaitCannotRejectItselfWhileTheNewestWaitChecksCancellationOutsideTheLock() throws Exception {
        ResourceOwner databaseOwner = owner("database-owner"), modelOwner = owner("model-owner");
        AtomicBoolean cancelled = new AtomicBoolean();
        AtomicBoolean newestRegistered = new AtomicBoolean();
        AtomicInteger oldChecksAfterRegistration = new AtomicInteger();
        CountDownLatch oldCheckedTwice = new CountDownLatch(1), newRegistered = new CountDownLatch(1), allowNewestCheck = new CountDownLatch(1);
        try (var database = resources.acquire(databaseOwner, Map.of("write:database", 1), () -> false);
             var models = resources.acquire(modelOwner, Map.of("model", 2), () -> false)) {
            CompletableFuture<Map<String, Integer>> older = acquireSnapshot(databaseOwner, Map.of("model", 2), () -> {
                if (newestRegistered.get() && oldChecksAfterRegistration.incrementAndGet() >= 2) {
                    oldCheckedTwice.countDown();
                }
                return cancelled.get();
            });
            try {
                await(() -> !resources.diagnostics().waiters().isEmpty());
                CompletableFuture<ResourceCycleException> newest = CompletableFuture.supplyAsync(() -> assertThrows(ResourceCycleException.class, () ->
                    resources.acquire(modelOwner, Map.of("write:database", 1), () -> {
                        newRegistered.countDown();
                        waitAt(allowNewestCheck);
                        return cancelled.get();
                    })));
                try {
                    assertTrue(newRegistered.await(2, TimeUnit.SECONDS));
                    newestRegistered.set(true);
                    assertTrue(oldCheckedTwice.await(2, TimeUnit.SECONDS));
                    assertFalse(older.isDone());
                    allowNewestCheck.countDown();
                    assertEquals(modelOwner.ownerId(), newest.get(2, TimeUnit.SECONDS).cycle().owner().ownerId());
                    assertFalse(older.isDone());
                    models.close();
                    assertEquals(2, older.get(2, TimeUnit.SECONDS).get("model"));
                } finally {
                    allowNewestCheck.countDown();
                }
            } finally {
                cancelled.set(true);
                allowNewestCheck.countDown();
            }
        }
    }

    @Test
    void invalidClaimsAndFailedCancellationChecksLeaveNoPendingRequests() {
        ResourceOwner owner = owner("invalid");
        assertThrows(ApiException.class, () -> resources.acquire(owner, Map.of("model", 3), () -> false));
        Map<String, Integer> missingCount = new HashMap<>();
        missingCount.put("model", null);
        assertThrows(ApiException.class, () -> resources.acquire(owner, missingCount, () -> false));
        assertThrows(ApiException.class, () -> resources.acquire(owner, Map.of(" model", 1), () -> false));
        assertThrows(IllegalStateException.class, () -> resources.acquire(owner, Map.of("model", 1), () -> { throw new IllegalStateException("unavailable"); }));
        assertTrue(resources.diagnostics().waiters().isEmpty());
        assertTrue(resources.diagnostics().holders().isEmpty());
        assertTrue(resources.snapshot().isEmpty());
    }

    @Test
    void interruptedWaitRemovesItsRequestAndPreservesTheInterruptFlag() throws Exception {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AtomicBoolean interrupted = new AtomicBoolean();
        try (var holder = resources.acquire(owner("holder"), Map.of("model", 2), () -> false)) {
            Thread waiter = Thread.ofPlatform().start(() -> {
                try (var ignored = resources.acquire(owner("interrupted"), Map.of("model", 1), () -> false)) {
                    failure.set(new AssertionError("中断等待不应获得租约"));
                } catch (Throwable exception) {
                    failure.set(exception);
                    interrupted.set(Thread.currentThread().isInterrupted());
                }
            });
            try {
                await(() -> !resources.diagnostics().waiters().isEmpty());
                waiter.interrupt();
                waiter.join(2000);
                assertFalse(waiter.isAlive());
                assertTrue(failure.get() instanceof CancellationException);
                assertTrue(interrupted.get());
                assertTrue(resources.diagnostics().waiters().isEmpty());
                assertEquals(2, resources.activeModels());
            } finally {
                waiter.interrupt();
            }
        }
    }

    @Test
    void cancellationCallbacksCanObserveResourcesFromAnotherThread() {
        try (var lease = resources.acquire(owner("callback"), Map.of("model", 1), () -> {
            try {
                CompletableFuture.supplyAsync(resources::diagnostics).get(1, TimeUnit.SECONDS);
                return false;
            } catch (Exception exception) {
                throw new IllegalStateException("停止检查不能占有资源锁", exception);
            }
        })) {
            assertEquals(1, resources.activeModels());
        }
        assertTrue(resources.diagnostics().waiters().isEmpty());
    }

    @Test
    void diagnosticsRetainImmutableIdentityAndAnonymousCompatibilityOwnersStayDistinct() {
        ResourceOwner original = owner("stable"), later = original.withOperation("later-operation");
        assertEquals(original.ownerId(), later.ownerId());
        assertNotEquals(original.operationId(), later.operationId());
        ResourceOwner historical = ResourceOwner.agent("task", "", "stable", "historical");
        assertEquals(original.ownerId(), historical.ownerId());
        assertTrue(historical.taskExecutionId().isEmpty());
        Map<String, Integer> requested = new HashMap<>(Map.of("model", 1));
        try (var first = resources.acquire(original, requested, () -> false);
             var anonymous = resources.acquire(Map.of("model", 1), () -> false)) {
            requested.put("model", 2);
            var diagnostics = resources.diagnostics();
            assertEquals(original, diagnostics.holders().getFirst().owner());
            assertEquals(first.requestId(), diagnostics.holders().getFirst().requestId());
            assertEquals(1, diagnostics.holders().getFirst().resources().get("model"));
            assertNotEquals(first.owner().ownerId(), anonymous.owner().ownerId());
            assertThrows(UnsupportedOperationException.class, () -> diagnostics.used().put("model", 99));
            assertThrows(UnsupportedOperationException.class, () -> diagnostics.holders().clear());
            assertThrows(UnsupportedOperationException.class, () -> diagnostics.holders().getFirst().resources().clear());
            first.close();
            assertEquals(2, diagnostics.holders().size());
            assertEquals(2, diagnostics.used().get("model"));
            assertEquals(1, resources.activeModels());
        }
        try (var first = resources.acquire(Map.of("model", 1), () -> false);
             var second = resources.acquire(Map.of("model", 1), () -> false)) {
            assertNotEquals(first.owner().ownerId(), second.owner().ownerId());
        }
        assertTrue(resources.diagnostics().holders().isEmpty());
    }

    @Test
    void rejectedCycleHistoryIsBoundedAndItsOlderSnapshotRemainsImmutable() {
        ResourceOwner owner = owner("self");
        try (var holder = resources.acquire(owner, Map.of("write:database", 1), () -> false)) {
            ResourceCycleException first = assertThrows(ResourceCycleException.class, () -> resources.acquire(owner, Map.of("write:database", 1), () -> false));
            var original = resources.diagnostics();
            for (int index = 0; index < 40; index++) {
                assertThrows(ResourceCycleException.class, () -> resources.acquire(owner, Map.of("write:database", 1), () -> false));
            }
            var diagnostics = resources.diagnostics();
            assertEquals(32, diagnostics.rejectedCycles().size());
            assertTrue(diagnostics.rejectedCycles().stream().noneMatch(cycle -> first.requestId().equals(cycle.rejectedId())));
            assertEquals(1, original.rejectedCycles().size());
            assertThrows(UnsupportedOperationException.class, () -> diagnostics.rejectedCycles().getFirst().edges().clear());
            assertThrows(UnsupportedOperationException.class, () -> diagnostics.rejectedCycles().getFirst().edges().getFirst().resources().clear());
            assertEquals(1, resources.snapshot().get("write:database"));
        }
    }

    @Test
    void releasedTemporaryResourceNamesAreRemovedFromUsageAndCapacityMetadata() {
        ResourceOwner owner = owner("temporary");
        try (var model = resources.acquire(owner, Map.of("model", 1), () -> false)) {
            for (int index = 0; index < 50; index++) {
                String resource = "write:D:/temporary/workspace-" + index;
                try (var lease = resources.acquire(owner.withOperation("write-" + index), Map.of(resource, 1), () -> false)) {
                    assertEquals(1, resources.snapshot().get(resource));
                    assertEquals(1, resources.diagnostics().capacities().get(resource));
                }
                var diagnostics = resources.diagnostics();
                assertFalse(resources.snapshot().containsKey(resource));
                assertFalse(diagnostics.used().containsKey(resource));
                assertFalse(diagnostics.capacities().containsKey(resource));
                assertEquals(Map.of("model", 1), diagnostics.used());
                assertEquals(3, diagnostics.capacities().size());
                assertEquals(List.of(model.leaseId()), diagnostics.holders().stream().map(lease -> lease.leaseId()).toList());
            }
        }
        assertTrue(resources.snapshot().isEmpty());
        assertEquals(Map.of("model", 2, "tool", 2, "process", 4), resources.diagnostics().capacities());
    }

    private ResourceOwner owner(String runId) {
        return ResourceOwner.agent("task", "execution", runId, "operation-" + runId);
    }

    private CompletableFuture<Map<String, Integer>> acquireSnapshot(ResourceOwner owner, Map<String, Integer> requested, BooleanSupplier cancelled) {
        return CompletableFuture.supplyAsync(() -> {
            try (var ignored = resources.acquire(owner, requested, cancelled)) {
                return resources.snapshot();
            }
        });
    }

    private void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertTrue(condition.getAsBoolean(), "等待现场未在期限内出现");
    }

    private void waitAt(CountDownLatch latch) {
        try {
            if (!latch.await(4, TimeUnit.SECONDS)) {
                throw new IllegalStateException("等待屏障超时");
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new CancellationException("等待屏障已中断");
        }
    }
}
