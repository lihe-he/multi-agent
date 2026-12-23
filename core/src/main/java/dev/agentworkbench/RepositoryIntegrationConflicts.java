package dev.agentworkbench;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import static dev.agentworkbench.Json.bool;
import static dev.agentworkbench.Json.map;
import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.Json.str;

/**
 * 仓库整合预检的跨文件语义冲突预警。
 * 当前核对同目录 package.json 与 package-lock.json 的直接依赖声明一致性，并在格式不受支持或超限时显式报告覆盖不足。
 */
final class RepositoryIntegrationConflicts {
    private static final int MAX_MANIFEST_BYTES = 64 * 1024;
    private static final int MAX_LOCKFILE_BYTES = 2 * 1024 * 1024;
    private static final List<String> DEPENDENCY_SECTIONS = List.of(
        "dependencies", "devDependencies", "optionalDependencies", "peerDependencies");
    private static final ObjectReader JSON_OBJECT = new ObjectMapper().readerFor(new TypeReference<Map<String, Object>>() {})
        .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
        .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private RepositoryIntegrationConflicts() {
    }

    /**
     * 基于候选变更与目标仓库当前文件，返回跨文件语义预警和检查覆盖状态。
     */
    static Map<String, Object> inspect(WorkspaceRuntime runtime, String sourcePath, List<Map<String, Object>> changes) {
        return inspect(runtime, sourcePath, changes, Map.of());
    }

    static Map<String, Object> inspect(WorkspaceRuntime runtime, String sourcePath, List<Map<String, Object>> changes,
            Map<String, byte[]> projected) {
        List<Map<String, Object>> warnings = new ArrayList<>();
        List<Map<String, Object>> coverageIssues = new ArrayList<>();
        if (sourcePath == null || sourcePath.isBlank() || changes.isEmpty()) {
            return obj("warnings", warnings, "coverage", obj("status", "NOT_APPLICABLE", "checkedPairs", 0, "issues", coverageIssues));
        }
        Map<String, Map<String, Object>> changeByPath = new LinkedHashMap<>();
        Set<String> candidateDirectories = new TreeSet<>();
        for (Map<String, Object> change : changes) {
            String path = str(change, "path");
            changeByPath.put(path, change);
            if (isPackageManifestOrLock(path)) {
                candidateDirectories.add(parentDirectory(path));
            }
        }
        if (candidateDirectories.isEmpty()) {
            return obj("warnings", warnings, "coverage", obj("status", "NOT_APPLICABLE", "checkedPairs", 0, "issues", coverageIssues));
        }
        int checkedPairs = 0;
        for (String dir : candidateDirectories) {
            String manifestPath = dir.isEmpty() ? "package.json" : dir + "/package.json";
            String lockPath = dir.isEmpty() ? "package-lock.json" : dir + "/package-lock.json";
            LoadedJson manifest = loadJson(runtime, sourcePath, changeByPath, manifestPath, MAX_MANIFEST_BYTES, projected.get(manifestPath));
            LoadedJson lockfile = loadJson(runtime, sourcePath, changeByPath, lockPath, MAX_LOCKFILE_BYTES, projected.get(lockPath));
            if (manifest.hasIssue()) {
                coverageIssues.add(obj("path", manifestPath, "status", manifest.status, "reason", manifest.reason));
            }
            if (lockfile.hasIssue()) {
                coverageIssues.add(obj("path", lockPath, "status", lockfile.status, "reason", lockfile.reason));
            }
            if (manifest.hasIssue() || lockfile.hasIssue()) continue;
            if ("ABSENT".equals(manifest.status) || "ABSENT".equals(lockfile.status)) {
                if (!manifest.status.equals(lockfile.status) && ("ABSENT".equals(manifest.status) || changeByPath.containsKey(lockPath))) {
                    coverageIssues.add(obj("path", "ABSENT".equals(manifest.status) ? manifestPath : lockPath,
                        "status", "MISSING_COUNTERPART", "reason", "所选组合缺少同目录的配对文件，无法核对直接依赖"));
                }
                continue;
            }
            Object versionValue = lockfile.data.get("lockfileVersion");
            if (!Integer.valueOf(2).equals(versionValue) && !Integer.valueOf(3).equals(versionValue)) {
                coverageIssues.add(obj("path", lockPath, "status", "UNSUPPORTED_FORMAT",
                    "reason", "仅支持 lockfileVersion 2 或 3 的 package-lock.json"));
                continue;
            }
            Map<String, Object> packages = map(lockfile.data, "packages");
            if (!(packages.get("") instanceof Map<?, ?>)) {
                coverageIssues.add(obj("path", lockPath, "status", "UNSUPPORTED_FORMAT",
                    "reason", "package-lock.json 缺少根包 packages[\"\"] 声明"));
                continue;
            }
            Map<String, Object> rootPackage = map(packages, "");
            boolean validManifest = checkDependencies(manifestPath, manifest.data, coverageIssues);
            boolean validLock = checkDependencies(lockPath, rootPackage, coverageIssues);
            if (!validManifest || !validLock) continue;
            checkedPairs++;
            compareDependencySections(dir, manifestPath, manifest, lockPath, lockfile, rootPackage, warnings);
        }
        String status = !coverageIssues.isEmpty() ? "INSUFFICIENT_COVERAGE"
            : checkedPairs > 0 ? "CHECKED" : "NOT_APPLICABLE";
        return obj("warnings", warnings, "coverage", obj("status", status, "checkedPairs", checkedPairs, "issues", coverageIssues));
    }

    private static boolean checkDependencies(String path, Map<String, Object> data, List<Map<String, Object>> issues) {
        for (String section : DEPENDENCY_SECTIONS) {
            if (!data.containsKey(section)) continue;
            if (!(data.get(section) instanceof Map<?, ?> dependencies) || dependencies.entrySet().stream()
                    .anyMatch(entry -> !(entry.getKey() instanceof String name) || name.isBlank() || !(entry.getValue() instanceof String))) {
                issues.add(obj("path", path, "status", "UNSUPPORTED_FORMAT", "reason", section + " 必须是依赖名到版本字符串的映射"));
                return false;
            }
        }
        return true;
    }

    private static void compareDependencySections(String dir, String manifestPath, LoadedJson manifest,
            String lockPath, LoadedJson lockfile, Map<String, Object> rootPackage, List<Map<String, Object>> warnings) {
        String scopePrefix = dir.isEmpty() ? "." : dir;
        for (String section : DEPENDENCY_SECTIONS) {
            Map<String, Object> manifestDeps = map(manifest.data, section);
            Map<String, Object> lockDeps = map(rootPackage, section);
            Set<String> names = new TreeSet<>(manifestDeps.keySet());
            names.addAll(lockDeps.keySet());
            for (String packageName : names) {
                String manifestSpec = str(manifestDeps, packageName);
                String lockSpec = str(lockDeps, packageName);
                if (manifestDeps.containsKey(packageName) && lockDeps.containsKey(packageName) && manifestSpec.equals(lockSpec)) {
                    continue;
                }
                warnings.add(obj(
                    "kind", "PACKAGE_LOCK_DEPENDENCY_MISMATCH",
                    "resource", scopePrefix + "/" + section + "/" + packageName,
                    "directory", scopePrefix,
                    "section", section,
                    "packageName", packageName,
                    "manifestPath", manifestPath,
                    "manifestSha256", manifest.sha256,
                    "manifestSpec", manifestSpec,
                    "lockfilePath", lockPath,
                    "lockfileSha256", lockfile.sha256,
                    "lockfileSpec", lockSpec,
                    "reason", String.format("同目录 %s 与 %s 的 %s.%s 声明不一致（清单 %s，锁文件 %s）",
                        manifestPath, lockPath, section, packageName,
                        manifestDeps.getOrDefault(packageName, "未声明"), lockDeps.getOrDefault(packageName, "未声明"))));
            }
        }
    }

    private static LoadedJson loadJson(WorkspaceRuntime runtime, String root, Map<String, Map<String, Object>> changeByPath,
            String relativePath, int maxBytes, byte[] projected) {
        byte[] bytes;
        String sha256;
        if (changeByPath.containsKey(relativePath)) {
            Map<String, Object> change = changeByPath.get(relativePath);
            if (!bool(change, "afterExists", false)) {
                return LoadedJson.absent();
            }
            try {
                bytes = projected == null ? runtime.checkpointBlobBytes(str(change, "afterBlob")) : projected;
            } catch (RuntimeException exception) {
                return LoadedJson.issue("BLOB_UNAVAILABLE", "无法读取候选归档文件内容");
            }
            sha256 = sha256(bytes);
            String expected = str(change, "afterSha256");
            if (!expected.equals(sha256)) {
                return LoadedJson.issue("DIGEST_MISMATCH", "候选归档文件摘要与记录不一致");
            }
        } else {
            try {
                bytes = runtime.readIntegrationCompanion(root, relativePath, maxBytes);
                if (bytes == null) return LoadedJson.absent();
            } catch (RuntimeException exception) {
                return LoadedJson.issue("READ_FAILED", "读取目标仓库关联文件失败");
            }
            sha256 = sha256(bytes);
        }
        if (bytes.length > maxBytes) {
            return LoadedJson.issue("TOO_LARGE", "文件超过大小上限，未执行语义核对");
        }
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException exception) {
            return LoadedJson.issue("INVALID_UTF8", "文件不是合法 UTF-8 文本");
        }
        try {
            Map<String, Object> parsed = JSON_OBJECT.readValue(text);
            if (parsed == null) return LoadedJson.issue("INVALID_JSON", "文件根节点必须是 JSON 对象");
            return new LoadedJson("OK", "", sha256, parsed);
        } catch (IOException exception) {
            return LoadedJson.issue("INVALID_JSON", "文件不是合法 JSON 对象");
        }
    }

    private static boolean isPackageManifestOrLock(String path) {
        return "package.json".equals(path) || "package-lock.json".equals(path)
            || path.endsWith("/package.json") || path.endsWith("/package-lock.json");
    }

    private static String parentDirectory(String path) {
        int slash = path.lastIndexOf('/');
        return slash < 0 ? "" : path.substring(0, slash);
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private record LoadedJson(String status, String reason, String sha256, Map<String, Object> data) {
        boolean hasIssue() {
            return !"OK".equals(status) && !"ABSENT".equals(status);
        }

        static LoadedJson absent() {
            return new LoadedJson("ABSENT", "", "", Map.of());
        }

        static LoadedJson issue(String status, String reason) {
            return new LoadedJson(status, reason, "", Map.of());
        }
    }
}
