package dev.agentworkbench.runtime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SourceCaptureFilesTest {
    @TempDir Path temporary;

    @Test
    void completeAncestorVerificationPreservesTheOriginalDirectoryKeys() throws Exception {
        Path leaf = Files.createDirectories(temporary.resolve("source/nested/project/src")).toRealPath();
        List<SourceCaptureFiles.Directory> pinned = SourceCaptureFiles.ancestors(leaf);

        SourceCaptureFiles.verify(pinned);
        for (SourceCaptureFiles.Directory directory : pinned) {
            assertEquals(WorkspaceFileIdentity.directoryKey(directory.path()), directory.key());
            assertEquals(directory, SourceCaptureFiles.directory(directory.path()));
        }
        SourceCaptureFiles.verify(pinned);
    }

    @Test
    void replacementOfAnAncestorWithTheSameNamesIsRejected() throws Exception {
        Path parent = Files.createDirectories(temporary.resolve("source"));
        Path leaf = Files.createDirectories(parent.resolve("nested/project")).toRealPath();
        List<SourceCaptureFiles.Directory> pinned = SourceCaptureFiles.ancestors(leaf);

        Files.move(parent, temporary.resolve("original-source"));
        Files.createDirectories(parent.resolve("nested/project"));

        assertThrows(IOException.class, () -> SourceCaptureFiles.verify(pinned));
    }

    @Test
    void partialAndUnorderedListsRetainIndependentDirectoryVerification() throws Exception {
        Path leaf = Files.createDirectories(temporary.resolve("source/nested/project")).toRealPath();
        List<SourceCaptureFiles.Directory> pinned = SourceCaptureFiles.ancestors(leaf);
        List<SourceCaptureFiles.Directory> reversed = new ArrayList<>(pinned);
        Collections.reverse(reversed);

        SourceCaptureFiles.verify(List.of());
        SourceCaptureFiles.verify(pinned.subList(pinned.size() - 2, pinned.size()));
        SourceCaptureFiles.verify(reversed);

        Files.move(leaf, leaf.resolveSibling("original-project"));
        Files.createDirectory(leaf);
        assertThrows(IOException.class, () -> SourceCaptureFiles.verify(reversed));
    }

    @Test
    void anAncestorLinkCannotReplaceTheOriginalDirectory() throws Exception {
        Path parent = Files.createDirectories(temporary.resolve("source"));
        Path leaf = Files.createDirectories(parent.resolve("nested/project")).toRealPath();
        List<SourceCaptureFiles.Directory> pinned = SourceCaptureFiles.ancestors(leaf);
        Path original = temporary.resolve("original-source");
        Files.move(parent, original);

        if (System.getProperty("os.name", "").startsWith("Windows")) {
            Process creation = new ProcessBuilder("cmd.exe", "/c", "mklink", "/J", parent.toString(), original.toString())
                .redirectErrorStream(true).start();
            assertTrue(creation.waitFor(10, TimeUnit.SECONDS));
            assertEquals(0, creation.exitValue());
        } else {
            Files.createSymbolicLink(parent, original);
        }

        try {
            assertThrows(IOException.class, () -> SourceCaptureFiles.verify(pinned));
            assertThrows(IOException.class, () -> SourceCaptureFiles.directory(leaf));
        } finally {
            Files.delete(parent);
        }
    }
}
