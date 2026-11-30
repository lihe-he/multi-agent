package dev.agentworkbench.publicsearch;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class QueryCoordinatorTest {
    @TempDir
    Path temporary;

    private final QueryCoordinator coordinator = new QueryCoordinator();

    @Test
    void findsCaseInsensitiveLiteralMatchesInStableFileAndLineOrder() throws Exception {
        write("z-last.ts", "needle.* on line one\nneedleabc is not literal\nNEEDLE.* on line three\n");
        write("a-first.md", "prefix needle.* suffix\n");
        QueryCoordinator.QueryRecord result = coordinator.keyword(capture(), "NeEdLe.*");

        assertEquals("PREPARED", result.status());
        assertEquals(3, result.coverage().candidateCount());
        assertEquals(List.of("a-first.md", "z-last.ts", "z-last.ts"), result.candidates().stream().map(QueryCoordinator.Candidate::relativePath).toList());
        assertEquals(List.of(1, 1, 3), result.candidates().stream().map(QueryCoordinator.Candidate::line).toList());
        assertEquals("needle.*", result.candidates().get(0).matchedText());
        assertEquals(1, result.candidates().get(0).ordinal());
    }

    @Test
    void returnsExactUtf8AndUtf16RangesForFoldedUnicodeMatch() throws Exception {
        String prefix = "😀 prefix ";
        String source = prefix + "İTerm appears\n";
        write("unicode.ts", source);
        QueryCoordinator.Candidate candidate = coordinator.keyword(capture(), "İtERM").candidates().getFirst();
        int expectedStart = prefix.length();
        long expectedByteStart = prefix.getBytes(StandardCharsets.UTF_8).length;

        assertEquals(expectedStart, candidate.startCharacter());
        assertEquals(expectedStart + "İTerm".length(), candidate.endCharacter());
        assertEquals(expectedByteStart, candidate.startByte());
        assertEquals(expectedByteStart + "İTerm".getBytes(StandardCharsets.UTF_8).length, candidate.endByte());
        assertEquals("İTerm", candidate.matchedText());
    }

    @Test
    void foldsContextSensitiveUnicodePerCodePointForBothTextAndQuery() throws Exception {
        write("src/greek.ts", "ΟΣ\nος\n");
        QueryCoordinator.QueryRecord result = coordinator.keyword(capture(), "ΟΣ");

        assertEquals(2, result.coverage().candidateCount());
        assertEquals(List.of(1, 2), result.candidates().stream().map(QueryCoordinator.Candidate::line).toList());
        assertEquals("ΟΣ", result.candidates().getFirst().matchedText());
        assertEquals("ος", result.candidates().get(1).matchedText());
    }

    @Test
    void reportsSimpleCodePointMatchingPolicyWithoutMultiCharacterExpansions() throws Exception {
        write("src/german.ts", "Straße\nSTRASSE\n");
        QueryCoordinator.QueryRecord simple = coordinator.keyword(capture(), "straße");
        QueryCoordinator.QueryRecord expanded = coordinator.keyword(capture(), "STRASSE");

        assertEquals("JAVA_SIMPLE_CODE_POINT_CASE_INSENSITIVE_V1", simple.matchingPolicy());
        assertEquals(List.of("Straße"), simple.candidates().stream().map(QueryCoordinator.Candidate::matchedText).toList());
        assertEquals(List.of("STRASSE"), expanded.candidates().stream().map(QueryCoordinator.Candidate::matchedText).toList());
    }

    @Test
    void truncatesLongPreviewsWithoutSplittingSurrogatePairs() throws Exception {
        write("src/long.ts", "a".repeat(1999) + "😀needle\n");
        QueryCoordinator.Candidate candidate = coordinator.keyword(capture(), "needle").candidates().getFirst();

        assertTrue(candidate.linePreviewTruncated());
        assertEquals(1999, candidate.linePreview().length());
        assertFalse(Character.isHighSurrogate(candidate.linePreview().charAt(candidate.linePreview().length() - 1)));
    }

    @Test
    void reportsTopKTruncationSeparatelyFromCompletedScan() throws Exception {
        write("src/a.ts", "match one\nmatch two\nmatch three\n");
        QueryCoordinator.QueryRecord result = coordinator.keyword(capture(), "match", 2);

        assertEquals("PREPARED", result.status());
        assertTrue(result.coverage().scanComplete());
        assertTrue(result.coverage().sourceSetComplete());
        assertEquals(3, result.coverage().candidateCount());
        assertEquals(2, result.coverage().returnedCount());
        assertTrue(result.coverage().resultLimitTruncated());
    }

    @Test
    void propagatesPartialCaptureReasonsForEmptyAndNonEmptyQueries() throws Exception {
        write("src/main.ts", "the target exists\n");
        write("asset.bin", "unscanned bytes");
        TextSnapshotCapture.Snapshot snapshot = capture();

        QueryCoordinator.QueryRecord hit = coordinator.keyword(snapshot, "target");
        QueryCoordinator.QueryRecord miss = coordinator.keyword(snapshot, "absent");
        assertEquals("PARTIAL", hit.status());
        assertEquals("PARTIAL", miss.status());
        assertEquals(1, hit.coverage().candidateCount());
        assertEquals(0, miss.coverage().candidateCount());
        assertFalse(miss.coverage().sourceSetComplete());
        assertEquals(1, miss.coverage().reasonCounts().get("UNSUPPORTED_TYPE"));
    }

    @Test
    void neverReportsFailedCaptureAsSuccessfulOrReturnsItsCandidates() throws Exception {
        write("src/value.ts", "secretterm\n");
        TextSnapshotCapture.Snapshot snapshot = new TextSnapshotCapture(TextSnapshotCapture.Limits.defaults(), new TextSnapshotCapture.Observation() {
            @Override
            public void afterRead(String relativePath) throws IOException {
                if (relativePath.equals("src/value.ts")) Files.writeString(temporary.resolve(relativePath), "changed\n");
            }
        }).capture(temporary);
        QueryCoordinator.QueryRecord result = coordinator.keyword(snapshot, "secretterm");

        assertEquals("FAILED", result.status());
        assertFalse(result.coverage().scanComplete());
        assertFalse(result.coverage().sourceSetComplete());
        assertEquals(0, result.coverage().candidateCount());
        assertTrue(result.candidates().isEmpty());
    }

    @Test
    void candidateIdentityAndOrderingAreDeterministicForTheSameSnapshot() throws Exception {
        write("src/value.ts", "needle on first line\nneedle on second line\n");
        TextSnapshotCapture.Snapshot snapshot = capture();
        QueryCoordinator.QueryRecord first = coordinator.keyword(snapshot, "needle");
        QueryCoordinator.QueryRecord second = coordinator.keyword(snapshot, "needle");

        assertNotEquals(first.id(), second.id());
        assertEquals(first.conditionDigest(), second.conditionDigest());
        assertEquals(first.candidates().stream().map(QueryCoordinator.Candidate::id).toList(),
            second.candidates().stream().map(QueryCoordinator.Candidate::id).toList());
        assertEquals(first.candidates().stream().map(QueryCoordinator.Candidate::relativePath).toList(),
            second.candidates().stream().map(QueryCoordinator.Candidate::relativePath).toList());
    }

    @Test
    void validatesKeywordLengthUnicodeAndResultLimit() {
        TextSnapshotCapture.Snapshot snapshot = capture();

        assertThrows(IllegalArgumentException.class, () -> coordinator.keyword(snapshot, "   "));
        assertThrows(IllegalArgumentException.class, () -> coordinator.keyword(snapshot, "a".repeat(257)));
        assertThrows(IllegalArgumentException.class, () -> coordinator.keyword(snapshot, "\uD800"));
        assertThrows(IllegalArgumentException.class, () -> coordinator.keyword(snapshot, "a", 0));
        assertThrows(IllegalArgumentException.class, () -> coordinator.keyword(snapshot, "a", QueryCoordinator.MAX_LIMIT + 1));
    }

    private TextSnapshotCapture.Snapshot capture() {
        return new TextSnapshotCapture(new TextSnapshotCapture.Limits(4096, 8192, 100, 100, 8, Duration.ofSeconds(2))).capture(temporary);
    }

    private void write(String relative, String content) throws IOException {
        Path path = temporary.resolve(relative);
        Files.createDirectories(path.getParent());
        Files.writeString(path, content, StandardCharsets.UTF_8);
    }
}
