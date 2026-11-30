package dev.agentworkbench;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

class SourceSnapshotMetadataTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String CAPTURE = "00000000-0000-0000-0000-000000000001";
    private static final String SNAPSHOT = "00000000-0000-0000-0000-000000000002";
    private static final String TASK = "task-1";
    private static final String AUTHORITY = "a".repeat(64);
    private static final String HASH = "b".repeat(64);
    private static final String SCOPE = "c".repeat(64);

    @Test
    void emptyCompleteSnapshotHasStableCanonicalMetadata() throws Exception {
        ObjectNode manifest = manifest(); String json = MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(manifest);
        String canonical = SourceSnapshotMetadata.canonicalJson(json);
        assertNotEquals(json, canonical); assertTrue(canonical.startsWith("{\"authorityDigest\":"));
        SourceSnapshotMetadata.Validated validated = validate(manifest, json);
        assertEquals(canonical, validated.manifestJson());
        assertEquals(encode(manifest.get("coverage")), validated.coverageJson());
        assertEquals(SourceSnapshotMetadata.digest(canonical), validated.manifestDigest());
        assertEquals(canonical, SourceSnapshotMetadata.canonicalJson(canonical));
    }

    @Test
    void repositoryWorkspaceCanBindAllRolesAndRequiredLookups() {
        ObjectNode manifest = manifest();
        manifest.set("workspace", MAPPER.createObjectNode().put("kind", "REPOSITORY_BINDING").put("bindingId", "binding-1").put("identityDigest", HASH));
        addCaptured(manifest, "source-1", "src/组件😀.tsx", "SOURCE", 12);
        addCaptured(manifest, "metadata-1", "package.json", "RESOLUTION_METADATA", 17);
        addCaptured(manifest, "lib-1", "typescript/lib.es5.d.ts", "LIB", 25);
        for (JsonNode file : manifest.withArray("files")) addLookup(manifest, file.get("path").textValue(), file.get("role").textValue(), true, "FOUND", file.get("sourceId").textValue());
        coverage(manifest).put("candidateCount", 3).put("capturedCount", 3);
        assertNotNull(validate(manifest));
    }

    @Test
    void selectedTaskWorkspaceAndNonrequiredMissingLookupRemainComplete() {
        ObjectNode manifest = manifest(); ((ObjectNode) manifest.get("workspace")).put("selectionKind", "SELECTED");
        addLookup(manifest, "optional.d.ts", "SOURCE", false, "MISSING", null);
        assertNotNull(validate(manifest));
    }

    @Test
    void partialSnapshotPreservesOmittedRolesAndDependencyGap() {
        ObjectNode manifest = manifest();
        addCaptured(manifest, "source-1", "src/a.ts", "SOURCE", 0);
        addOmitted(manifest, "metadata-1", "package.json", "RESOLUTION_METADATA");
        addLookup(manifest, "package.json", "RESOLUTION_METADATA", true, "OMITTED", "metadata-1");
        coverage(manifest).put("status", "PARTIAL").put("candidateCount", 2).put("capturedCount", 1).put("omissionCount", 2)
            .put("sourceSetComplete", false).put("dependencyClosureComplete", false);
        addGap(manifest, "node_modules", "DIRECTORY_UNREADABLE", "DEPENDENCY_CLOSURE");
        assertNotNull(validate(manifest));
    }

    @Test
    void dependencyOnlyGapDoesNotInventMissingSourceSet() {
        ObjectNode manifest = manifest();
        addLookup(manifest, "missing-package.json", "RESOLUTION_METADATA", true, "MISSING", null);
        coverage(manifest).put("status", "PARTIAL").put("dependencyClosureComplete", false);
        assertNotNull(validate(manifest));
        addOmitted(manifest, "lib-1", "typescript/lib.es5.d.ts", "LIB");
        coverage(manifest).put("candidateCount", 1).put("omissionCount", 1);
        assertNotNull(validate(manifest));
    }

    @Test
    void registrationHeadersAndWorkspaceUnionMustMatchHostArguments() {
        for (Consumer<ObjectNode> change : List.<Consumer<ObjectNode>>of(
            value -> value.put("captureId", SNAPSHOT), value -> value.put("snapshotId", CAPTURE),
            value -> value.put("taskId", "another-task"), value -> value.put("authorityDigest", HASH),
            value -> ((ObjectNode) value.get("workspace")).put("taskId", "another-task"),
            value -> ((ObjectNode) value.get("workspace")).put("bindingId", "invented-binding"),
            value -> ((ObjectNode) value.get("workspace")).put("kind", "OTHER"),
            value -> ((ObjectNode) value.get("workspace")).put("selectionKind", "INFERRED"))) {
            ObjectNode manifest = manifest(); change.accept(manifest); rejected(manifest);
        }
        ObjectNode manifest = manifest();
        assertRejected(() -> SourceSnapshotMetadata.validate("00000000-0000-0000-0000-00000000000A", TASK, AUTHORITY, SNAPSHOT,
            encode(manifest), encode(manifest.get("coverage")), SourceSnapshotMetadata.digest(encode(manifest))));
    }

    @Test
    void requiredVersionViewFieldsAndUnknownPayloadFieldsAreRejected() {
        for (Consumer<ObjectNode> change : List.<Consumer<ObjectNode>>of(
            value -> value.remove("scopeDigest"), value -> value.put("schemaVersion", 2),
            value -> value.put("content", "private source"), value -> value.put("bytes", "cHJpdmF0ZQ=="),
            value -> ((ObjectNode) value.get("view")).put("text", "private source"),
            value -> ((ObjectNode) value.get("view")).put("engine", "project-plugin"),
            value -> ((ObjectNode) value.get("view")).put("engineVersion", "5.8.0"),
            value -> ((ObjectNode) value.get("view")).put("protocolVersion", 2),
            value -> ((ObjectNode) value.get("view")).put("optionsDigest", "invalid"),
            value -> ((ObjectNode) value.get("view")).remove("libraryManifestDigest"))) {
            ObjectNode manifest = manifest(); change.accept(manifest); rejected(manifest);
        }
    }

    @Test
    void countsFlagsAndCoverageStatusCannotContradictObservedRecords() {
        for (Consumer<ObjectNode> change : List.<Consumer<ObjectNode>>of(
            value -> coverage(value).put("candidateCount", 1), value -> coverage(value).put("capturedCount", 1),
            value -> coverage(value).put("omissionCount", 1), value -> coverage(value).put("scopeDigest", HASH),
            value -> coverage(value).put("universe", "ENTIRE_PROJECT"), value -> coverage(value).put("status", "READY"),
            value -> coverage(value).put("status", "PARTIAL"),
            value -> coverage(value).put("status", "PARTIAL").put("sourceSetComplete", false),
            value -> coverage(value).put("enumerationComplete", false),
            value -> { addLookup(value, "missing.d.ts", "SOURCE", true, "MISSING", null); },
            value -> { addGap(value, "src", "ENUMERATION_FAILED", "BOTH"); coverage(value).put("omissionCount", 1); })) {
            ObjectNode manifest = manifest(); change.accept(manifest); rejected(manifest);
        }
    }

    @Test
    void omittedRecordsAndGapsPreventCompleteClaims() {
        ObjectNode omitted = manifest(); addOmitted(omitted, "source-1", "src/a.ts", "SOURCE");
        coverage(omitted).put("candidateCount", 1).put("omissionCount", 1); rejected(omitted);
        coverage(omitted).put("status", "PARTIAL").put("sourceSetComplete", false).put("dependencyClosureComplete", false);
        assertNotNull(validate(omitted));
        ((ObjectNode) omitted.withArray("files").get(0)).put("byteLength", 0); rejected(omitted);

        ObjectNode gap = manifest(); addGap(gap, "src", "ENUMERATION_FAILED", "SOURCE_SET");
        coverage(gap).put("status", "PARTIAL").put("sourceSetComplete", false).put("omissionCount", 1);
        assertNotNull(validate(gap));
        ((ObjectNode) coverage(gap).withArray("gaps").get(0)).put("reason", "SILENT_SKIP"); rejected(gap);
    }

    @Test
    void fileIdentitiesPathsAndObjectReferencesAreClosed() {
        for (String path : List.of("/root/a.ts", "C:/a.ts", "a\\b.ts", "../a.ts", "src/./a.ts", "src//a.ts", "src/a.ts/", ".git/config", "src/\n/a.ts", "a:b.ts")) {
            ObjectNode manifest = manifest(); addCaptured(manifest, "file-1", path, "SOURCE", 0);
            coverage(manifest).put("candidateCount", 1).put("capturedCount", 1); rejected(manifest);
        }
        for (Consumer<ObjectNode> change : List.<Consumer<ObjectNode>>of(
            value -> file(value).put("role", "PROJECT_LIB"), value -> file(value).put("state", "READY"),
            value -> file(value).put("objectId", "sha256:" + AUTHORITY), value -> file(value).put("contentSha256", HASH.toUpperCase(Locale.ROOT)),
            value -> file(value).put("byteLength", -1), value -> file(value).put("byteLength", 2L * 1024 * 1024 + 1),
            value -> file(value).put("sourceText", "private source"), value -> file(value).remove("sourceId"))) {
            ObjectNode manifest = oneFile(); change.accept(manifest); rejected(manifest);
        }
        ObjectNode collision = oneFile(); addCaptured(collision, "file-2", "SRC/A.TS", "SOURCE", 0);
        coverage(collision).put("candidateCount", 2).put("capturedCount", 2); rejected(collision);
        ObjectNode duplicate = oneFile(); addCaptured(duplicate, "file-1", "src/b.ts", "SOURCE", 0);
        coverage(duplicate).put("candidateCount", 2).put("capturedCount", 2); rejected(duplicate);
    }

    @Test
    void lookupsMustReferenceCapturedFileOfTheSamePathAndRole() {
        for (Consumer<ObjectNode> change : List.<Consumer<ObjectNode>>of(
            value -> lookup(value).put("sourceId", "foreign"), value -> lookup(value).put("path", "src/b.ts"),
            value -> lookup(value).put("role", "LIB"), value -> lookup(value).put("status", "SKIPPED"),
            value -> lookup(value).put("required", "true"), value -> lookup(value).put("status", "MISSING"),
            value -> value.withArray("lookups").add(lookup(value).deepCopy()))) {
            ObjectNode manifest = oneFile(); addLookup(manifest, "src/a.ts", "SOURCE", true, "FOUND", "file-1");
            change.accept(manifest); rejected(manifest);
        }
    }

    @Test
    void capturedFilesCannotBeMissingOrOmittedByAnOptionalLookup() {
        for (String status : List.of("MISSING", "OMITTED")) {
            ObjectNode manifest = oneFile(); addLookup(manifest, "src/a.ts", "SOURCE", false, status, null);
            rejected(manifest);
            lookup(manifest).put("path", "SRC/A.TS"); rejected(manifest);
            lookup(manifest).put("path", "src/a.ts").put("sourceId", "file-1"); rejected(manifest);
        }
        ObjectNode captured = oneFile(); addLookup(captured, "src/a.ts", "SOURCE", false, "FOUND", "file-1");
        assertNotNull(validate(captured));
    }

    @Test
    void omittedLookupRequiresTheCorrespondingOmittedFileAndSourceId() {
        ObjectNode omitted = omittedFile(); addLookup(omitted, "src/a.ts", "SOURCE", true, "OMITTED", "file-1");
        assertNotNull(validate(omitted));
        for (Consumer<ObjectNode> change : List.<Consumer<ObjectNode>>of(
            value -> lookup(value).putNull("sourceId"), value -> lookup(value).put("sourceId", "foreign"),
            value -> lookup(value).put("path", "src/b.ts"), value -> lookup(value).put("path", "SRC/A.TS"),
            value -> lookup(value).put("role", "LIB"), value -> lookup(value).put("status", "FOUND"),
            value -> lookup(value).put("status", "MISSING").putNull("sourceId"))) {
            ObjectNode manifest = omitted.deepCopy(); change.accept(manifest); rejected(manifest);
        }
        ObjectNode absent = manifest(); addLookup(absent, "src/a.ts", "SOURCE", false, "OMITTED", null); rejected(absent);
        ObjectNode optionalOmitted = omittedFile(); addLookup(optionalOmitted, "src/a.ts", "SOURCE", false, "OMITTED", "file-1");
        assertNotNull(validate(optionalOmitted));
    }

    @Test
    void eachOmittedFileNeedsASealedReasonAndCapturedFilesNeedNullReason() {
        for (Consumer<ObjectNode> change : List.<Consumer<ObjectNode>>of(
            value -> file(value).remove("reason"), value -> file(value).put("reason", "UNREADABLE"),
            value -> file(value).put("reason", "NONE"))) {
            ObjectNode captured = oneFile(); change.accept(captured); rejected(captured);
        }
        for (Consumer<ObjectNode> change : List.<Consumer<ObjectNode>>of(
            value -> file(value).remove("reason"), value -> file(value).putNull("reason"),
            value -> file(value).put("reason", ""), value -> file(value).put("reason", "SILENT_SKIP"),
            value -> file(value).put("reason", "DIRECTORY_UNREADABLE"), value -> file(value).put("reason", "ENUMERATION_FAILED"),
            value -> file(value).put("reason", false))) {
            ObjectNode omitted = omittedFile(); change.accept(omitted); rejected(omitted);
        }
        for (String reason : List.of("FILE_LIMIT", "BYTE_LIMIT", "UNSUPPORTED_FILE_TYPE", "EXCLUDED_SENSITIVE", "CHANGED_DURING_CAPTURE",
            "SYMLINK_OR_REPARSE", "SPECIAL_FILE", "UNSUPPORTED_ENCODING", "UNREADABLE", "PATH_COLLISION")) {
            ObjectNode omitted = omittedFile(); file(omitted).put("reason", reason); assertNotNull(validate(omitted));
        }
    }

    @Test
    void canonicalCoverageAndManifestDigestBindThePersistedBytes() {
        ObjectNode manifest = manifest(); String json = encode(manifest), coverage = encode(manifest.get("coverage")), digest = SourceSnapshotMetadata.digest(json);
        assertRejected(() -> SourceSnapshotMetadata.validate(CAPTURE, TASK, AUTHORITY, SNAPSHOT, json, coverage, HASH));
        ObjectNode foreignCoverage = (ObjectNode) manifest.get("coverage").deepCopy(); foreignCoverage.put("scopeDigest", HASH);
        assertRejected(() -> SourceSnapshotMetadata.validate(CAPTURE, TASK, AUTHORITY, SNAPSHOT, json, encode(foreignCoverage), digest));
        assertNotNull(SourceSnapshotMetadata.validate(CAPTURE, TASK, AUTHORITY, SNAPSHOT, "  " + json + "\n", "\n" + coverage + " ", digest));
    }

    @Test
    void strictParserRejectsDuplicateTrailingFloatingAndOverflowedInput() {
        for (String json : List.of("{\"a\":1,\"a\":1}", "{} {}", "{\"n\":1.0}", "{\"n\":9223372036854775808}",
            "{\"n\":-9223372036854775809}", "[]", "null", "{\"path\":\"\\uD800\"}", "{\"\\uDC00\":0}", "{\"path\":\"" + '\uD800' + "\"}")) {
            assertRejected(() -> SourceSnapshotMetadata.canonicalJson(json));
        }
        assertEquals("{\"max\":9223372036854775807,\"min\":-9223372036854775808}",
            SourceSnapshotMetadata.canonicalJson("{\"min\":-9223372036854775808,\"max\":9223372036854775807}"));
        assertRejected(() -> SourceSnapshotMetadata.canonicalJson("{\"a\":\"" + "中".repeat(400_000) + "\"}"));
        assertRejected(() -> SourceSnapshotMetadata.canonicalJson("{\"a\":".repeat(40) + "0" + "}".repeat(40)));
    }

    @Test
    void totalCapturedByteBudgetAndArrayCardinalityAreBounded() {
        ObjectNode manifest = manifest();
        for (int index = 0; index < 9; index++) addCaptured(manifest, "file-" + index, "src/" + index + ".ts", "SOURCE", 2L * 1024 * 1024);
        coverage(manifest).put("candidateCount", 9).put("capturedCount", 9); rejected(manifest);
        ObjectNode tooMany = manifest(); for (int index = 0; index <= 10_000; index++) tooMany.withArray("lookups").add(MAPPER.createObjectNode());
        rejected(tooMany);
    }

    @Test
    void v2SeparatesProjectAndLibraryPathsWithoutChangingLegacyV1() {
        ObjectNode manifest = v2();
        addCaptured(manifest, "project", "lib.es5.d.ts", "SOURCE", 4);
        addCaptured(manifest, "library", "lib.es5.d.ts", "LIB", 8);
        ((ObjectNode) manifest.withArray("files").get(0)).put("namespace", "PROJECT");
        ((ObjectNode) manifest.withArray("files").get(1)).put("namespace", "LIB");
        addLookup(manifest, "lib.es5.d.ts", "SOURCE", true, "FOUND", "project");
        addLookup(manifest, "lib.es5.d.ts", "LIB", true, "FOUND", "library");
        ((ObjectNode) manifest.withArray("lookups").get(0)).put("namespace", "PROJECT");
        ((ObjectNode) manifest.withArray("lookups").get(1)).put("namespace", "LIB");
        coverage(manifest).put("candidateCount", 2).put("capturedCount", 2);
        assertNotNull(validate(manifest));
        manifest.put("schemaVersion", 1); ((ObjectNode) manifest.get("view")).put("protocolVersion", 1);
        rejected(manifest);
    }

    @Test
    void v2RejectsMismatchedNamespaceUnknownFieldsAndRoleCollisions() {
        for (Consumer<ObjectNode> change : List.<Consumer<ObjectNode>>of(
            value -> file(value).remove("namespace"), value -> file(value).put("namespace", "LIB"),
            value -> file(value).put("namespace", "project"), value -> file(value).put("extra", true),
            value -> file(value).put("role", "LIB"), value -> file(value).put("role", "RESOLUTION_METADATA"),
            value -> ((ObjectNode) value.get("view")).put("protocolVersion", 1))) {
            ObjectNode manifest = v2(); addCaptured(manifest, "one", "src/a.ts", "SOURCE", 1);
            file(manifest).put("namespace", "PROJECT"); coverage(manifest).put("candidateCount", 1).put("capturedCount", 1);
            change.accept(manifest); rejected(manifest);
        }
        ObjectNode collision = v2();
        addCaptured(collision, "source", "package.json", "SOURCE", 1); file(collision).put("namespace", "PROJECT");
        addCaptured(collision, "metadata", "package.json", "RESOLUTION_METADATA", 1);
        ((ObjectNode) collision.withArray("files").get(1)).put("namespace", "PROJECT");
        coverage(collision).put("candidateCount", 2).put("capturedCount", 2); rejected(collision);
    }

    @Test
    void v2ResolutionMetadataCanOnlyContainPackageJsonInProjectNamespace() {
        ObjectNode manifest = v2(); addCaptured(manifest, "metadata", "node_modules/a/package.json", "RESOLUTION_METADATA", 1);
        file(manifest).put("namespace", "PROJECT"); coverage(manifest).put("candidateCount", 1).put("capturedCount", 1);
        assertNotNull(validate(manifest));
        file(manifest).put("path", "tsconfig.json"); rejected(manifest);
    }

    @Test
    void v2DependencyPolicyGapPreservesTrueEnumerationWithoutInventingClosure() {
        ObjectNode manifest = v2();
        coverage(manifest).put("status", "PARTIAL").put("omissionCount", 1).put("dependencyClosureComplete", false);
        addGap(manifest, "capture-policy", "DEPENDENCY_CLOSURE_UNPROVEN", "DEPENDENCY_CLOSURE");
        assertNotNull(validate(manifest));
        for (Consumer<ObjectNode> change : List.<Consumer<ObjectNode>>of(
            value -> ((ObjectNode) coverage(value).withArray("gaps").get(0)).put("path", "not-the-policy"),
            value -> ((ObjectNode) coverage(value).withArray("gaps").get(0)).put("impact", "SOURCE_SET"),
            value -> coverage(value).put("dependencyClosureComplete", true),
            value -> value.put("schemaVersion", 1))) {
            ObjectNode changed = manifest.deepCopy(); change.accept(changed); rejected(changed);
        }
        manifest.put("schemaVersion", 1); ((ObjectNode) manifest.get("view")).put("protocolVersion", 1); rejected(manifest);
    }

    @Test
    void v2LookupCannotCrossNamespacesOrInventMissingCapturedPaths() {
        ObjectNode manifest = v2(); addCaptured(manifest, "source", "lib.es5.d.ts", "SOURCE", 1);
        file(manifest).put("namespace", "PROJECT"); coverage(manifest).put("candidateCount", 1).put("capturedCount", 1);
        addLookup(manifest, "lib.es5.d.ts", "SOURCE", true, "FOUND", "source"); lookup(manifest).put("namespace", "PROJECT");
        assertNotNull(validate(manifest));
        lookup(manifest).put("namespace", "LIB"); rejected(manifest);
        lookup(manifest).put("namespace", "PROJECT").put("status", "MISSING").putNull("sourceId"); rejected(manifest);
    }

    private static ObjectNode v2() {
        ObjectNode manifest = manifest(); manifest.put("schemaVersion", 2); ((ObjectNode) manifest.get("view")).put("protocolVersion", 2); return manifest;
    }

    private static ObjectNode manifest() {
        ObjectNode node = MAPPER.createObjectNode().put("schemaVersion", 1).put("captureId", CAPTURE).put("snapshotId", SNAPSHOT)
            .put("taskId", TASK).put("authorityDigest", AUTHORITY).put("scopeDigest", SCOPE);
        node.set("workspace", MAPPER.createObjectNode().put("kind", "TASK_WORKSPACE").put("selectionKind", "TASK_OWNED").put("taskId", TASK).put("identityDigest", HASH));
        node.set("view", MAPPER.createObjectNode().put("protocolVersion", 1).put("engine", "typescript").put("engineVersion", "5.7.2")
            .put("optionsDigest", HASH).put("libraryManifestDigest", HASH));
        node.set("files", MAPPER.createArrayNode()); node.set("lookups", MAPPER.createArrayNode());
        ObjectNode coverage = MAPPER.createObjectNode().put("schemaVersion", 1).put("status", "COMPLETE").put("universe", "EFFECTIVE_AUTHORIZED_SCOPE")
            .put("scopeDigest", SCOPE).put("candidateCount", 0).put("capturedCount", 0).put("omissionCount", 0)
            .put("enumerationComplete", true).put("sourceSetComplete", true).put("dependencyClosureComplete", true);
        coverage.set("gaps", MAPPER.createArrayNode()); node.set("coverage", coverage); return node;
    }

    private static ObjectNode oneFile() {
        ObjectNode node = manifest(); addCaptured(node, "file-1", "src/a.ts", "SOURCE", 0);
        coverage(node).put("candidateCount", 1).put("capturedCount", 1); return node;
    }

    private static ObjectNode omittedFile() {
        ObjectNode node = manifest(); addOmitted(node, "file-1", "src/a.ts", "SOURCE");
        coverage(node).put("status", "PARTIAL").put("candidateCount", 1).put("omissionCount", 1)
            .put("sourceSetComplete", false).put("dependencyClosureComplete", false); return node;
    }

    private static void addCaptured(ObjectNode manifest, String sourceId, String path, String role, long bytes) {
        manifest.withArray("files").add(MAPPER.createObjectNode().put("sourceId", sourceId).put("path", path).put("role", role).put("state", "CAPTURED")
            .putNull("reason").put("byteLength", bytes).put("contentSha256", HASH).put("objectId", "sha256:" + HASH));
    }

    private static void addOmitted(ObjectNode manifest, String sourceId, String path, String role) {
        manifest.withArray("files").add(MAPPER.createObjectNode().put("sourceId", sourceId).put("path", path).put("role", role).put("state", "OMITTED")
            .put("reason", "UNREADABLE").putNull("byteLength").putNull("contentSha256").putNull("objectId"));
    }

    private static void addLookup(ObjectNode manifest, String path, String role, boolean required, String status, String sourceId) {
        ObjectNode node = MAPPER.createObjectNode().put("path", path).put("role", role).put("required", required).put("status", status);
        if (sourceId == null) node.putNull("sourceId"); else node.put("sourceId", sourceId);
        manifest.withArray("lookups").add(node);
    }

    private static void addGap(ObjectNode manifest, String path, String reason, String impact) {
        coverage(manifest).withArray("gaps").add(MAPPER.createObjectNode().put("path", path).put("reason", reason).put("impact", impact));
    }

    private static ObjectNode coverage(ObjectNode manifest) { return (ObjectNode) manifest.get("coverage"); }
    private static ObjectNode file(ObjectNode manifest) { return (ObjectNode) manifest.withArray("files").get(0); }
    private static ObjectNode lookup(ObjectNode manifest) { return (ObjectNode) manifest.withArray("lookups").get(0); }
    private static String encode(JsonNode node) { return SourceSnapshotMetadata.canonicalJson(node.toString()); }
    private static SourceSnapshotMetadata.Validated validate(ObjectNode manifest) { return validate(manifest, manifest.toString()); }

    private static SourceSnapshotMetadata.Validated validate(ObjectNode manifest, String json) {
        return SourceSnapshotMetadata.validate(CAPTURE, TASK, AUTHORITY, SNAPSHOT, json, manifest.get("coverage").toString(), SourceSnapshotMetadata.digest(encode(manifest)));
    }

    private static void rejected(ObjectNode manifest) { assertRejected(() -> validate(manifest)); }
    private static void assertRejected(org.junit.jupiter.api.function.Executable action) { assertEquals(400, assertThrows(ApiException.class, action).status()); }

}
