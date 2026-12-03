# 检索资料如何进入模型请求

核验日期：2026-12-02。参考项目为 LlamaIndex，版本 `v0.12.52`。用 `git ls-remote` 核对附注标签指向的提交 `68f8ea390b70e9e9fe97ac4e4bca6d97cc0190eb`，分别按标签和提交下载 `citation_query_engine.py`，两次原始文件 SHA-256 均为 `58f1be5946f3d6ca92a7ff9891e5c76dbcf19559c82f738bf640e6a9c9848ec6`。

[`_create_citation_nodes`](https://github.com/run-llama/llama_index/blob/68f8ea390b70e9e9fe97ac4e4bca6d97cc0190eb/llama-index-core/llama_index/core/query_engine/citation_query_engine.py#L217-L241) 按序给用于回答的片段加上来源编号。[调用处](https://github.com/run-llama/llama_index/blob/68f8ea390b70e9e9fe97ac4e4bca6d97cc0190eb/llama-index-core/llama_index/core/query_engine/citation_query_engine.py#L285-L303) 将加工后的同一组片段记入检索事件并交给合成器。可借鉴的是：记录实际选入的那组资料，并保留它们的顺序和出处。

工作台的项目可能在查询后改变，知识也可以被停用，检索时的候选不能直接当作发送授权。任务草稿仅接收查询和候选 ID，宿主核对归属并固定服务端版本；在已授权的根阶段发出普通或压缩请求前，再核对资料及实际工作区。为核对真正发送的内容，请求账本分别记录资料消息和整个请求体的 SHA-256。上述授权、失效、预算和实际传输行为须由工作台自己的测试验证，上游源码不为这些行为背书。
