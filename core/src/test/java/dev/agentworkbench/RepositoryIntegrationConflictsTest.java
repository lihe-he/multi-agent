package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static dev.agentworkbench.Json.map;
import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.Json.objects;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RepositoryIntegrationConflictsTest {
    private static final String LOCK = "{\"lockfileVersion\":3,\"packages\":{\"\":{\"name\":\"demo\"}}}";
    @TempDir Path directory;

    @ParameterizedTest
    @ValueSource(strings = {"null", "[]", "{} {}", "{} trailing", "{\"dependencies\":{},\"dependencies\":{}}",
        "{\"dependencies\":{\"a\":\"1\",\"a\":\"2\"}}"})
    void malformedManifestCannotClaimCoverage(String content) throws Exception {
        assertInsufficient(inspect(content, LOCK), "package.json", "INVALID_JSON");
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "{\"lockfileVersion\":3,\"packages\":{\"\":{}}} {}"})
    void malformedLockfileCannotClaimCoverage(String content) throws Exception {
        assertInsufficient(inspect("{}", content), "package-lock.json", "INVALID_JSON");
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"dependencies\":null}", "{\"peerDependencies\":[]}", "{\"devDependencies\":{\"a\":42}}",
        "{\"optionalDependencies\":{\"a\":null}}", "{\"dependencies\":{\"\":\"1\"}}"})
    void invalidDependencyTypesAreNotTreatedAsAbsent(String content) throws Exception {
        assertInsufficient(inspect(content, LOCK), "package.json", "UNSUPPORTED_FORMAT");
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"lockfileVersion\":2,\"packages\":{\"\":{\"dependencies\":false}}}",
        "{\"lockfileVersion\":3,\"packages\":{\"\":{\"peerDependencies\":{\"b\":{}}}}}",
        "{\"lockfileVersion\":3.00000000000000001,\"packages\":{\"\":{\"name\":\"demo\"}}}"})
    void malformedLockfileFieldsDoNotHideConflicts(String lock) throws Exception {
        assertInsufficient(inspect("{}", lock), "package-lock.json", "UNSUPPORTED_FORMAT");
    }

    @Test
    void emptyRootPackageAndExplicitEmptyVersionStillDetectMissingDependency() throws Exception {
        Map<String, Object> result = inspect("{\"dependencies\":{\"alpha\":\"\"}}", "{\"lockfileVersion\":2,\"packages\":{\"\":{}}}");
        assertEquals("CHECKED", map(result, "coverage").get("status"));
        assertEquals(1, objects(result.get("warnings")).size());
        assertEquals("alpha", objects(result.get("warnings")).getFirst().get("packageName"));
    }

    @Test
    void selectedMigrationsAreComparedWithEachOtherAndRewritesAreAudited() {
        String old = RepositoryIntegrationFiles.sha256("SELECT 1;".getBytes(StandardCharsets.UTF_8));
        String next = RepositoryIntegrationFiles.sha256("SELECT 2;".getBytes(StandardCharsets.UTF_8));
        var result = migrations(List.of(
            obj("path", "db/migration/V1__a.sql", "afterExists", true, "afterBlob", old, "afterSha256", old),
            obj("path", "db/migration/V01.0__b.sql", "afterExists", true, "afterBlob", next, "afterSha256", next),
            obj("path", "db/migration/V2__c.sql", "beforeExists", true, "beforeBlob", old, "beforeSha256", old,
                "afterExists", true, "afterBlob", next, "afterSha256", next),
            obj("path", "db/migration/V3__d.sql", "beforeExists", true, "beforeBlob", old, "beforeSha256", old,
                "afterExists", true, "afterBlob", old, "afterSha256", old),
            obj("path", "reports/V3__unrelated.sql", "afterExists", true)), false);
        assertEquals("CHECKED", map(result, "coverage").get("status"));
        assertEquals(4, map(result, "coverage").get("checkedPairs"));
        assertEquals(List.of("SQL_MIGRATION_VERSION_CONFLICT", "SQL_MIGRATION_REWRITTEN"),
            objects(result.get("warnings")).stream().map(warning -> warning.get("kind")).toList());
    }

    @ParameterizedTest
    @ValueSource(strings = {"V1..2__bad.sql", "V1__.sql", "V1x__bad.sql", "R__refresh.sql"})
    void unsupportedMigrationReportsCoverageGap(String name) {
        String path = "db/migration/" + name;
        assertInsufficient(migrations(List.of(obj("path", path, "afterExists", true)), false), path, "UNSUPPORTED_FORMAT");
    }

    @Test
    void migrationStructureLimitStillAllowsSubsequentVersionChecks() {
        String digest = RepositoryIntegrationFiles.sha256("SELECT 1;".getBytes(StandardCharsets.UTF_8));
        var changes = new ArrayList<Map<String, Object>>();
        for (int i = 1; i <= 65; i++) {
            changes.add(obj("path", "db/migration/V" + i + "__orders.sql", "afterExists", true, "afterBlob", digest, "afterSha256", digest));
        }
        changes.add(obj("path", "db/migration/V065__other.sql", "afterExists", true, "afterBlob", digest, "afterSha256", digest));
        var result = migrations(changes, false);
        var coverage = map(result, "coverage");
        assertEquals("INSUFFICIENT_COVERAGE", coverage.get("status"));
        assertEquals(64, coverage.get("checkedPairs"));
        assertEquals(1, objects(coverage.get("issues")).size());
        assertEquals("LIMIT", objects(coverage.get("issues")).getFirst().get("status"));
        assertEquals(List.of("SQL_MIGRATION_VERSION_CONFLICT"), kinds(objects(result.get("warnings"))));
    }

    @Test
    void unreadableMigrationIndexDoesNotClaimNoConflict() {
        String path = "db/migration/V2__insert.sql";
        assertInsufficient(migrations(List.of(obj("path", path, "afterExists", true)), true), path, "READ_FAILED");
    }

    private Map<String, Object> migrations(List<Map<String, Object>> changes, boolean fail) {
        WorkspaceRuntime runtime = new WorkspaceRuntime(new ObjectMapper(), directory.resolve("data").toString()) {
            @Override public byte[] checkpointBlobBytes(String id) {
                byte[] original = "SELECT 1;".getBytes(StandardCharsets.UTF_8);
                return RepositoryIntegrationFiles.sha256(original).equals(id) ? original : "SELECT 2;".getBytes(StandardCharsets.UTF_8);
            }

            @Override public List<String> integrationSqlFiles(String project, Set<String> directories) {
                assertEquals(Set.of("db/migration"), directories);
                if (fail) throw new IllegalStateException("incomplete list");
                return List.of();
            }
        };
        return RepositoryIntegrationConflicts.inspect(runtime, directory.toString(), changes);
    }

    @Test
    void selectedOpenApiChangeReportsRemovedOperationAndNarrowedEnum() throws Exception {
        String before = """
            {"openapi":"3.1.0","paths":{"/orders":{"post":{},"get":{}}},
             "components":{"schemas":{"State":{"enum":["OPEN","CLOSED"]}}}}
            """;
        String after = """
            {"openapi":"3.1.0","paths":{"/orders":{"get":{}}},
             "components":{"schemas":{"State":{"enum":["OPEN"]}}}}
            """;
        var result = contract("docs/openapi.json", before, after);
        assertEquals("CHECKED", map(result, "coverage").get("status"));
        var warnings = objects(result.get("warnings"));
        assertEquals(List.of("OPENAPI_OPERATION_REMOVED", "ENUM_VALUES_REMOVED"),
            warnings.stream().map(item -> item.get("kind")).toList());
        assertEquals("docs/openapi.json · operation:post /orders", warnings.getFirst().get("resource"));
        assertTrue(objects(contract("openapi.json", after, before).get("warnings")).isEmpty());
    }

    @Test
    void operationParameterOverridesAndBodyRequirementsFollowTheSelectedVersion() throws Exception {
        String before = """
            {"openapi":"3.0.4","paths":{"/orders":{
              "parameters":[{"in":"header","name":"X-Shop","required":true}],
              "get":{"parameters":[{"in":"header","name":"x-shop","required":false}]},
              "post":{"requestBody":{}},"put":{}}}}
            """;
        String after = """
            {"openapi":"3.0.4","paths":{"/orders":{
              "parameters":[{"in":"header","name":"x-shop","required":true}],
              "get":{},"post":{"requestBody":{"required":true}},
              "put":{"parameters":[{"in":"query","name":"dryRun"}]}}}}
            """;
        var warnings = objects(contract("openapi.json", before, after).get("warnings"));
        assertEquals(List.of("openapi.json · operation:get /orders", "openapi.json · operation:post /orders"),
            warnings.stream().map(item -> item.get("resource")).toList());
        assertTrue(warnings.stream().allMatch(item -> "OPENAPI_REQUIRED_INPUT_ADDED".equals(item.get("kind"))));
        assertTrue(objects(contract("openapi.json", after, before).get("warnings")).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"$ref\":\"#/components/parameters/filter\"}", "{\"in\":\"path\",\"name\":\"id\"}",
        "{\"in\":\"query\",\"name\":\"filter\",\"required\":\"true\"}"})
    void unresolvedOrMalformedParametersLeaveCoverageIncomplete(String parameter) throws Exception {
        String before = "{\"openapi\":\"3.1.0\",\"paths\":{}}";
        String after = "{\"openapi\":\"3.1.0\",\"paths\":{\"/\":{\"get\":{\"parameters\":[" + parameter + "]}}}}";
        assertInsufficient(contract("openapi.json", before, after), "openapi.json", "UNSUPPORTED_FORMAT");
    }

    @Test
    void removedEnumAndReplacedValuesHaveDifferentReasons() throws Exception {
        String before = """
            {"properties":{"a/b":{"enum":["one","two"]},"item":{"enum":["one"]}}}
            """;
        String after = """
            {"properties":{"a/b":{"enum":["two","three"]},"item":{"type":"string"}}}
            """;
        var warnings = objects(contract("event.schema.json", before, after).get("warnings"));
        assertEquals("event.schema.json · enum:#/properties/a~1b", warnings.getFirst().get("resource"));
        assertEquals(List.of("ENUM_VALUES_REMOVED", "ENUM_DECLARATION_REMOVED"),
            warnings.stream().map(item -> item.get("kind")).toList());
    }

    @Test
    void dependencyWarningsAreBoundedAndDeclareUnreportedChanges() throws Exception {
        Map<String, Object> dependencies = obj();
        for (int i = 0; i < 257; i++) dependencies.put("module" + i, "2");
        var result = inspect(new ObjectMapper().writeValueAsString(obj("dependencies", dependencies)), LOCK);
        assertEquals(256, objects(result.get("warnings")).size());
        var coverage = map(result, "coverage");
        assertEquals("INSUFFICIENT_COVERAGE", coverage.get("status"));
        assertEquals("LIMIT", objects(coverage.get("issues")).getFirst().get("status"));
    }

    @Test
    void configurationWarningsDoNotDiscloseValuesOrConfuseJsonPointerKeys() throws Exception {
        var result = contract("app/config.json", """
            {"service":{"key":"private-example","port":42},"service/key":1}
            """, """
            {"service":{"port":"42"},"service/key":1.0}
            """);
        var warnings = objects(result.get("warnings"));
        assertEquals(2, warnings.size());
        assertEquals("app/config.json · config:/service/key", warnings.getFirst().get("resource"));
        assertEquals("CONFIG_TYPE_CHANGED", warnings.getLast().get("kind"));
        assertTrue(!result.toString().contains("private-example"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"[]", "[null]", "[1]", "[\"a\",\"a\"]"})
    void unsupportedEnumDoesNotClaimCoverage(String values) throws Exception {
        assertInsufficient(contract("task.schema.json", "{}", "{\"enum\":" + values + "}"),
            "task.schema.json", "UNSUPPORTED_FORMAT");
    }

    @Test
    void configDuplicateKeysInvalidateTheProjection() throws Exception {
        assertInsufficient(contract("config.json", "{}", "{\"a\":1,\"a\":2}"), "config.json", "INVALID_JSON");
    }

    @Test
    void requestAndResponseTypesHaveOppositeCompatibilityRules() throws Exception {
        String number = "{\"type\":\"number\"}";
        String integer = "{\"type\":\"integer\"}";
        String compatible = api(number, integer);
        String restrictive = api(integer, number);
        var warnings = openApiWarnings(compatible, restrictive);
        assertEquals(List.of("OPENAPI_REQUEST_SCHEMA_CHANGED", "OPENAPI_RESPONSE_SCHEMA_CHANGED"), kinds(warnings));
        assertTrue(openApiWarnings(restrictive, compatible).isEmpty());
    }

    @Test
    void requiredPropertiesAreComparedAtTheirEscapedArrayPath() throws Exception {
        String old = """
            {"type":"array","items":{"type":"object","properties":{"p~/x":{"type":"string"}}}}
            """;
        String required = old.replace("\"properties\"", "\"required\":[\"p~/x\"],\"properties\"");
        var warnings = openApiWarnings(api(old, required), api(required, old));
        assertEquals(List.of("OPENAPI_REQUEST_FIELD_REQUIRED", "OPENAPI_RESPONSE_FIELD_OPTIONAL"), kinds(warnings));
        assertEquals("openapi.json · operation:post /products · request/content/application~1json/items/properties/p~0~1x",
            warnings.getFirst().get("resource"));
        assertTrue(openApiWarnings(api(required, old), api(old, required)).isEmpty());
    }

    @Test
    void responseRemovalReportsTheNearestRemovedAncestorOnce() throws Exception {
        String order = """
            {"type":"object","properties":{"id":{"type":"string"},"nested":{"properties":{"name":{"type":"string"}}}},"required":["id"]}
            """;
        String source = api("{}", order);
        assertEquals(List.of("OPENAPI_RESPONSE_REMOVED"), kinds(openApiWarnings(source, source.replace("200", "201"))));
        assertEquals(List.of("OPENAPI_MEDIA_REMOVED", "OPENAPI_MEDIA_REMOVED"),
            kinds(openApiWarnings(source, source.replace("application/json", "text/plain"))));
        assertEquals(List.of("OPENAPI_RESPONSE_FIELD_REMOVED", "OPENAPI_RESPONSE_FIELD_REMOVED"),
            kinds(openApiWarnings(source, api("{}", "{\"type\":\"object\"}"))));
    }

    @Test
    void requestAndResponseEnumsFollowUseAndKeepValuesPrivate() throws Exception {
        String all = "{\"type\":\"string\",\"enum\":[\"never disclose\",\"second\"]}";
        String reduced = "{\"type\":\"string\",\"enum\":[\"second\"]}";
        var warnings = openApiWarnings(api(all, reduced), api(reduced, all));
        assertEquals(List.of("OPENAPI_REQUEST_SCHEMA_CHANGED", "OPENAPI_RESPONSE_SCHEMA_CHANGED"), kinds(warnings));
        assertFalse(warnings.toString().contains("never disclose"));
        assertTrue(openApiWarnings(api(reduced, all), api(all, reduced)).isEmpty());
    }

    @Test
    void nullableAndFormatChangesRespectTheDeclaredOpenApiVersion() throws Exception {
        String required = "{\"type\":\"string\",\"format\":\"uuid\"}";
        String nullable = "{\"type\":[\"string\",\"null\"],\"format\":\"uuid\"}";
        String equivalent = "{\"type\":\"string\",\"format\":\"uuid\",\"nullable\":true}";
        String common = api(nullable, nullable);
        assertTrue(openApiWarnings(common, api(equivalent, equivalent).replace("3.1.0", "3.0.3")).isEmpty());
        assertEquals(List.of("OPENAPI_REQUEST_SCHEMA_CHANGED", "OPENAPI_RESPONSE_SCHEMA_CHANGED"),
            kinds(openApiWarnings(api(nullable, required), api(required, nullable))));
        assertEquals(List.of("OPENAPI_REQUEST_SCHEMA_CHANGED", "OPENAPI_RESPONSE_SCHEMA_CHANGED"),
            kinds(openApiWarnings(api("{}", required), api(required, "{}"))));
    }

    @Test
    void componentReferencesAreResolvedOnEachSideAtTheUseSite() throws Exception {
        String before = """
            {"openapi":"3.1.0","paths":{"/items":{"post":{
              "parameters":[{"$ref":"#/components/parameters/item"}],
              "requestBody":{"$ref":"#/components/requestBodies/payload"},
              "responses":{"200":{"$ref":"#/components/responses/ok"}}}}},
              "components":{
                "parameters":{"item":{"in":"query","name":"id","schema":{"type":"number"}}},
                "requestBodies":{"payload":{"content":{"application/json":{"schema":{"$ref":"#/components/schemas/Data"}}}}},
                "responses":{"ok":{"content":{"application/json":{"schema":{"$ref":"#/components/schemas/Data"}}}}},
                "schemas":{"Data":{"$ref":"#/components/schemas/Row"},"Row":{"type":"object","properties":{
                  "created":{"type":"integer","readOnly":true},"source":{"type":"number","writeOnly":true}}}}}}
            """;
        String after = before.replace("\"number\"", "\"boolean\"").replace("\"integer\"", "\"number\"");
        var warnings = openApiWarnings(before, after);
        assertEquals(List.of("OPENAPI_REQUEST_SCHEMA_CHANGED", "OPENAPI_REQUEST_SCHEMA_CHANGED", "OPENAPI_RESPONSE_SCHEMA_CHANGED"),
            kinds(warnings));
        assertTrue(warnings.get(0).get("resource").toString().endsWith("parameter/query:id"));
        assertTrue(warnings.get(1).get("resource").toString().endsWith("/properties/source"));
        assertTrue(warnings.get(2).get("resource").toString().endsWith("/properties/created"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"$ref\":\"https://example.invalid/secret-schema\"}", "{\"$ref\":\"#/components/schemas/missing\"}",
        "{\"$ref\":\"../model.json\"}", "{\"allOf\":[]}", "{\"oneOf\":[{}]}", "{\"type\":[\"string\",\"string\"]}",
        "{\"enum\":[0,1]}", "{\"type\":\"bad\"}", "{\"properties\":{\"flag\":{\"readOnly\":1}}}"})
    void unsupportedSchemasDeclareTheCoverageGapWithoutFalseRemovals(String schema) throws Exception {
        var result = contract("openapi.json", api("{\"type\":\"string\"}", "{}"), api(schema, "{}"));
        assertInsufficient(result, "openapi.json", "UNSUPPORTED_FORMAT");
        assertFalse(result.toString().contains("secret-schema"));
    }

    @Test
    void unsupportedSchemasStillReportKnownChangesInTheOtherDirection() throws Exception {
        String unknown = "{\"oneOf\":[{}]}";
        String constrained = "{\"type\":\"string\"}";
        String before = api("{}", constrained);
        var invalidRequest = contract("openapi.json", before, api(unknown, "{}"));
        assertEquals("INSUFFICIENT_COVERAGE", map(invalidRequest, "coverage").get("status"));
        assertEquals(List.of("OPENAPI_RESPONSE_SCHEMA_CHANGED"), kinds(objects(invalidRequest.get("warnings"))));
        var invalidResponse = contract("openapi.json", before, api(constrained, unknown));
        assertEquals("INSUFFICIENT_COVERAGE", map(invalidResponse, "coverage").get("status"));
        assertEquals(List.of("OPENAPI_REQUEST_SCHEMA_CHANGED"), kinds(objects(invalidResponse.get("warnings"))));
    }

    @Test
    void arraysDetectNewRequestRestrictionsAndRelaxedResponseElements() throws Exception {
        String free = "{\"type\":\"array\"}";
        String constrained = "{\"type\":\"array\",\"items\":{\"enum\":[\"active\"]}}";
        var warnings = openApiWarnings(api(free, constrained), api(constrained, free));
        assertEquals(List.of("OPENAPI_REQUEST_SCHEMA_CHANGED", "OPENAPI_RESPONSE_SCHEMA_CHANGED"), kinds(warnings));
        assertTrue(warnings.stream().allMatch(change -> change.get("resource").toString().endsWith("/items")));
        assertTrue(openApiWarnings(api(constrained, free), api(free, constrained)).isEmpty());
        String unrestricted = "{\"type\":\"array\",\"items\":{}}";
        assertTrue(openApiWarnings(api(free, unrestricted), api(unrestricted, free)).isEmpty());
    }

    @Test
    void recursiveReferenceCannotConsumeTheWholePreviewOrConcealAnOperationDeletion() throws Exception {
        String recursive = """
            {"openapi":"3.1.0","paths":{"/items":{"post":{"requestBody":{"content":{"application/json":{
              "schema":{"$ref":"#/components/schemas/Node"}}}}}}},
              "components":{"schemas":{"Node":{"properties":{"child":{"$ref":"#/components/schemas/Node"}}}}}}
            """;
        var result = contract("openapi.json", recursive, "{\"openapi\":\"3.1.0\",\"paths\":{}}");
        assertEquals("INSUFFICIENT_COVERAGE", map(result, "coverage").get("status"));
        assertEquals(List.of("OPENAPI_OPERATION_REMOVED"), kinds(objects(result.get("warnings"))));
    }

    private static String api(String request, String response) {
        return """
            {"openapi":"3.1.0","paths":{"/products":{"post":{
              "requestBody":{"content":{"application/json":{"schema":%s}}},
              "responses":{"200":{"content":{"application/json":{"schema":%s}}}}
            }}}}
            """.formatted(request, response);
    }

    private List<Map<String, Object>> openApiWarnings(String before, String after) throws Exception {
        var result = contract("openapi.json", before, after);
        assertEquals("CHECKED", map(result, "coverage").get("status"), result::toString);
        return objects(result.get("warnings"));
    }

    private List<Object> kinds(List<Map<String, Object>> warnings) {
        return warnings.stream().map(warning -> warning.get("kind")).toList();
    }

    private Map<String, Object> contract(String path, String before, String after) throws Exception {
        byte[] source = before.getBytes(StandardCharsets.UTF_8);
        byte[] projected = after.getBytes(StandardCharsets.UTF_8);
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        String oldHash = HexFormat.of().formatHex(sha.digest(source));
        String newHash = HexFormat.of().formatHex(sha.digest(projected));
        WorkspaceRuntime runtime = new WorkspaceRuntime(new ObjectMapper(), directory.resolve("data").toString()) {
            @Override public byte[] checkpointBlobBytes(String id) {
                assertEquals(oldHash, id);
                return source;
            }
        };
        var change = obj("path", path, "beforeExists", true, "beforeBlob", oldHash, "beforeSha256", oldHash,
            "afterExists", true, "afterBlob", newHash, "afterSha256", newHash);
        return RepositoryIntegrationConflicts.inspect(runtime, directory.toString(), List.of(change), Map.of(path, projected));
    }

    private Map<String, Object> inspect(String manifest, String lock) throws Exception {
        Files.writeString(directory.resolve("package-lock.json"), lock);
        byte[] bytes = manifest.getBytes(StandardCharsets.UTF_8);
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        WorkspaceRuntime runtime = new WorkspaceRuntime(new ObjectMapper(), directory.resolve("data").toString()) {
            @Override public byte[] checkpointBlobBytes(String id) {
                assertEquals(digest, id);
                return bytes;
            }
        };
        return RepositoryIntegrationConflicts.inspect(runtime, directory.toString(), List.of(obj(
            "path", "package.json", "afterExists", true, "afterBlob", digest, "afterSha256", digest)));
    }

    private void assertInsufficient(Map<String, Object> result, String path, String status) {
        Map<String, Object> coverage = map(result, "coverage");
        assertEquals("INSUFFICIENT_COVERAGE", coverage.get("status"));
        assertEquals(0, coverage.get("checkedPairs"));
        assertTrue(objects(result.get("warnings")).isEmpty());
        List<Map<String, Object>> issues = objects(coverage.get("issues"));
        assertEquals(1, issues.size());
        assertEquals(path, issues.getFirst().get("path"));
        assertEquals(status, issues.getFirst().get("status"));
    }
}
