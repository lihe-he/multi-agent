# 第三方依赖与固定来源

本项目业务代码采用 [MIT](../LICENSE)。本页记录运行时依赖、固定来源和所用 JDK 能力，完整构建依赖由 [Maven POM](../core/pom.xml)、[根锁文件](../package-lock.json)和 [Web 锁文件](../web/package-lock.json)固定。

alpha.57 的职责 Markdown 解析直接声明 `org.yaml:snakeyaml`，版本由 Spring Boot 3.5.7 的 BOM 管理（2.4，Apache-2.0），该包此前已随 Spring 配置解析进入运行时。使用安全构造器与严格类型、输入长度和嵌套限制，没有引入任意 YAML 对象构造。OpenMausBot（Apache-2.0）与 orca（MIT）仅用于固定源码设计研究，未作为依赖加入或复制源码；采用经验与限制见[M2 研究](research/m2-state-reflection-markdown-2026-12-04.md)。

alpha.16 的主题实现参考固定版本的 MIT 项目 OpenCode 和 next-themes。原源码、Git blob、SHA-256 和许可证已核验，两个项目没有作为运行时依赖加入发行物；来源与独立实现见[六主题研究](./research/themes-2026-11-12.md)。

alpha.18 的逐文件差异参考固定 OpenCode `59ed43f0b8da891f03a7333d540a7b0c428049ea`（MIT）与 Git v2.53.0 `67ad42147a7acc2af6074753ebd03d904476118f`（GPL-2.0）文档，十份原文件按 Git blob / SHA-256 核验。业务实现独立编写，没有复制或链接上游实现；Git 沿用用户环境中的外部工具，没有新增运行时依赖。Windows 预览目录身份复用原 JNA。固定来源见[差异研究](./research/file-diff-review-2026-11-14.md)和[清单](./research/file-diff-sources-2026-11-14.json)。

alpha.19 的文件检查点与撤销沿用同一固定 OpenCode 和 Git 提交，22份原源码、文档与许可证重新核对字节数、SHA-256 和 Git blob。参考范围包括会话撤销边界、快照、Git 批量对象读取、index 原字节、worktree 双向关联和持久化选项；业务实现独立编写，没有复制上游实现、运行上游测试或新增运行时依赖。原 JNA、Maven 依赖和包内许可摘要继续按最终构建核对。来源及验收进度见[检查点研究](./research/checkpoints-2026-11-15.md)和[清单](./research/checkpoint-sources-2026-11-15.json)。

## JSqlParser 5.4

alpha.94 使用 `com.github.jsqlparser:jsqlparser:5.4` 在仓库整合预览中解析 SQL 迁移。上游同时提供 LGPL-2.1 和 Apache-2.0，工作台采用 Apache-2.0。Linux 与 Windows 核心包内的 `BOOT-INF/lib/jsqlparser-5.4.jar` 均与原发布包一致，SHA-256 为 `6e10f0b014d6a474808eeaafd639ec9092117af2d4dc083764d0b4bf6897add7`。原 JAR 清单声明许可链接，核心包的 `BOOT-INF/classes/third-party/annotations-24.0.1/LICENSE.txt` 提供 Apache-2.0 全文。[上游固定版本](https://github.com/JSQLParser/JSqlParser/tree/e847e94bb04671b5483fbe7814d7e9802e58bccc) [发布 POM](https://repo.maven.apache.org/maven2/com/github/jsqlparser/jsqlparser/5.4/jsqlparser-5.4.pom) [包内许可文本](../core/src/main/resources/third-party/annotations-24.0.1/LICENSE.txt)

## alpha.20 终端依赖

实际 Java 终端使用未修改的 `org.jetbrains.pty4j:pty4j:0.13.4`、Kotlin stdlib 1.9.22 和 annotations 24.0.1；JNA 5.17.0 / SLF4J 2.0.17沿用原产品依赖。pty4j原POM声明EPL-1.0，固定研究源码使用同一许可。Web新增MIT的 `@xterm/xterm` 6.0.0和 `@xterm/addon-fit` 0.11.0；本项目使用已验证npm文件构建自己的Web产物。

| 原发布产物 | SHA-256 |
| --- | --- |
| pty4j 0.13.4 Jar | `bc1bb1855a20a5f99583890ed0ed23165f2a7c5b64be037db2c46fc5533edccc` |
| pty4j 0.13.4 sources.jar | `0669c0c5b41abb1c71a42730f4002895929c162371651b6f29bffb04da38ce01` |
| Kotlin stdlib 1.9.22 Jar | `6abe146c27864138b874ccccfe5f534e3eb923c99a1b7b5d45494ee5694f3e0a` |
| annotations 24.0.1 Jar | `61666dbce7e42e6c85b43c04fcfb8293a21dcb55b3c80e869270ce42c01a6b35` |
| xterm 6.0.0 npm tarball | `908e66e04af6c8dc6b00dd3b54de088e2e81e5ed866284fd6c2fb3c2d1c7a3f6` |
| addon-fit 0.11.0 npm tarball | `26003b4517a132b64e4ff228fd88a5fda3fff5e606c76093f6dcff772e9ecec0` |

36份固定研究/许可/NOTICE、原Git树与blob、官方Maven校验、170份main npm字节和24份native逐项核对，见[来源清单](./research/terminal-sources-2026-11-16.json)与[实现研究](./research/terminals-2026-11-16.md)。xterm源文件绑定发布包声明commit `f447274f430fd22513f6adbf9862d19524471c04`，未执行上游生成bundle的可复现构建。

原pty4j binary/source Jar没有LICENSE或NOTICE，产品另携带固定上游EPL与NOTICE、发布sources.jar、WinPTY/OpenConsole原MIT、xterm原MIT和Kotlin/annotations的Apache-2.0文件。两处资源为 `core/src/main/resources/third-party` 与 `web/public/third-party`；核心Jar、生产Web及asar发行物需要分别核对实际字节。[SOURCE-OFFER](../core/src/main/resources/third-party/SOURCE-OFFER.txt)明确说明发布native的准确build commit尚未证明，固定许可文本不能代替该证明。

产品的ConPTY读句柄适配器绑定原 `WinHandleInputStream` class SHA-256 `1f44486911d333b5738d7adf0a150c9fb4cba595309f28b8917d36fa49f80df7`和 `myReadPipe` 字段；它没有改写原依赖Jar。升级依赖须重新核验私有ABI、原生清理与输出尾部。最终普通/包内JRE和三端结果在[实施记录](./implementation-status.md)追加，不能由当前资源创建回执推断发行验收。

## JNA 5.17.0

`net.java.dev.jna:jna:5.17.0` 与 `net.java.dev.jna:jna-platform:5.17.0` 用于 Windows 写入锁文件的原生文件身份，以及只读系统进程快照的动态调用。选择 JNA 提供的 **Apache-2.0** 许可路径，依赖 Jar 保持原字节；未复制或修改上游 Java 实现。

固定源码来自 [java-native-access/jna 5.17.0](https://github.com/java-native-access/jna/tree/695ae749e7bfd92f88324147c5d96b7129efec3e)，提交 `695ae749e7bfd92f88324147c5d96b7129efec3e`。[上游 LICENSE](https://github.com/java-native-access/jna/blob/695ae749e7bfd92f88324147c5d96b7129efec3e/LICENSE)的 contents blob、原字节及 SHA-256 已核对。

| Maven 产物 | 字节数 | SHA-256 |
| --- | ---: | --- |
| jna-5.17.0.jar | 2002589 | `b3a9408e7c51e08ef0e3bfcc08f443f6ec0f6191ba8cd7c18d53d2b22e5bdbc0` |
| jna-platform-5.17.0.jar | 1378617 | `b7e3d46c87bad2eb409b0e704916bcd81206168e357312dfddd0e253679cd9e0` |

实际 Maven classpath 使用上述摘要的依赖。两个原 Jar 均包含 `META-INF/AL2.0` 和 `META-INF/LICENSE`；Spring Boot 核心包以未修改的嵌套 Jar 携带上游许可文件，桌面发行物继续携带该核心 Jar。具体最终包与实际加载核验在[实施记录](./implementation-status.md)和对应产物报告中追加。

原始下载、来源与许可核验在 `.runtime/research-workspace-file-identity-2026-11-10-attempt2/sources-verified.json`。该清单保存下载缓存路径；构建实际使用的 Maven 缓存路径另以 `.runtime/alpha14-jna-maven-classpath.json` 为准，两处产物字节摘要相同。

## Java 21 的锁文件打开模式

Windows 使用 `com.sun.nio.file.ExtendedOpenOption.NOSHARE_DELETE`，让原 FileChannel 持有期间拒绝删除/改名访问。该能力来自 `jdk.unsupported`，属于 JDK 内部 API，Java 21 编译产生内部 API 警告。内置 jlink 运行时的原模块集合已经包含 `jdk.unsupported`；后续 JDK 升级仍需重新核验该模式和实际文件锁回归。

本机固定 Temurin 21.0.13+9 的 release SOURCE 对应 [adoptium/jdk21u](https://github.com/adoptium/jdk21u/tree/2ab10ca20c191701c3a9f3153bfc6e93d63714c1) 提交 `2ab10ca20c191701c3a9f3153bfc6e93d63714c1`，GPL-2.0 with Classpath Exception；仅核验 API 与打开模式，没有复制上游实现。内置运行时继续保留原 legal 文件。

同一固定提交的 [FileLock 文档](https://github.com/adoptium/jdk21u/blob/2ab10ca20c191701c3a9f3153bfc6e93d63714c1/src/java.base/share/classes/java/nio/channels/FileLock.java)明确说明：部分系统关闭同进程另一文件通道会释放原锁，建议每个文件使用唯一通道。本机 `src.zip` 的 FileLock 与固定源码字节相同。原生 [UnixFileDispatcherImpl.c](https://github.com/adoptium/jdk21u/blob/2ab10ca20c191701c3a9f3153bfc6e93d63714c1/src/java.base/unix/native/libnio/ch/UnixFileDispatcherImpl.c)使用 fcntl 的 F_SETLK/F_SETLKW，blob `a24f0503e557955c074814de05ebea5507056624` 已按目录 API 与原字节核对。源码只作参考，没有复制进业务代码；来源、原错误路径的404和文档文本断言失败保存在 `.runtime/alpha14-posix-lock-research*/`。

`npm run test:bundled-writer` 直接使用实际发行目录的内置 Java，逐项核对准确核心、原 JNA Jar 和许可摘要，并验证实际文件身份、授予、借用和释放。Windows 同时检查系统进程快照的本 JVM 出生。完整包内运行结果以[实施记录](./implementation-status.md)与平台报告为准。

## Windows 只读进程快照参考

Java 无法读取当前 PID 出生时间时，核心调用 `ntdll` 的 `NtQuerySystemInformation(SystemProcessInformation)`，只补充出生元数据。固定布局参考来自 [Wine 10.0 的 winternl.h](https://github.com/wine-mirror/wine/blob/b073859675060c9211fcbccfd90e4e87520dc2c2/include/winternl.h)，提交 `b073859675060c9211fcbccfd90e4e87520dc2c2`，该文件 blob 为 `0bae9fbf3859bf72bd05f331cb460acbb0563a4f`。Wine 为 LGPL-2.1；本轮仅参考 API 字段布局，没有复制或链接 Wine 实现，也未将其加入发行物。

[Microsoft 接口文档](https://learn.microsoft.com/en-us/windows/win32/api/winternl/nf-winternl-ntquerysysteminformation)说明该接口和返回结构可能变化。核心限制缓冲与增长次数，并核验长度、链偏移、指针宽度、重复 PID 和本 JVM 的实际出生；核验失败继续未知。发送停止信号仍检查原 Java 句柄的出生，不凭系统快照停止进程。独立验收探针通过 Windows CIM 读取出生信息，与核心解析分别核对。

原固定头文件、许可与 Microsoft 页面及其摘要保存在 `.runtime/research-process-snapshot-2026-11-10/`。本机前后稳定的527条 CIM 出生记录与原生快照一致；当时没有可用的受限候选，受限专项对照未执行，原失败和条件跳过见[研究记录](./research/workspace-writes-2026-11-10.md)。

## Git 参考

Git v2.51.1 提交 `81f86aacc4eb74cdb9c2c8082d36d2070c666045` 的 lockfile API 与 worktree 文档用于理解描述符、原子意图及注册现场的语义。Git 为用户环境中的外部工具；本轮未引入或复制 GPL Git 实现。来源和实现取舍见[根写入保护研究](./research/workspace-writes-2026-11-10.md)与[Git worktree 研究](./research/git-workspaces-2026-11-09.md)。

alpha.19另核对固定Git提交`67ad42147a7acc2af6074753ebd03d904476118f`的差异缓存刷新源码、配置与`GIT_INDEX_FILE`文档。差异读取在私有index副本上完成，原Git实现未复制或加入发行物；原始字节、Git blob与SHA-256见[检查点来源](./research/checkpoint-sources-2026-11-15.json)，独立复现及取舍见[检查点研究](./research/checkpoints-2026-11-15.md)。
