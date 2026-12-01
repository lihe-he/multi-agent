# 任务用户查询：实际 Git 现场与独立授权投影

日期：2026-12-01。沿用[启动现场研究](git-workspaces-2026-11-09.md)与[检查点研究](checkpoints-2026-11-15.md)，本轮再读取 Git 固定提交的三份原始文档，核对任务用户查询所需的 Git 目录和 worktree 边界。

## 固定开源来源

`git ls-remote` 将 Git `v2.51.0^{}` 解析为提交 `c44beea485f0f2feaf460e2ac87fdd5608d63cf0`。通过 HTTPS 读取该提交的下列文档，原文件保存于 `.runtime/alpha42-task-query-research/oss/`：

| 原始文件 | SHA-256 |
| --- | --- |
| [git-rev-parse.adoc](https://github.com/git/git/blob/c44beea485f0f2feaf460e2ac87fdd5608d63cf0/Documentation/git-rev-parse.adoc) | `f5ff18499a1cf6ada45d2521a072e817d678b892a70a38328d331f8ad811ec9f` |
| [git-worktree.adoc](https://github.com/git/git/blob/c44beea485f0f2feaf460e2ac87fdd5608d63cf0/Documentation/git-worktree.adoc) | `ee5c40272452ffb4dbb354b549770f851cc7d51a98accf816f9e5ec9d8d2690c` |
| [gitrepository-layout.adoc](https://github.com/git/git/blob/c44beea485f0f2feaf460e2ac87fdd5608d63cf0/Documentation/gitrepository-layout.adoc) | `39ce8d137a30e1fd80eeae146b1c424e56f688f4ddd001259eb98543d3209439` |

Git 为 GPL-2.0；本轮只参考命令/布局语义，不复制上游实现、引入 Git 库或运行上游测试，不声称最新版本、标签签名已验证或本机 Git 二进制等同于该提交。

## 本项目取舍

- `rev-parse` 文档分别定义 git-dir、git-common-dir、show-toplevel 与 bare 标志，输出路径可能是相对路径。查询核验把 Git/common 目录按实际 work root 解析为真实路径，同时要求 top-level 为该任务现场，不能只检查 `.git` 存在。
- 仓库布局文档明确 `.git` 可以是指针文件，linked worktree 还通过公共目录和反向 gitdir 文件关联。所选现场复用已有 ownership/注册检查；默认 legacy clone 则要求独立 `.git` 目录，不能把共享指针冒称独立 clone。
- `git-worktree` 的 lock 保护注册条目免于清理并影响 move/remove 行为，不是隔离或独占写入保证。查询继续依赖核心目录身份和原根写入保护的各自门禁，不用一个 lock 字段替代所有权。
- 不为查询授权重新计算全 workspace fingerprint；这样做会在 scope 过滤前读取范围外正文。主体保存任务已记录的字符串指纹，实际授权内容在后续 scoped capture 中单独观察、摘要和重验。

独立 TASK_USER 策略、整数授权/合同版本与字符串内容指纹的区分、锁内事实投影/锁外 I/O/锁内重验，以及路径重定向拒绝都是本项目的业务约束，不能归因于 Git 文档。当前主体基础也不能代替后续实际 scope 过滤、撤权检查、查询服务、上下文绑定或完整产品验收。
