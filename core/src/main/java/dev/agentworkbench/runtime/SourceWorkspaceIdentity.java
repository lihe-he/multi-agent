package dev.agentworkbench.runtime;

import java.io.IOException;
import java.nio.file.Path;

/**
 * 候选窄桥：SOURCE 复用现有无链接原生目录身份，不把 Windows 空 NIO fileKey 降级为路径。
 */
public final class SourceWorkspaceIdentity {
    private SourceWorkspaceIdentity() { }

    public static String directoryKey(Path path) throws IOException {
        return WorkspaceFileIdentity.directoryKey(path);
    }

    public static String regularFileKey(Path path) throws IOException {
        return WorkspaceFileIdentity.key(path);
    }
}
