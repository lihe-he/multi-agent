package dev.agentworkbench.publicsearch;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.function.Consumer;

/**
 * Produces deterministic keyword candidates from one already captured text snapshot.
 *
 * <p>This coordinator does not resolve project authority, persist records, read the
 * filesystem, or authorize access to the snapshot.</p>
 */
public final class QueryCoordinator {
    public static final int DEFAULT_LIMIT = 100;
    public static final int MAX_LIMIT = 500;
    public static final int MAX_QUERY_LENGTH = 256;
    public static final String MATCHING_POLICY = "JAVA_SIMPLE_CODE_POINT_CASE_INSENSITIVE_V1";

    /**
     * Stable, one-based source location for a literal keyword occurrence.
     */
    public record Candidate(String id, int ordinal, String relativePath, String fileSha256, int line,
                            int startCharacter, int endCharacter, long startByte, long endByte,
                            String matchedText, String lineSha256, String linePreview, boolean linePreviewTruncated) {
        public Candidate {
            id = requireDigest(id);
            if (ordinal < 1 || line < 1 || startCharacter < 0 || endCharacter <= startCharacter
                    || startByte < 0 || endByte <= startByte) throw new IllegalArgumentException("candidate range is invalid");
            relativePath = Objects.requireNonNull(relativePath);
            fileSha256 = requireDigest(fileSha256);
            matchedText = Objects.requireNonNull(matchedText);
            lineSha256 = requireDigest(lineSha256);
            linePreview = Objects.requireNonNull(linePreview);
        }
    }

    /**
     * A match within one text body, with UTF-16 offsets in its line and UTF-8 offsets in the body.
     */
    public record LineMatch(int line, int startCharacter, int endCharacter, long startByte, long endByte,
                            String matchedText, String lineSha256, String linePreview, boolean linePreviewTruncated) { }

    /**
     * Coverage separates complete source scanning from top-K result truncation.
     */
    public record Coverage(boolean scanComplete, boolean sourceSetComplete, int candidateCount,
                           int returnedCount, boolean resultLimitTruncated, Map<String, Integer> reasonCounts) {
        public Coverage {
            if (candidateCount < 0 || returnedCount < 0 || returnedCount > candidateCount) throw new IllegalArgumentException("candidate counts are invalid");
            reasonCounts = Map.copyOf(new TreeMap<>(reasonCounts));
        }
    }

    /**
     * Immutable query result tied to the exact manifest that supplied its candidates.
     */
    public record QueryRecord(String id, String mode, String query, String matchingPolicy, String conditionDigest,
                              String snapshotDigest, String snapshotStatus, String status,
                              String startedAt, String completedAt, long elapsedMillis,
                              List<Candidate> candidates, Coverage coverage) {
        public QueryRecord {
            id = Objects.requireNonNull(id);
            mode = Objects.requireNonNull(mode);
            query = Objects.requireNonNull(query);
            matchingPolicy = Objects.requireNonNull(matchingPolicy);
            conditionDigest = requireDigest(conditionDigest);
            snapshotDigest = requireDigest(snapshotDigest);
            snapshotStatus = Objects.requireNonNull(snapshotStatus);
            status = Objects.requireNonNull(status);
            startedAt = Objects.requireNonNull(startedAt);
            completedAt = Objects.requireNonNull(completedAt);
            candidates = List.copyOf(candidates);
            coverage = Objects.requireNonNull(coverage);
        }
    }

    /**
     * Executes a case-insensitive literal query with the conservative default result limit.
     */
    public QueryRecord keyword(TextSnapshotCapture.Snapshot snapshot, String query) {
        return keyword(snapshot, query, DEFAULT_LIMIT);
    }

    /**
     * Executes a case-insensitive literal query over CAPTURED entries only.
     */
    public QueryRecord keyword(TextSnapshotCapture.Snapshot snapshot, String query, int limit) {
        Objects.requireNonNull(snapshot, "snapshot");
        validateQuery(query);
        if (limit < 1 || limit > MAX_LIMIT) throw new IllegalArgumentException("limit is outside the supported range");

        long startedNanos = System.nanoTime();
        String startedAt = Instant.now().toString();
        String conditionDigest = digest(("KEYWORD\n" + MATCHING_POLICY + "\n" + query + "\n" + limit).getBytes(StandardCharsets.UTF_8));
        List<Candidate> candidates = new ArrayList<>(Math.min(limit, 128));
        int candidateCount = 0;
        boolean failed = "FAILED".equals(snapshot.status());
        if (!failed) {
            for (TextSnapshotCapture.Entry entry : snapshot.entries()) {
                if (!entry.captured()) continue;
                String text = new String(entry.content(), StandardCharsets.UTF_8);
                candidateCount += keywordLines(text, query, limit - candidates.size(), match -> {
                    String id = candidateId(snapshot.manifestDigest(), query, entry.relativePath(), match, entry.contentSha256());
                    candidates.add(new Candidate(id, candidates.size() + 1, entry.relativePath(), entry.contentSha256(), match.line(),
                        match.startCharacter(), match.endCharacter(), match.startByte(), match.endByte(), match.matchedText(), match.lineSha256(),
                        match.linePreview(), match.linePreviewTruncated()));
                });
            }
        }

        long elapsedMillis = Math.max(0, (System.nanoTime() - startedNanos) / 1_000_000L);
        String completedAt = Instant.now().toString();
        boolean scanComplete = !failed && snapshot.coverage().enumerationComplete();
        boolean sourceSetComplete = !failed && snapshot.coverage().sourceSetComplete();
        String status = failed ? "FAILED" : scanComplete && sourceSetComplete ? "PREPARED" : "PARTIAL";
        Coverage coverage = new Coverage(scanComplete, sourceSetComplete, candidateCount, candidates.size(), candidateCount > candidates.size(), snapshot.coverage().reasonCounts());
        return new QueryRecord(java.util.UUID.randomUUID().toString(), "KEYWORD", query, MATCHING_POLICY, conditionDigest, snapshot.manifestDigest(),
            snapshot.status(), status, startedAt, completedAt, elapsedMillis, candidates, coverage);
    }

    /**
     * 绑定原快照、关键词、文件版本及命中位置，供实际使用候选时重算同一身份。
     */
    public static String candidateId(String manifestDigest, String query, String path, LineMatch match, String fileDigest) {
        return digest((manifestDigest + "\nKEYWORD\n" + MATCHING_POLICY + "\n" + query + "\n" + path
            + "\n" + match.line() + "\n" + match.startCharacter() + "\n" + match.endCharacter() + "\n" + fileDigest).getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Counts matching lines in a captured body and returns their first literal occurrence up to the limit.
     */
    public static int keywordLines(String text, String query, int limit, Consumer<LineMatch> collect) {
        validateQuery(query);
        if (limit < 0 || limit > MAX_LIMIT) throw new IllegalArgumentException("limit is outside the supported range");
        int count = 0;
        long byteOffset = 0;
        String[] lines = text.split("\n", -1);
        for (int index = 0; index < lines.length; index++) {
            String line = lines[index];
            Match match = firstMatch(line, query);
            if (match != null && ++count <= limit) {
                int previewLength = Math.min(2000, line.length());
                if (previewLength > 0 && Character.isHighSurrogate(line.charAt(previewLength - 1))) previewLength--;
                collect.accept(new LineMatch(index + 1, match.startCharacter(), match.endCharacter(),
                    byteOffset + utf8Length(line, 0, match.startCharacter()), byteOffset + utf8Length(line, 0, match.endCharacter()),
                    line.substring(match.startCharacter(), match.endCharacter()), digest(line.getBytes(StandardCharsets.UTF_8)),
                    line.substring(0, previewLength), line.length() > previewLength));
            }
            byteOffset += line.getBytes(StandardCharsets.UTF_8).length + 1L;
        }
        return count;
    }

    private static Match firstMatch(String line, String query) {
        StringBuilder folded = new StringBuilder(line.length());
        int[] starts = new int[Math.max(8, line.length())];
        int[] ends = new int[starts.length];
        int mappedLength = 0;
        for (int offset = 0; offset < line.length();) {
            int codePoint = line.codePointAt(offset);
            int end = offset + Character.charCount(codePoint);
            String foldedCodePoint = foldCodePoint(codePoint);
            int requiredLength = mappedLength + foldedCodePoint.length();
            if (requiredLength > starts.length) {
                int capacity = Math.max(requiredLength, starts.length + (starts.length >> 1) + 1);
                starts = Arrays.copyOf(starts, capacity);
                ends = Arrays.copyOf(ends, capacity);
            }
            folded.append(foldedCodePoint);
            for (int unit = 0; unit < foldedCodePoint.length(); unit++) {
                starts[mappedLength] = offset;
                ends[mappedLength] = end;
                mappedLength++;
            }
            offset = end;
        }
        StringBuilder foldedQueryBuilder = new StringBuilder(query.length());
        for (int offset = 0; offset < query.length();) {
            int codePoint = query.codePointAt(offset);
            foldedQueryBuilder.append(foldCodePoint(codePoint));
            offset += Character.charCount(codePoint);
        }
        String foldedQuery = foldedQueryBuilder.toString();
        int found = folded.indexOf(foldedQuery);
        if (found < 0) return null;
        int after = found + foldedQuery.length();
        return new Match(starts[found], ends[after - 1]);
    }

    private static String foldCodePoint(int codePoint) {
        // Simple code-point folding preserves source ranges but does not expand one character into several.
        return new String(Character.toChars(Character.toLowerCase(Character.toUpperCase(codePoint))));
    }

    private static long utf8Length(String value, int start, int end) {
        return value.substring(start, end).getBytes(StandardCharsets.UTF_8).length;
    }

    private static void validateQuery(String query) {
        if (query == null || query.isBlank() || query.length() > MAX_QUERY_LENGTH) throw new IllegalArgumentException("query must contain 1 to 256 UTF-16 code units");
        if (hasUnpairedSurrogate(query)) throw new IllegalArgumentException("query must contain valid Unicode");
    }

    static boolean hasUnpairedSurrogate(String value) {
        return value.codePoints().anyMatch(point -> point >= Character.MIN_SURROGATE && point <= Character.MAX_SURROGATE);
    }

    private static String digest(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (Exception exception) { throw new IllegalStateException("SHA-256 unavailable", exception); }
    }

    private static String requireDigest(String value) {
        if (value == null || !value.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("digest is invalid");
        return value;
    }

    private record Match(int startCharacter, int endCharacter) { }
}
