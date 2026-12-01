package dev.agentworkbench.publicsearch;

import dev.agentworkbench.ApiException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static dev.agentworkbench.Json.obj;
import static org.junit.jupiter.api.Assertions.*;

class ScopedTextSnapshotCaptureTest {
    @TempDir Path directory;

    @BeforeEach
    void canonicalTemporaryRoot() throws Exception { directory = directory.toRealPath(); }

    @Test
    void exactFileScopeFiltersBeforeAttributesReadsCountsAndDiagnostics() throws Exception {
        write("src/deep/A.java", "class AuthorizedNeedle {}\n"); write("src/private.txt", "needle secret");
        write("docs/secret.md", "needle secret"); write("target/generated.java", "needle secret"); write(".env", "needle secret");
        List<String> attributes = new ArrayList<>(), reads = new ArrayList<>(), directories = new ArrayList<>();
        TextSnapshotCapture.Observation observer = new TextSnapshotCapture.Observation() {
            @Override public void beforeAttributes(String path) {
                attributes.add(path);
                assertTrue(List.of("", "src", "src/deep", "src/deep/A.java").contains(path), "out-of-scope attributes: " + path);
            }
            @Override public void beforeRead(String path) { reads.add(path); assertEquals("src/deep/A.java", path); }
            @Override public void beforeDirectory(String path) { directories.add(path); assertTrue(List.of("", "src", "src/deep").contains(path)); }
        };
        var snapshot = new TextSnapshotCapture(TextSnapshotCapture.Limits.defaults(), observer).capture(directory, policy("src/deep/A.java"));
        assertEquals("PREPARED", snapshot.status()); assertTrue(snapshot.coverage().sourceSetComplete());
        assertEquals(List.of("src/deep/A.java"), snapshot.entries().stream().map(TextSnapshotCapture.Entry::relativePath).toList());
        assertEquals(List.of("src/deep/A.java"), reads); assertFalse(attributes.isEmpty()); assertFalse(directories.isEmpty());
        assertEquals(1, snapshot.coverage().candidateCount()); assertEquals(1, snapshot.coverage().capturedCount());
        assertEquals(0, snapshot.coverage().omittedCount()); assertEquals(0, snapshot.coverage().failedCount()); assertTrue(snapshot.coverage().reasonCounts().isEmpty());
        for (String hidden : List.of("private", "secret", "target", ".env")) assertFalse(snapshot.manifestJson().contains(hidden));
        var query = new QueryCoordinator().keyword(snapshot, "needle"); assertEquals(1, query.coverage().candidateCount());
        assertEquals("src/deep/A.java", query.candidates().getFirst().relativePath());
    }

    @Test
    void globScopeTraversesAncestorsThatAreNotThemselvesReadableFiles() throws Exception {
        write("src/deep/more/A.java", "class Needle {}\n"); write("src/deep/private.txt", "secret needle"); write("other/hidden.java", "secret needle");
        var scope = policy("src/**/*.java"); assertFalse(scope.permits("src")); assertTrue(scope.mayDescend("src")); assertTrue(scope.mayDescend("src/deep"));
        List<String> reads = new ArrayList<>();
        var snapshot = new TextSnapshotCapture(TextSnapshotCapture.Limits.defaults(), new TextSnapshotCapture.Observation() {
            @Override public void beforeRead(String path) { reads.add(path); }
            @Override public void beforeAttributes(String path) { assertFalse(path.startsWith("other")); }
        }).capture(directory, scope);
        assertEquals("PREPARED", snapshot.status()); assertEquals(List.of("src/deep/more/A.java"), reads);
        assertFalse(snapshot.manifestJson().contains("private")); assertFalse(snapshot.manifestJson().contains("other"));
    }

    @Test
    void conservativePruningSupportsLiteralTrailingSlashBraceAndWildcardScopes() {
        var exact = policy("src/deep/A.java");
        assertTrue(exact.mayDescend("")); assertTrue(exact.mayDescend("src")); assertTrue(exact.mayDescend("src/deep"));
        assertFalse(exact.mayDescend("src2")); assertFalse(exact.mayDescend("src/deep/A.java")); assertFalse(exact.mayDescend("src/other"));
        var trailing = policy("docs/"); assertTrue(trailing.mayDescend("docs/a")); assertTrue(trailing.permits("docs/a/note.md"));
        assertTrue(policy("**/*.java").mayDescend("any/deep/branch"));
        assertTrue(policy("src/{a,b}/**").mayDescend("src/a/deep"));
        assertTrue(policy("src/[ab]?.ts").mayDescend("src"));
        assertTrue(policy("src/**").mayDescend("SRC/deep"));
        assertTrue(QueryPathScope.mayDescend(List.of(List.of("src/**", "docs/**"), List.of("src/deep/**")), "src"));
        assertFalse(QueryPathScope.mayDescend(List.of(List.of("src/**", "docs/**"), List.of("src/deep/**")), "docs"));
        assertTrue(QueryPathScope.mayDescend(List.of(List.of(".")), "any"));
    }

    @Test
    void scopeAndCaptureRejectMalformedPathsPoliciesAndDigests() {
        var scope = policy("src/**");
        for (String invalid : List.of("/src/A.java", "../src/A.java", "src/../A.java", "src//A.java", "src\\A.java", "C:/A.java", "src/\u0000A.java", "src/\ud800")) {
            assertFalse(scope.permits(invalid)); assertFalse(scope.mayDescend(invalid));
        }
        for (String invalid : List.of("/src/**", "../src/**", "C:/src/**", "src/\u0000*", "src/\ud800")) {
            assertThrows(ApiException.class, () -> policy(invalid));
        }
        AtomicBoolean accessed = new AtomicBoolean();
        var capture = new TextSnapshotCapture(TextSnapshotCapture.Limits.defaults(), new TextSnapshotCapture.Observation() {
            @Override public void beforeAttributes(String path) { accessed.set(true); }
        });
        assertThrows(IllegalArgumentException.class, () -> capture.capture(directory, new TextSnapshotCapture.Scope() {
            @Override public boolean permits(String path) { return true; }
            @Override public boolean mayDescend(String path) { return true; }
            @Override public String digest() { return "not-a-sha256"; }
        }));
        assertFalse(accessed.get()); assertThrows(NullPointerException.class, () -> capture.capture(directory, null));
    }

    @Test
    void scopeDigestAndAuthorizedUniverseArePartOfTheManifest() throws Exception {
        write("src/A.java", "class A {}\n");
        var a = policy("src/A.java"); var b = policy("src/**");
        var first = new TextSnapshotCapture().capture(directory, a); var repeat = new TextSnapshotCapture().capture(directory, a);
        var other = new TextSnapshotCapture().capture(directory, b);
        assertEquals(first.manifestDigest(), repeat.manifestDigest()); assertNotEquals(first.manifestDigest(), other.manifestDigest());
        assertTrue(first.manifestJson().contains("\"schemaVersion\":2"));
        assertTrue(first.manifestJson().contains("\"universe\":\"DECLARED_AUTHORIZED_TEXT_SOURCES\""));
        assertTrue(first.manifestJson().contains(a.digest()));
    }

    @Test
    void unrelatedFileAndDirectoryMtimeChangesDoNotChangeAuthorizedProjection() throws Exception {
        write("src/A.java", "class Stable {}\n");
        var scope = policy("src/A.java"); var baseline = new TextSnapshotCapture().capture(directory, scope);
        AtomicBoolean changed = new AtomicBoolean();
        var actual = new TextSnapshotCapture(TextSnapshotCapture.Limits.defaults(), new TextSnapshotCapture.Observation() {
            @Override public void afterRead(String path) throws IOException {
                if (changed.compareAndSet(false, true)) { write("src/not-authorized.txt", "secret"); write("unrelated/deep/secret.md", "secret"); }
            }
            @Override public void beforeAttributes(String path) { assertFalse(path.contains("not-authorized")); assertFalse(path.startsWith("unrelated")); }
        }).capture(directory, scope);
        assertTrue(changed.get()); assertEquals("PREPARED", actual.status());
        assertEquals(baseline.manifestJson(), actual.manifestJson()); assertEquals(baseline.manifestDigest(), actual.manifestDigest());
    }

    @Test
    void addingAnAuthorizedMemberDuringCaptureFailsWithoutInventingAFilePath() throws Exception {
        write("src/A.java", "class A {}\n"); AtomicBoolean changed = new AtomicBoolean();
        var snapshot = new TextSnapshotCapture(TextSnapshotCapture.Limits.defaults(), new TextSnapshotCapture.Observation() {
            @Override public void afterRead(String path) throws IOException { if (changed.compareAndSet(false, true)) write("src/B.java", "class B {}\n"); }
        }).capture(directory, policy("src/**"));
        assertEquals("FAILED", snapshot.status()); assertTrue(snapshot.gaps().contains("SOURCE_CHANGED_DURING_CAPTURE"));
        assertFalse(snapshot.manifestJson().contains("capture-root")); assertTrue(new QueryCoordinator().keyword(snapshot, "class").candidates().isEmpty());
    }

    @Test
    void deletingAnAuthorizedMemberDuringCaptureFails() throws Exception {
        write("src/A.java", "class A {}\n"); write("src/B.java", "class B {}\n"); AtomicBoolean changed = new AtomicBoolean();
        var snapshot = new TextSnapshotCapture(TextSnapshotCapture.Limits.defaults(), new TextSnapshotCapture.Observation() {
            @Override public void afterRead(String path) throws IOException { if (changed.compareAndSet(false, true)) Files.delete(directory.resolve("src/B.java")); }
        }).capture(directory, policy("src/**"));
        assertEquals("FAILED", snapshot.status()); assertTrue(snapshot.coverage().reasonCounts().containsKey("SOURCE_CHANGED_DURING_CAPTURE"));
    }

    @Test
    void sensitivePathsBecomeOneAnonymousCoverageGapRatherThanNamesOrCounts() throws Exception {
        write("public.txt", "public"); write("credentials.txt", "private"); write("credentials.json", "private"); write(".env", "private");
        write("target/generated.java", "private"); write(".hidden/private.md", "private");
        var snapshot = new TextSnapshotCapture(TextSnapshotCapture.Limits.defaults(), new TextSnapshotCapture.Observation() {
            @Override public void beforeAttributes(String path) { assertFalse(path.contains("credentials")); assertFalse(path.contains(".env")); }
            @Override public void beforeRead(String path) { assertEquals("public.txt", path); }
            @Override public void beforeDirectory(String path) { assertEquals("", path); }
        }).capture(directory, policy("**"));
        assertEquals("PARTIAL", snapshot.status()); assertTrue(snapshot.coverage().enumerationComplete()); assertFalse(snapshot.coverage().sourceSetComplete());
        assertEquals(List.of("public.txt"), snapshot.entries().stream().map(TextSnapshotCapture.Entry::relativePath).toList());
        assertEquals(1, snapshot.coverage().candidateCount()); assertEquals(0, snapshot.coverage().omittedCount());
        assertEquals(1, snapshot.coverage().reasonCounts().get("SENSITIVE_EXCLUDED"));
        for (String hidden : List.of("credentials", ".env", "target", ".hidden", "private")) assertFalse(snapshot.manifestJson().contains(hidden));
    }

    @Test
    void authorizedReadFailureRemainsPartialAndVisibleWhileDeniedSourcesDoNotAppear() throws Exception {
        write("src/A.java", "needle"); write("outside/secret.md", "needle");
        var snapshot = new TextSnapshotCapture(TextSnapshotCapture.Limits.defaults(), new TextSnapshotCapture.Observation() {
            @Override public void beforeRead(String path) throws IOException { throw new IOException("simulated private error message"); }
            @Override public void beforeAttributes(String path) { assertFalse(path.startsWith("outside")); }
        }).capture(directory, policy("src/A.java"));
        assertEquals("PARTIAL", snapshot.status()); assertTrue(snapshot.coverage().enumerationComplete()); assertFalse(snapshot.coverage().sourceSetComplete());
        assertEquals(1, snapshot.coverage().failedCount()); assertEquals("READ_DENIED", snapshot.entries().getFirst().reason());
        assertFalse(snapshot.manifestJson().contains("outside")); assertFalse(snapshot.manifestJson().contains("private error"));
        var query = new QueryCoordinator().keyword(snapshot, "needle"); assertEquals("PARTIAL", query.status()); assertTrue(query.candidates().isEmpty());
    }

    @Test
    void authorizedAncestorFailureIsAnAnonymousEnumerationGap() throws Exception {
        write("src/deep/A.java", "needle");
        var snapshot = new TextSnapshotCapture(TextSnapshotCapture.Limits.defaults(), new TextSnapshotCapture.Observation() {
            @Override public void beforeDirectory(String path) throws IOException { if (path.equals("src/deep")) throw new IOException("private"); }
        }).capture(directory, policy("src/deep/A.java"));
        assertEquals("PARTIAL", snapshot.status()); assertFalse(snapshot.coverage().enumerationComplete());
        assertEquals(List.of("DIRECTORY_UNREADABLE"), snapshot.gaps()); assertTrue(snapshot.entries().isEmpty());
        assertFalse(snapshot.manifestJson().contains("src/deep")); assertFalse(snapshot.manifestJson().contains("private"));
    }

    @Test
    void scopedOutSourcesDoNotConsumeFileOrDirectoryLimits() throws Exception {
        write("src/A.java", "a"); for (int index = 0; index < 20; index++) write("outside" + index + "/secret.md", "secret");
        var limits = new TextSnapshotCapture.Limits(32, 32, 1, 2, 2, Duration.ofSeconds(5));
        var snapshot = new TextSnapshotCapture(limits).capture(directory, policy("src/A.java"));
        assertEquals("PREPARED", snapshot.status()); assertEquals(1, snapshot.coverage().capturedCount());
        assertEquals(1, snapshot.coverage().capturedBytes()); assertTrue(snapshot.gaps().isEmpty());
    }

    @Test
    void onlyResolvedSubjectsCanProjectLocalCaptureScopes() throws Exception {
        write("src/A.java", "a"); var scope = policy("src/A.java");
        QuerySubject task = QuerySubject.resolvedTask("project-a", "task-a", "a".repeat(64), "binding-a", 1, "node-a", 1,
            directory.toString(), "b".repeat(64), "c".repeat(64), scope);
        assertEquals(scope.digest(), task.captureScope().digest()); assertTrue(task.mayDescend("src"));
        assertEquals(1, new TextSnapshotCapture().capture(directory, task.captureScope()).coverage().capturedCount());
        QuerySubject project = QuerySubject.resolvedProject("project-a", "a".repeat(64), "binding-a", 1, "node-a", 1, directory.toString());
        assertTrue(project.captureScope().permits("docs/a.md")); assertFalse(project.captureScope().permits("../a.md"));
        assertThrows(ApiException.class, () -> QuerySubject.localOwner().captureScope());
        assertThrows(ApiException.class, () -> QuerySubject.projectGrant("project-a", "grant-a").captureScope());
    }

    private static TaskQueryPolicy policy(String... patterns) {
        Map<String, Object> contract = obj("id", "scope-contract", "version", 1, "confirmed", true, "scope", List.of(patterns), "permissions", List.of("read", "search"));
        return TaskQueryPolicy.resolve(contract, obj("version", 1, "queryPermissions", TaskQueryPolicy.snapshot(contract, 1)));
    }

    private void write(String path, String text) throws IOException {
        Path file = directory.resolve(path); Files.createDirectories(file.getParent()); Files.writeString(file, text, StandardCharsets.UTF_8);
    }
}
