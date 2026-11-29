# Windows 新鲜后代快照：证据、设计与验证边界

记录日期为2026-11-28；状态于2026-11-29更新。本研究保留原99轮功能目标、原Team方法的40秒断言及既有持久化与身份核验，不以放宽期限或减少核验换取通过。

## 证据状态

原`team-paired-current166-win32-02`真实退出1，目标方法1项测试、1项失败。其安全投影中，REJECTED轮询sleep观测包络为39.9857399秒；`originalDescendants`下`getProcessPids0`叶采样Core49条、Worker46条，涉及准备、复制、检查点与收尾。`sourceSnapshot`为零观测，故没有选8→6 Git启动合并作为本次修复。

采样次数不是累计耗时、CPU占比或因果证明，零采样也不代表未执行。安全投影摘要为本地`paired-jfr-case02-reader-output-01/summary.json`，SHA-256：

`8628a8ca8673ec71eefd0f13f015ac2bd6ddd73e0d5a8cfae17ae5c51dbfa31e`

候选已独立静审PASS；focused03真实结果为41项：40通过、1条件跳过、0失败、0错误，原Team方法通过。后续 full01 完整回归为 889 项、860 通过、1 错误、28 条件跳过；错误发生于物理别名崩溃夹具的原生锁释放边界，原证据保留。仅在原有的子进程停止确认后补齐同一文件原生锁可得的有界同步，生产守卫及原断言未变，隔离守卫套件 8/8 通过。新的 full02 于 **2026-11-29 13:43:08.209（UTC+8）实际退出 0**：68 套、889 项中 861 通过、0 失败、0 错误、28 条件跳过，独立终审 10/10 通过。相同最终 JAR 的本机通用协议 36/36 及独立终审 12/12 随后通过。实际结果由执行收据提供，本文未启动测试；后续通过不证明旧失败的精确原因或性能改善。

## 优化方向

固定本机JDK的`ProcessHandleImpl.descendants()`先取得全系统PID、PPID、出生时间，再按父PID与父出生时间≤子出生时间进行BFS，并用采样出生时间构造句柄。Windows native路径为全系统记录取得出生事实；每次观察新后代都会进入该枚举边界。

候选每次调用取得一份新的`NtQuerySystemInformation(SystemProcessInformation)`详细快照，在内存建立PID/PPID/原始CreateTime关系，只为选中的后代解析fresh `ProcessHandle`并复核birth。它减少的是全系统逐项句柄查询方向，不减少必要的父/子身份核验；收益仍需实际比较。

沿用1MiB起步、最多8次、最高32MiB的有界缓冲区增长。一次逻辑捕获可能因长度变化多次调用native API，不能承诺固定一次系统调用；不跨命令、检查轮次或线程inspection缓存后代授权信息。

## 身份与失败边界

- 原父进程的存活与精确birth在捕获前后均核验；父PID被复用、出生事实不足或核验异常时，不采用新增后代。
- 新PPID解析不能只靠self PID/birth证明布局正确。详细捕获另核验本JVM实际parent PID、可读birth及native父记录，要求父raw ticks≤self；缺项或不符就失败。旧`capture/parse`仍保留原语义和可用性。
- selector核对精确root PID/birth，相关链缺birth、结构环或超过32768实际后代时拒绝。父晚于子表示旧PPID关联不能成立，排除该分支；无法关联到root的孤儿不被补接，也不产生历史树完整性结论。
- 原始100ns ticks用于父子顺序和排序；相同ticks允许“≤”，并以depth/PID稳定排序，使祖先先于后代。同分辨率相等仍有歧义，不能宣称排除所有PID复用。
- fresh selected handle的可读birth必须与快照一致；cached birth核验不符时，JDK `info()`会清空身份，`startInstant()`为空。不能把空身份当作已退出或改用数值PID授予停止权限。
- native、解析、选择或选中句柄核验不完整时，回退原`parent.descendants()`，并保留父后核验与下游UNKNOWN/停止核验。快照既非原子身份锁，也不证明完整历史后代均已结束；候选不扩大stop权限。

## 固定来源与后续验证

本机JDK21.0.13+9源包`src.zip`的唯一成员`java.base/java/lang/ProcessHandleImpl.java`：25411B，SHA-256：

`765d8e29ef5ef550c1b5952875c2cfc37217f9f915fc9b4beca128ebaf9fe14e`

该固定成员465–512行显示全系统枚举、BFS和“≤”；523–524、605–615、638–641行显示cached startTime不符后清空身份、非正时间返回empty。以本机成员身份为核验依据；上游master仅作参考，不冒充本机版本。

官方primary references：

- [Microsoft NtQuerySystemInformation](https://learn.microsoft.com/en-us/windows/win32/api/winternl/nf-winternl-ntquerysysteminformation)：系统进程信息与父PID字段；native布局仍需兼容性守卫。
- [OpenJDK21u ProcessHandleImpl](https://github.com/openjdk/jdk21u/blob/master/src/java.base/share/classes/java/lang/ProcessHandleImpl.java)：后代选择及cached birth身份语义。
- [OpenJDK21u Windows native实现](https://github.com/openjdk/jdk21u/blob/master/src/java.base/windows/native/libjava/ProcessHandleImpl_win.c)：Windows枚举及出生时间读取边界。

定向覆盖包括32/64位无符号PPID、raw ticks、父复用、相关环/缺birth、边界数量、排序、legacy回退，以及真实Windows self-parent→selector→handle链。完整回归与同一 JAR 的实际结果见[alpha.33 QA](../qa/alpha33-context-compaction-win32.json)。full02 summary SHA-256 为 `bb59ae61ea36e15aa82be67235deea55177a01ed5cca688999d1799eb87168de`；JAR SHA-256 为 `ba0365e5b1c3177a5af1bcdf0b36d3665a665f92e0dcf0241e7c5dac8d30ac9c`。原构建日志的中文绝对路径乱码原样保留，直接源码、报告和 JAR 字节归档另建来源链，不声称精确日志路径或可重现构建证明。另行执行的 99 轮 JAR 修正尝试 12/12 及明确范围独立终审 13/13 已通过，先前采集器 HTTP 400 的失败原样保留；其 summary SHA-256 为 `4020f76e0da6dcea2bb2320691d84296f9565becf923d243dd90206d545dc5c0`。准确提交三平台 CI 和完整历史后代树停止不由这些本机结果替代。原始 JFR 继续保留本地封存，不随本研究文档远程发布。
