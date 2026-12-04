import { useEffect, useRef, useState } from 'react';
import { ArrowRight, RefreshCw, Search } from 'lucide-react';
import { api, ApiError, currentConnection } from './api';
import type { KeywordSelectionDiagnostic, RetrievalConsumption, RetrievalDiagnosticPage, RetrievalFeedbackTarget, SourceRetrievalCandidate, SourceRetrievalDiagnostic } from './types';
import { QueryCapabilities, SourceCoverage, queryTitle } from './ProjectQuery';
import { RetrievalFeedback } from './RetrievalFeedback';
import { RetrievalSelectionList, retrievalSourceLabels } from './RetrievalSelection';
import { Empty, formatTime, SectionHeading } from './ui';
import './retrieval-diagnostics.css';

const object = (value: unknown): value is Record<string, unknown> => value !== null && typeof value === 'object' && !Array.isArray(value);
const integer = (value: unknown) => typeof value === 'number' && Number.isSafeInteger(value) && value >= 0;
const statusLabels: Record<string, string> = { PREPARED: '处理中', COMPLETED: '记录完成', PARTIAL: '部分完成', OK: '分析返回', FAILED: '失败', UNKNOWN: '结果待核对', CANCELLED: '已取消', NOT_EVALUATED: '未分析', UNAVAILABLE: '不可用', ACKNOWLEDGED: '工具返回', REJECTED: '工具拒绝', PENDING: '尚未返回', INTERRUPTED: '已中断' };
const text = (value?: string) => value || '未记录';
const plainStatus = (value?: string) => value ? `${statusLabels[value] || value} (${value})` : '未记录';
const validSelection = (value: unknown): value is KeywordSelectionDiagnostic => object(value) && value.kind === 'KEYWORD_SELECTION'
  && typeof value.id === 'string' && typeof value.queryId === 'string' && Array.isArray(value.selections) && value.selections.length <= 8;
const validSource = (value: unknown, taskId: string, projectId: string): value is SourceRetrievalDiagnostic => object(value)
  && value.kind === 'SOURCE_QUERY' && typeof value.id === 'string' && value.taskId === taskId && value.projectId === projectId
  && object(value.query) && Array.isArray(value.candidates) && value.candidates.length <= 1000
  && value.candidates.every(item => object(item) && typeof item.candidateId === 'string' && integer(item.ordinal));

export function RetrievalDiagnostics({ taskId, projectId, initialDiagnosticId = '', onRequest }: {
  taskId: string; projectId: string; initialDiagnosticId?: string; onRequest: (requestId: string) => void;
}) {
  const connection = currentConnection();
  const [page, setPage] = useState<RetrievalDiagnosticPage | null>(null), [before, setBefore] = useState(0), [refresh, setRefresh] = useState(0);
  const [focused, setFocused] = useState<KeywordSelectionDiagnostic | SourceRetrievalDiagnostic | null>(null);
  const [error, setError] = useState(''), [feedback, setFeedback] = useState<{ target: RetrievalFeedbackTarget; label: string; candidate: boolean; existingOnly?: boolean } | null>(null);
  const [filter, setFilter] = useState<'ALL' | 'KEYWORD_SELECTION' | 'SOURCE_QUERY'>('ALL');
  const targets = useRef(new Map<string, HTMLElement>());
  useEffect(() => {
    let active = true, timer: ReturnType<typeof setTimeout> | undefined;
    const controller = new AbortController(); setPage(null); setFocused(null); setError('');
    async function read() {
      try {
        const base = `/tasks/${encodeURIComponent(taskId)}/retrieval-diagnostics`;
        const [next, detail] = await Promise.all([
          api<RetrievalDiagnosticPage>(`${base}?before=${before}&limit=30`, { signal: controller.signal }),
          initialDiagnosticId ? api<KeywordSelectionDiagnostic | SourceRetrievalDiagnostic>(`${base}/${encodeURIComponent(initialDiagnosticId)}`, { signal: controller.signal }) : Promise.resolve(null),
        ]);
        if (!active || connection !== currentConnection()) return;
        if (!next || !Array.isArray(next.selections) || !next.selections.every(validSelection) || !Array.isArray(next.diagnostics)
          || !next.diagnostics.every(item => validSource(item, taskId, projectId)) || !integer(next.cursor) || typeof next.hasMore !== 'boolean'
          || next.selections.reduce((sum, entry) => sum + entry.selections.length, 0) > 8 || next.diagnostics.length > 100
          || next.selections.some(entry => entry.selections.some(item => item.projectId !== undefined && item.projectId !== projectId))) {
          throw new Error('检索诊断与当前任务不一致，请重新读取。');
        }
        if (detail && (detail.id !== initialDiagnosticId || !(validSelection(detail) || validSource(detail, taskId, projectId)))) throw new Error('返回的诊断不是指定原记录，请重新读取。');
        setPage(next); setFocused(detail); setError('');
      } catch (cause) {
        if (!active || connection !== currentConnection()) return;
        if (cause instanceof ApiError && [401, 403, 404, 409, 410].includes(cause.status)) { setPage(null); setFocused(null); setFeedback(null); }
        setError(cause instanceof Error ? cause.message : '无法读取检索诊断。');
      }
      if (active && before === 0) timer = setTimeout(read, 3000);
    }
    void read();
    return () => { active = false; controller.abort(); clearTimeout(timer); };
  }, [taskId, projectId, connection, before, refresh, initialDiagnosticId]);
  useEffect(() => {
    const node = targets.current.get(initialDiagnosticId);
    if (node) { node.focus({ preventScroll: true }); node.scrollIntoView({ block: 'start' }); }
  }, [initialDiagnosticId, Boolean(page)]);
  const annotate = (diagnosticId: string, label: string, candidateId?: string) => setFeedback({
    target: { diagnosticId, ...(candidateId ? { candidateId } : {}) }, label, candidate: Boolean(candidateId),
  });
  const selections = page ? focused?.kind === 'KEYWORD_SELECTION' && !page.selections.some(item => item.id === focused.id) ? [focused, ...page.selections] : page.selections : [];
  const sources = page ? focused?.kind === 'SOURCE_QUERY' && !page.diagnostics.some(item => item.id === focused.id) ? [focused, ...page.diagnostics] : page.diagnostics : [];
  return <section className="retrieval-diagnostics" aria-label="任务检索诊断">
    <SectionHeading title="检索诊断" subtitle="区分原查询、用户选择与实际请求绑定；历史读取不会重新执行分析。"
      action={<button type="button" className="button secondary small" onClick={() => setRefresh(value => value + 1)}><RefreshCw size={14} />刷新诊断</button>} />
    <div className="diagnostic-filters"><label>记录类型<select value={filter} onChange={event => setFilter(event.target.value as typeof filter)}>
      <option value="ALL">全部</option><option value="KEYWORD_SELECTION">用户选材</option><option value="SOURCE_QUERY">SOURCE 符号调用</option>
    </select></label><span>用户选材固定列出；SOURCE 历史按原游标分页。</span></div>
    {error && <p role="alert" className="form-error">{error}</p>}
    {!page && !error && <p role="status" className="muted-text">正在读取检索诊断…</p>}
    {page && !page.selections.length && !page.diagnostics.length && <Empty icon={<Search size={25} />} title="此任务尚无检索诊断" description="已选资料或实际 SOURCE 调用会在这里记录。旧版本内部调用不推测补造。" />}
    {page && filter !== 'SOURCE_QUERY' && selections.map(entry => <article key={entry.id} tabIndex={-1} ref={node => { if (node) targets.current.set(entry.id, node); else targets.current.delete(entry.id); }}
      className={`card retrieval-diagnostic ${initialDiagnosticId === entry.id ? 'focused' : ''}`}>
      <header><h3>用户选材 · {entry.selections.length} 项</h3><span>{entry.query?.status ? plainStatus(entry.query.status) : plainStatus(entry.status)}</span></header>
      <p className="form-note">以下是任务中固定的资料引用。是否写入某次请求，见下方绑定记录。</p>
      {entry.query ? <><p>{entry.query.condition.kind === 'TYPESCRIPT_SYMBOL_V1' ? '原符号名称' : entry.query.condition.kind?.startsWith('TYPESCRIPT_') ? '原关系查询' : '原关键词'}　<code>{queryTitle(entry.query)}</code> · {text(entry.query.condition.kind)}</p>
        <p>原查询耗时　{entry.query.timing?.elapsedMillis === undefined ? '未记录' : `${entry.query.timing.elapsedMillis} 毫秒`} · {formatTime(entry.query.timing?.completedAt)}</p>
        <details><summary>原查询能力、覆盖与版本</summary><QueryCapabilities capabilities={entry.query.capabilities} />
          <ul className="diagnostic-source-coverage">{entry.query.condition.sourceKinds.map(kind => <SourceCoverage key={kind} label={retrievalSourceLabels[kind] || kind} item={entry.query?.coverage?.sources?.[kind]} />)}</ul>
        </details></> : <p className="form-note">当前无法读取原查询；固定编号与版本记录保留，不恢复旧摘录。</p>}
      <ol className="diagnostic-selection-order">{entry.selections.map(item => <li key={item.candidateId}>任务选材顺序 #{item.selectionOrdinal} · {retrievalSourceLabels[item.sourceKind]}</li>)}</ol>
      <RetrievalSelectionList items={entry.selections} />
      <div className="diagnostic-actions"><button type="button" className="text-button" onClick={() => annotate(entry.id, `原${entry.query?.condition.kind === 'TYPESCRIPT_SYMBOL_V1' ? '符号' : '关键词'}查询 ${entry.queryId}`)}>报告缺失参考</button>
        {entry.selections.map(item => <button type="button" className="text-button" key={item.candidateId} onClick={() => annotate(entry.id, `任务选材 #${item.selectionOrdinal}`, item.candidateId)}>标记选材 #{item.selectionOrdinal} 无关</button>)}
      </div>
      <Consumptions items={entry.consumptions} onRequest={onRequest} />
      <details><summary>原查询编号</summary><code>{entry.queryId}</code></details>
    </article>)}
    {page && filter !== 'KEYWORD_SELECTION' && sources.map(entry => <article key={entry.id} tabIndex={-1} ref={node => { if (node) targets.current.set(entry.id, node); else targets.current.delete(entry.id); }}
      className={`card retrieval-diagnostic ${initialDiagnosticId === entry.id ? 'focused' : ''}`}>
      <header><h3>{sourceTitle(entry)}</h3><span>{formatTime(entry.createdAt)}</span></header>
      {entry.visibility === 'SOURCE_UNAVAILABLE' ? <>
        <p className="diagnostic-warning">原 SOURCE 当前不可读取（SOURCE_UNAVAILABLE）。保留原调用身份；查询、定位、覆盖计数和请求绑定已隐藏，不能按无命中处理。</p>
        <button type="button" className="text-button" onClick={() => setFeedback({ target: { diagnosticId: entry.id }, label: '原 SOURCE 的人工意见', candidate: false, existingOnly: true })}>查看已记录意见</button>
      </> : <>
      <dl className="diagnostic-metadata"><dt>工具状态</dt><dd>{plainStatus(entry.toolState)}</dd><dt>分析状态</dt><dd>{plainStatus(entry.queryStatus)}</dd>
        <dt>记录状态</dt><dd>{plainStatus(entry.status)}</dd><dt>本次耗时</dt><dd>{entry.elapsedMs === undefined ? '未记录' : `${entry.elapsedMs.toLocaleString()} 毫秒`}</dd>
        <dt>当前读取</dt><dd>原调用保存的定位与版本，不代表当前文件仍有效。</dd>
        <dt>结果数</dt><dd>{entry.resultCount ?? '未记录'} · {text(entry.emptyMeaning)}</dd>
      </dl>
      {entry.reasons?.length ? <p className="diagnostic-warning">分析限制：{entry.reasons.join('、')}</p> : null}
      <QueryCapabilities capabilities={entry.capabilities} label="本次 SOURCE 入口能力" />
      <details><summary>原查询条件</summary><DiagnosticFacts value={entry.query} /></details>
      <details><summary>来源与固定引擎版本</summary><dl className="diagnostic-metadata">
        <dt>快照</dt><dd><code>{text(entry.snapshotId)}</code></dd><dt>原 manifest 摘要</dt><dd><code>{text(entry.manifestDigest)}</code></dd>
        <dt>分析视图</dt><dd><code>{text(entry.analysisViewId)}</code></dd><dt>代次</dt><dd><code>{text(entry.generationId)}</code></dd>
        <dt>符号绑定级别</dt><dd>{text(entry.semanticLevel)}<p className="form-note">语言引擎的符号绑定不表示语义检索服务已启用。</p></dd>
      </dl>{entry.engine ? <DiagnosticFacts value={entry.engine} /> : <p>固定引擎元数据未记录。</p>}</details>
      <section className="diagnostic-coverage" aria-label="SOURCE 覆盖事实">
        <Coverage title="捕获覆盖" value={entry.captureCoverage} /><Coverage title="分析覆盖" value={entry.analyzerCoverage} /><Coverage title="合并覆盖" value={entry.coverage} />
      </section>
      {entry.supervisor && <details><summary>监管结果与停止事实</summary><dl className="diagnostic-metadata">
        <dt>原结果</dt><dd>{text(entry.supervisor.outcome)}</dd><dt>清理</dt><dd>{text(entry.supervisor.cleanup)}</dd>
      </dl><p className="form-note">停止覆盖仅代表已观察进程，不证明完整历史后代树已停止。</p></details>}
      <SourceCandidates items={entry.candidates} onFeedback={candidateId => annotate(entry.id, sourceTitle(entry), candidateId)} />
      <button type="button" className="text-button" onClick={() => annotate(entry.id, sourceTitle(entry))}>报告缺失参考</button>
      <Consumptions items={entry.consumptions} onRequest={onRequest} />
      </>}
      <details><summary>{entry.visibility === 'SOURCE_UNAVAILABLE' ? '原调用身份' : '原调用与消息摘要'}</summary><dl className="diagnostic-metadata">
        {Object.entries({ '诊断编号': entry.id, 'Agent 运行': entry.agentRunId, '产生工具的模型请求': entry.modelRequestId, '工具调用': entry.toolCallId, '原操作': entry.operationId, 'Worker 租约': entry.workerLeaseId,
          ...(entry.visibility === 'SOURCE_UNAVAILABLE' ? {} : { '本地结果摘要': entry.resultDigest, '交付消息摘要': entry.messageDigest, '消息形式': entry.presentation }) }).map(([name, value]) => <div className="diagnostic-pair" key={name}><dt>{name}</dt><dd><code>{text(value)}</code></dd></div>)}
      </dl>{entry.modelRequestId && <button type="button" className="text-button" onClick={() => onRequest(entry.modelRequestId!)}>查看产生工具的模型请求<ArrowRight size={14} /></button>}</details>
    </article>)}
    <div className="diagnostic-actions">
      {before > 0 && <button type="button" className="button secondary small" onClick={() => setBefore(0)}>返回最新 SOURCE 记录</button>}
      {page?.hasMore && filter !== 'KEYWORD_SELECTION' && <button type="button" className="button secondary small" onClick={() => setBefore(page.cursor)}>加载更早 SOURCE 记录</button>}
    </div>
    {feedback && <RetrievalFeedback key={JSON.stringify([taskId, feedback.target])} endpoint={`/tasks/${encodeURIComponent(taskId)}/retrieval-feedback`}
      projectId={projectId} taskId={taskId} target={feedback.target} label={feedback.label} initialKind={feedback.candidate ? 'IRRELEVANT' : 'MISSING_REFERENCE'}
      existingOnly={feedback.existingOnly || sources.some(entry => entry.id === feedback.target.diagnosticId && entry.visibility === 'SOURCE_UNAVAILABLE')}
      onClose={() => setFeedback(null)} onUnavailable={message => { setFeedback(null); setPage(null); setError(message); }} />}
  </section>;
}

function sourceTitle(entry: SourceRetrievalDiagnostic) {
  if (entry.visibility === 'SOURCE_UNAVAILABLE') return 'SOURCE 原记录 · 当前不可读取';
  const { query } = entry;
  const position = query.position ? `:${query.position.line + 1}:${query.position.character + 1}` : '';
  return `${({ symbols: '符号', definition: '定义', references: '引用' } as Record<string, string>)[query.operation || ''] || 'SOURCE 查询'}：${query.name || query.path || '条件未记录'}${position}`;
}

function Consumptions({ items = [], onRequest }: { items?: RetrievalConsumption[]; onRequest: (id: string) => void }) {
  return <section className="diagnostic-consumptions" aria-label="实际请求绑定"><h4>实际请求绑定</h4>
    {!items.length && <p>尚无后续请求绑定。选中资料或本地分析返回不代表已经发送。</p>}
    {items.map((item, index) => <article key={`${item.modelRequestId}-${item.messageIndex ?? item.retrievalContext?.messageIndex}-${index}`}>
      <p><strong>{item.requestKind === 'CONTEXT_COMPACTION' ? '压缩请求' : item.requestKind === 'MODEL_RESPONSE' ? '普通请求' : '原请求类型未记录'}</strong> · {item.omitted ? '仅包含结果省略回执' : '已写入请求正文'}</p>
      <p>{item.state === 'SUCCEEDED' && item.remoteOutcome === 'RESPONSE_RECEIVED' ? '已收到模型响应' : item.state === 'DISPATCHING' ? '等待发送回执' : item.state === 'UNKNOWN' || item.remoteOutcome === 'UNKNOWN' ? '远端接收未知' : `原请求状态 ${item.state}`}</p>
      <dl className="diagnostic-metadata"><dt>消息位置</dt><dd>{(item.messageIndex ?? item.retrievalContext?.messageIndex) === undefined ? '未记录' : `第 ${(item.messageIndex ?? item.retrievalContext!.messageIndex) + 1} 条`}</dd>
        <dt>消息摘要</dt><dd><code>{text(item.messageDigest || item.retrievalContext?.messageDigest)}</code></dd><dt>完整请求</dt><dd>{item.inputBytes === undefined ? '字节数未记录' : `${item.inputBytes.toLocaleString()} 字节`}<br /><code>{text(item.inputDigest)}</code></dd></dl>
      <button type="button" className="text-button" onClick={() => onRequest(item.modelRequestId)}>查看该模型请求<ArrowRight size={14} /></button>
    </article>)}
  </section>;
}

function SourceCandidates({ items, onFeedback }: { items: SourceRetrievalCandidate[]; onFeedback: (id: string) => void }) {
  const [limit, setLimit] = useState(30);
  return <section aria-label="SOURCE 候选定位"><h4>候选定位与原版本（{items.length} 项）</h4>
    <p className="form-note">仅显示原调用的版本定位，不从实时目录补取源码。位置按一基显示，原协议使用零基 UTF-16。</p>
    {!items.length && <p>本次没有已记录候选；结合上方覆盖与分析状态判断。</p>}
    {items.slice(0, limit).map(item => <article className="diagnostic-candidate" key={item.candidateId}>
      <p><strong>{item.path || '位置已隐藏'}</strong>{item.range && `:${item.range.start.line + 1}:${item.range.start.character + 1}`} · {item.namespace || 'namespace 未记录'} / {item.kind || 'role 未记录'} · {item.role}</p>
      <details><summary>分组、候选与版本</summary><dl className="diagnostic-metadata">{Object.entries({ '候选': item.candidateId, '分组': item.groupId, '符号': item.symbolId, '来源': item.sourceId, '版本': item.version, '内容摘要': item.sha256 }).map(([name, value]) => <div key={name} className="diagnostic-pair"><dt>{name}</dt><dd><code>{text(value)}</code></dd></div>)}</dl></details>
      <button type="button" className="text-button" onClick={() => onFeedback(item.candidateId)}>标记无关资料</button>
    </article>)}
    {items.length > limit && <button className="text-button" type="button" onClick={() => setLimit(value => value + 30)}>展开其余候选（{items.length - limit} 项）</button>}
  </section>;
}

function Coverage({ title, value }: { title: string; value?: Record<string, unknown> }) {
  return <details><summary>{title}</summary>{value ? <DiagnosticFacts value={value} /> : <p>未记录，不能按完整或零结果处理。</p>}</details>;
}

function DiagnosticFacts({ value, depth = 0 }: { value: unknown; depth?: number }) {
  if (typeof value === 'boolean') return <span>{value ? 'true（是）' : 'false（否）'}</span>;
  if (value == null) return <span>未记录</span>;
  if (!object(value) && !Array.isArray(value)) return <span>{String(value)}</span>;
  if (depth >= 5) return <p className="form-note">更深层明细未在此展开，原记录保持。</p>;
  if (Array.isArray(value)) return <><ul className="diagnostic-fact-list">{value.slice(0, 30).map((entry, index) => <li key={index}><DiagnosticFacts value={entry} depth={depth + 1} /></li>)}</ul>
    {value.length > 30 && <p>此节仅展示前 30 / {value.length} 项。</p>}</>;
  return <dl className="diagnostic-metadata">{Object.entries(value).slice(0, 40).map(([key, entry]) => <div key={key} className="diagnostic-pair"><dt>{key}</dt><dd><DiagnosticFacts value={entry} depth={depth + 1} /></dd></div>)}
    {Object.keys(value).length > 40 && <p>此节仅展示前 40 个字段。</p>}</dl>;
}
