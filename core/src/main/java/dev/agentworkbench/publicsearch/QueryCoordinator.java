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
                long fileByteOffset = 0;
                String[] lines = text.split("\n", -1);
                for (int index = 0; index < lines.length; index++) {
                    String line = lines[index];
                    Match match = firstMatch(line, query);
                    if (match != null) {
                        candidateCount++;
                        if (candidates.size() < limit) {
                            String matchedText = line.substring(match.startCharacter(), match.endCharacter());
                            String lineDigest = digest(line.getBytes(StandardCharsets.UTF_8));
                            String id = digest((snapshot.manifestDigest() + "\nKEYWORD\n" + MATCHING_POLICY + "\n" + query + "\n" + entry.relativePath()
                                + "\n" + (index + 1) + "\n" + match.startCharacter() + "\n" + match.endCharacter() + "\n" + entry.contentSha256())
                                .getBytes(StandardCharsets.UTF_8));
                            int previewLength = Math.min(2000, line.length());
                            if (previewLength > 0 && Character.isHighSurrogate(line.charAt(previewLength - 1))) previewLength--;
                            String preview = line.substring(0, previewLength);
                            candidates.add(new Candidate(id, candidates.size() + 1, entry.relativePath(), entry.contentSha256(), index + 1,
                                match.startCharacter(), match.endCharacter(), fileByteOffset + utf8Length(line, 0, match.startCharacter()),
                                fileByteOffset + utf8Length(line, 0, match.endCharacter()), matchedText, lineDigest, preview, line.length() > preview.length()));
                        }
                    }
                    fileByteOffset += line.getBytes(StandardCharsets.UTF_8).length;
                    if (index + 1 < lines.length) fileByteOffset++;
                }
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
        for (int index = 0; index < query.length(); index++) {
            char value = query.charAt(index);
            if (Character.isHighSurrogate(value)) {
                if (index + 1 >= query.length() || !Character.isLowSurrogate(query.charAt(++index))) throw new IllegalArgumentException("query must contain valid Unicode");
            } else if (Character.isLowSurrogate(value)) throw new IllegalArgumentException("query must contain valid Unicode");
        }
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
