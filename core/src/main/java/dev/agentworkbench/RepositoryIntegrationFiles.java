package dev.agentworkbench;

import dev.agentworkbench.runtime.WorkspaceRuntime;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import static dev.agentworkbench.Json.bool;
import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.Json.str;

/**
 * 文件预览只读取原检查点对象；二进制和大文件保留摘要，不将截断内容当成完整差异。
 */
final class RepositoryIntegrationFiles {
    private static final int MAX_TEXT_BYTES = 64 * 1024;

    private RepositoryIntegrationFiles() {}

    static Map<String, Object> preview(WorkspaceRuntime runtime, String candidateId, Map<String, Object> change) {
        return obj("candidateId", candidateId, "path", str(change, "path"),
            "before", content(runtime, change, "before"), "after", content(runtime, change, "after"));
    }

    private static Map<String, Object> content(WorkspaceRuntime runtime, Map<String, Object> change, String side) {
        if (!bool(change, side + "Exists", false)) return obj("exists", false, "bytes", 0, "sha256", "", "format", "ABSENT");
        String expected = str(change, side + "Sha256");
        byte[] bytes = runtime.checkpointBlobBytes(str(change, side + "Blob"));
        if (!expected.equals(sha256(bytes))) throw new ApiException(409, "候选文件对象与原摘要不一致");
        Map<String, Object> result = obj("exists", true, "bytes", bytes.length, "sha256", expected,
            "format", bytes.length > MAX_TEXT_BYTES ? "TOO_LARGE" : "BINARY");
        if (bytes.length > MAX_TEXT_BYTES) return result;
        try {
            String text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
            if (text.codePoints().anyMatch(value -> Character.isISOControl(value) && value != '\n' && value != '\r' && value != '\t')) return result;
            result.put("format", "UTF8_TEXT");
            result.put("text", text);
        } catch (CharacterCodingException ignored) { }
        return result;
    }

    private static String sha256(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (NoSuchAlgorithmException exception) { throw new IllegalStateException(exception); }
    }
}
