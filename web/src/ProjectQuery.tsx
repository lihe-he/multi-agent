import { useCallback, useLayoutEffect, useRef, useState } from 'react';
import { BookOpen, ChevronLeft, ChevronRight, FileCode2, ListPlus, LoaderCircle, MessagesSquare, RefreshCw, Search, X } from 'lucide-react';
import { api, ApiError, currentConnection } from './api';
import type { Memory, ProjectQueryResponse, PublicQueryKind, RetrievalCandidate, RetrievalCounts, RetrievalSourceCoverage, RetrievalSourceKind } from './types';
import { Empty, formatTime, kindLabel, SectionHeading } from './ui';
import { retrievalLocator, retrievalSourceLabels, selectionLimit, type RetrievalTaskDraft } from './RetrievalSelection';
import { RetrievalFeedback } from './RetrievalFeedback';
import { SymbolRelations, type RelationAnchor } from './SymbolRelations';
import './project-query.css';

const sourceOptions = [
  { kind: 'PROJECT_FILES', label: '项目文件', icon: FileCode2 },
  { kind: 'PROJECT_MEMORY', label: '项目记忆', icon: BookOpen },
  { kind: 'SESSION_MESSAGES', label: '会话记录', icon: MessagesSquare },
] as const;
const statusLabels: Record<string, string> = {
  QUEUED: '排队中', CAPTURING: '正在捕获来源', RUNNING: '正在检索', CANCEL_REQUESTED: '正在取消',
  COMPLETED: '已完成', PARTIAL: '部分完成', FAILED: '查询失败', CANCELLED: '已取消', INTERRUPTED: '已中断', UNKNOWN: '状态待核对',
};
const reasonLabels: Record<string, string> = {
  CAPTURE_FAILED: '捕获失败', DB_ROW_LIMIT: '达到记录数上限', DB_ROW_BYTE_LIMIT: '单条记录超过字节上限',
  DB_SOURCE_BYTE_LIMIT: '达到来源字节上限', DB_ROW_INVALID: '记录无效', FILE_COUNT_LIMIT: '达到文件数上限',
  FILE_TOO_LARGE: '文件过大', SNAPSHOT_BYTE_LIMIT: '达到快照字节上限', READ_DENIED: '无法读取文件',
  SENSITIVE_EXCLUDED: '已排除敏感路径', BUILD_DIRECTORY_EXCLUDED: '已排除构建目录', UNSUPPORTED_TYPE: '不支持的文件类型',
  SOURCE_CHANGED_DURING_CAPTURE: '捕获期间来源已变化', ENUMERATION_TIME_LIMIT: '达到枚举时限',
};
const keywordLimit = 500, symbolLimit = 100, pageSize = 100;
const count = (value?: number) => value ?? '未知';
const completeness = (value?: boolean) => value === true ? '完整' : value === false ? '不完整' : '未知';

export type QueryResult = { response: ProjectQueryResponse; cursors: number[] };
type RequestError = { message: string; retryCursors?: number[] };
type Pick = { queryId: string; candidateId: string; label: string };
const selectable = (row: RetrievalCandidate) => row.attribution.sourceKind === 'PROJECT_FILES' ? row.freshness === 'CAPTURED_OBSERVATION' : row.freshness === 'CURRENT';
const resultAvailable = (status: string) => status === 'COMPLETED' || status === 'PARTIAL';

export function ProjectQuery({ projectId, connected, memories, visible, onCreateTask }: {
  projectId?: string; connected: boolean; memories: Memory[]; visible: boolean; onCreateTask: (draft: RetrievalTaskDraft) => void;
}) {
  const [keyword, setKeyword] = useState('');
  const [queryKind, setQueryKind] = useState<PublicQueryKind>('KEYWORD_V1');
  const [sources, setSources] = useState<RetrievalSourceKind[]>(['PROJECT_FILES']);
  const [result, setResult] = useState<QueryResult | null>(null);
  const [error, setError] = useState<RequestError | null>(null);
  const [busy, setBusy] = useState<'create' | 'read' | null>(null);
  const [picks, setPicks] = useState<Pick[]>([]);
  const [feedback, setFeedback] = useState<{ candidateId?: string; label: string } | null>(null);
  const [relation, setRelation] = useState<RelationAnchor | null>(null);
  const draft = useRef<AbortController | null>(null);
  const active = useRef<AbortController | null>(null);
  const pendingId = useRef<string | null>(null);
  const resultsStart = useRef<HTMLDivElement>(null), focusNewPage = useRef(false);
  const connection = currentConnection();
  const symbols = queryKind === 'TYPESCRIPT_SYMBOL_V1';
  const querySources: RetrievalSourceKind[] = symbols ? ['PROJECT_FILES'] : sources;
  const queryLimit = symbols ? symbolLimit : keywordLimit;
  const memoryRevisions = querySources.includes('PROJECT_MEMORY') ? JSON.stringify(memories.map(m => [m.id, m.version, m.status])) : '';
  const includesDatabase = querySources.some(kind => kind !== 'PROJECT_FILES');
  const clearSelection = useCallback(() => { draft.current?.abort(); draft.current = null; setPicks([]); }, []);
  const clear = useCallback(() => {
    active.current?.abort(); active.current = null; pendingId.current = null;
    clearSelection(); setResult(null); setError(null); setBusy(null); setFeedback(null); setRelation(null);
  }, [clearSelection]);
  useLayoutEffect(() => {
    clear();
    return () => { active.current?.abort(); draft.current?.abort(); };
  }, [connection, memoryRevisions, clear]);
  useLayoutEffect(() => {
    if (!visible) {
      active.current?.abort(); active.current = null; clearSelection(); setBusy(null); setError(null); setFeedback(null);
      setRelation(null);
      if (includesDatabase) setResult(null);
    }
  }, [visible, includesDatabase, clearSelection]);
  useLayoutEffect(() => {
    if (result && focusNewPage.current) {
      focusNewPage.current = false;
      resultsStart.current?.focus({ preventScroll: true });
      resultsStart.current?.scrollIntoView({ block: 'start' });
    }
  }, [result]);

  const query = keyword.trim();
  const canSearch = Boolean(connected && projectId && query && querySources.length);
  async function run(cursors?: number[]) {
    if (!canSearch || !projectId || !visible || active.current || connection !== currentConnection()) return;
    const queryId = cursors ? result?.response.query.id : undefined;
    if (cursors && !queryId) return;
    const controller = new AbortController();
    active.current = controller; setBusy(queryId ? 'read' : 'create'); setError(null);
    const current = () => active.current === controller && !controller.signal.aborted && connection === currentConnection();
    const endpoint = `/projects/${encodeURIComponent(projectId)}/queries`;
    try {
      let next: ProjectQueryResponse;
      if (queryId) {
        const after = cursors?.at(-1) ?? 0;
        const path = after === 0 ? '' : `/candidates?afterOrdinal=${after}&limit=${pageSize}`;
        next = await api(`${endpoint}/${encodeURIComponent(queryId)}${path}`, { signal: controller.signal });
      } else {
        clearSelection(); setResult(null); setFeedback(null); setRelation(null);
        pendingId.current ??= crypto.randomUUID();
        next = await api(endpoint, { method: 'POST', signal: controller.signal, body: JSON.stringify({
          requestId: pendingId.current, condition: { kind: queryKind, query, sourceKinds: querySources, limit: queryLimit },
        }) });
      }
      if (!current()) return;
      if (next.query.projectId !== projectId || next.query.id !== next.page.queryId || (queryId && queryId !== next.query.id)
          || (next.query.condition.kind || 'KEYWORD_V1') !== queryKind
          || next.query.condition.query !== query || next.query.condition.sourceKinds.length !== querySources.length
          || next.query.condition.sourceKinds.some(kind => !querySources.includes(kind))
          || next.page.candidates.some(row => row.attribution.projectId !== projectId || !querySources.includes(row.attribution.sourceKind))) {
        clearSelection(); throw new Error('响应与当前项目或查询不一致，请重试。');
      }
      if (!resultAvailable(next.query.status)) clearSelection();
      else if (queryId) setPicks(previous => previous.filter(ref => !next.page.candidates.some(row => row.id === ref.candidateId && !selectable(row))));
      focusNewPage.current = Boolean(cursors && result?.cursors.at(-1) !== cursors.at(-1));
      setResult({ response: next, cursors: cursors ?? [0] }); pendingId.current = null;
    } catch (cause) {
      if (!current()) return;
      if (cause instanceof ApiError && cause.status < 500 && cause.status !== 408 && cause.status !== 429) { pendingId.current = null; clearSelection(); }
      setError({ message: cause instanceof Error ? cause.message : '无法读取查询结果。', retryCursors: cursors });
    } finally {
      if (active.current === controller && !controller.signal.aborted) { active.current = null; setBusy(null); }
    }
  }

  function toggleCandidate(row: RetrievalCandidate) {
    if (!result || !resultAvailable(result.response.query.status) || !selectable(row) || !canSearch || active.current || error) return;
    const queryId = result.response.query.id;
    setPicks(previous => previous.some(ref => ref.candidateId === row.id) ? previous.filter(ref => ref.candidateId !== row.id)
      : previous.length >= selectionLimit ? previous : [...previous, { queryId, candidateId: row.id, label: `${retrievalSourceLabels[row.attribution.sourceKind]} · ${retrievalLocator(row.attribution.sourceKind, row.location)}` }]);
  }

  function openDraft() {
    if (!projectId || !result || !canSearch || !picks.length || busy || error || connection !== currentConnection()) return;
    draft.current?.abort(); const controller = new AbortController(); draft.current = controller;
    onCreateTask({ projectId, references: picks.map(({ queryId, candidateId }) => ({ queryId, candidateId })), signal: controller.signal,
      reject: message => { if (!controller.signal.aborted) { clear(); setError({ message }); } } });
  }

  if (!visible) return null;
  return <section className="card project-query" aria-label="项目统一检索">
    <SectionHeading title="在当前项目中检索" />
    <form onSubmit={event => { event.preventDefault(); void run(); }}>
      <label className="project-query-mode">检索方式<select aria-label="检索方式" value={queryKind} disabled={!connected || !projectId}
        onChange={event => { clear(); setQueryKind(event.target.value as PublicQueryKind); }}>
        <option value="KEYWORD_V1">关键词</option><option value="TYPESCRIPT_SYMBOL_V1">TypeScript 符号名称</option>
      </select></label>
      <fieldset className="project-query-sources" disabled={!connected || !projectId || symbols}>
        <legend>检索来源</legend>
        {sourceOptions.map(({ kind, label }) => <label key={kind}>
          <input type="checkbox" checked={querySources.includes(kind)} onChange={event => {
            clear(); setSources(event.target.checked ? [...sources, kind].sort() : sources.filter(item => item !== kind));
          }} />{label}
        </label>)}
      </fieldset>
      <div className="project-query-input">
        <Search size={18} aria-hidden="true" />
        <input aria-label={symbols ? '统一检索符号名称' : '统一检索关键词'} maxLength={256} value={keyword} placeholder={symbols ? '输入 TypeScript 符号名称…' : '输入关键词…'} disabled={!connected || !projectId}
          onChange={event => { clear(); setKeyword(event.target.value); }} />
        <button className="button primary" type="submit" disabled={!canSearch || !!busy}>
          {busy === 'create' ? <LoaderCircle size={15} className="spin" /> : <Search size={15} />}
          {busy === 'create' ? '检索中' : error && pendingId.current ? '重试检索' : result ? '重新检索' : '检索'}
        </button>
      </div>
      {symbols ? <p className="project-query-hint">按名称分析当前项目文件中的 TypeScript 符号。固定分析版本与覆盖以本次记录为准。</p>
        : sources.length === 0 && <p className="project-query-hint">请至少选择一个来源。</p>}
    </form>
    {error && <div className="project-query-error" role="alert">
      <p>{error.message}</p>
      {error.retryCursors ? <button className="button secondary small" onClick={() => void run(error.retryCursors)}><RefreshCw size={14} />重试读取此页</button>
        : pendingId.current && <span>重试会沿用本次请求编号。</span>}
    </div>}
    {busy === 'read' && <p className="project-query-reading" role="status"><LoaderCircle size={15} className="spin" />正在读取查询记录…</p>}
    {result && relation && projectId && !busy && !error && <SymbolRelations key={`${projectId}:${result.response.query.id}`} projectId={projectId}
      root={result.response} initial={relation} onRoot={() => { setRelation(null); void run(result.cursors); }} />}
    {result && !relation && !busy && !error && <div className="project-query-page" ref={resultsStart} tabIndex={-1}>
      <QueryDiagnostics response={result.response} onRefresh={() => void run(result.cursors)}
        onFeedback={() => setFeedback({ label: `查询“${result.response.query.condition.query}”的缺失参考` })} />
      {resultAvailable(result.response.query.status) && (result.response.page.candidates.length > 0 || picks.length > 0) && <section className="retrieval-picks" aria-label="任务资料选择">
        <div><strong>任务资料</strong><span aria-live="polite">已选 {picks.length} / {selectionLimit} 项</span>
          {picks.length > 0 && <button className="text-button" onClick={clearSelection}>清空选择</button>}
          <button className="button secondary small" disabled={!picks.length} onClick={openDraft}><ListPlus size={16} />用所选资料创建任务</button></div>
        {picks.length > 0 && <ul>{picks.map(pick => <li key={pick.candidateId}>{pick.label}<button className="icon-button" aria-label={`移除 ${pick.label}`} title="移除资料" onClick={() => setPicks(previous => previous.filter(ref => ref.candidateId !== pick.candidateId))}><X size={14} /></button></li>)}</ul>}
      </section>}
      <Pagination result={result} onPage={cursors => void run(cursors)} label="候选分页（列表顶部）" />
      <div className="project-query-results">
        {result.response.page.candidates.length ? result.response.page.candidates.map(candidate => <Candidate key={candidate.id} candidate={candidate}
          picked={picks.some(ref => ref.candidateId === candidate.id)} full={picks.length >= selectionLimit} available={resultAvailable(result.response.query.status)} onToggle={() => toggleCandidate(candidate)}
          onFollowup={symbols && resultAvailable(result.response.query.status) && result.response.query.result?.navigation?.available
            ? operation => { clearSelection(); setFeedback(null); setRelation({ parent: result.response.query, candidate, operation, includeDeclaration: true }); } : undefined}
          onFeedback={() => setFeedback({ candidateId: candidate.id, label: `${retrievalSourceLabels[candidate.attribution.sourceKind]} · ${retrievalLocator(candidate.attribution.sourceKind, candidate.location)}` })} />)
          : <QueryEmpty query={result.response.query} />}
      </div>
      <Pagination result={result} onPage={cursors => void run(cursors)} label="候选分页（列表底部）" />
    </div>}
    {feedback && result && !error && projectId && <RetrievalFeedback key={JSON.stringify([projectId, result.response.query.id, feedback.candidateId])}
      endpoint={`/projects/${encodeURIComponent(projectId)}/retrieval-feedback`} projectId={projectId}
      target={{ queryId: result.response.query.id, ...(feedback.candidateId ? { candidateId: feedback.candidateId } : {}) }}
      label={feedback.label} initialKind={feedback.candidateId ? 'IRRELEVANT' : 'MISSING_REFERENCE'} onClose={() => setFeedback(null)}
      onUnavailable={message => { clear(); setError({ message }); }} />}
  </section>;
}

export function Pagination({ result: { cursors, response: { page } }, onPage, label }: { result: QueryResult; onPage: (cursors: number[]) => void; label: string }) {
  if (cursors.length < 2 && !page.hasMore) return null;
  return <nav className="project-query-paging" aria-label={label}>
    <button className="button secondary small" disabled={cursors.length < 2} onClick={() => onPage(cursors.slice(0, -1))}><ChevronLeft size={15} />上一页</button>
    <span>第 {cursors.length} 页</span>
    <button className="button secondary small" disabled={!page.hasMore} onClick={() => onPage([...cursors, page.cursor])}>下一页<ChevronRight size={15} /></button>
  </nav>;
}

function ReasonCounts({ reasons }: { reasons?: Record<string, number> }) {
  const entries = Object.entries(reasons ?? {});
  return entries.length ? <p className="project-query-reasons">覆盖原因　{entries.map(([reason, n]) => <span key={reason} title={reason}>{reasonLabels[reason] ?? reason} × {n}</span>)}</p> : null;
}

export function SourceCoverage({ label, item }: { label: string; item?: RetrievalSourceCoverage }) {
  const capture = item?.capture, query = item?.query;
  const consistency = item?.consistency === 'OBSERVED_STABLE_CAPTURE' ? '文件捕获时观察' : item?.consistency === 'TRANSACTIONAL_DB_CAPTURE' ? '数据库事务快照' : item?.consistency;
  return <li><strong>{label}</strong>
    {item ? <>
      {consistency && <span>{consistency}</span>}
      <span>已捕获 {count(capture?.capturedCount)} · 遗漏 {count(capture?.omittedCount)} · 失败 {count(capture?.failedCount)}</span>
      <span>扫描 {completeness(query?.scanComplete)} · 来源覆盖 {completeness(query?.sourceSetComplete)} · {query?.totalCountKnown === false ? '总命中数未知' : `匹配 ${count(query?.candidateCount)}`} · 返回 {count(query?.returnedCount)}</span>
      <ReasonCounts reasons={query?.reasonCounts ?? capture?.reasonCounts} />
      {item.snapshotId && <small>快照编号　{item.snapshotId}</small>}
      {item.manifestDigest && <small>原 manifest 摘要　<code>{item.manifestDigest}</code></small>}
    </> : <span>覆盖未知</span>}
  </li>;
}

export function queryTitle(query: ProjectQueryResponse['query']) {
  return query.condition.kind === 'TYPESCRIPT_DEFINITION_V1' ? '定义续查' : query.condition.kind === 'TYPESCRIPT_REFERENCES_V1' ? '引用续查' : query.condition.query || '查询';
}

export function QueryDiagnostics({ response: { query, page }, onRefresh, onFeedback }: { response: ProjectQueryResponse; onRefresh: () => void; onFeedback: () => void }) {
  const coverage = query.coverage, stats: RetrievalCounts = coverage?.query ?? coverage ?? {};
  const selected = query.condition.sourceKinds;
  const symbolQuery = Boolean(query.condition.kind?.startsWith('TYPESCRIPT_'));
  const totalUnknown = symbolQuery && (stats.totalCountKnown ?? query.result?.totalCountKnown) !== true;
  return <div className="project-query-diagnostics">
    <div className="project-query-summary">
      <strong>{statusLabels[query.status] ?? query.status}</strong>
      <span role="status">{totalUnknown ? `已返回 ${count(stats.returnedCount)} 条 · 总命中数未知` : `匹配 ${count(stats.candidateCount)} 条 · 返回 ${count(stats.returnedCount)} 条`} · 本页 {page.candidates.length} 条</span>
      <button className="text-button" onClick={onRefresh}><RefreshCw size={14} />刷新此查询</button>
    </div>
    <p>扫描完整度 {completeness(stats.scanComplete)} · 来源覆盖 {completeness(stats.sourceSetComplete)}</p>
    <p>{query.timing?.elapsedMillis === undefined ? '本次查询耗时未记录' : `本次查询 ${query.timing.elapsedMillis.toLocaleString()} 毫秒`}
      {query.timing?.completedAt && <> · <time dateTime={query.timing.completedAt}>{formatTime(query.timing.completedAt)}</time> 完成</>}</p>
    {stats.resultLimitTruncated && <p className="project-query-warning">达到本次 {query.condition.limit} 条的返回上限，还有匹配未列出。</p>}
    {symbolQuery && (stats.resultLimitReached || query.result?.resultLimitReached) && <p className="project-query-warning">返回上限已达到（{query.condition.limit} 条）；总命中数以原记录为准，当前未证明还有未列出的匹配。</p>}
    {query.result?.errorCode && <p className="project-query-warning">失败原因　{query.result.errorCode}{query.result.errorType && ` (${query.result.errorType})`}</p>}
    {symbolQuery && <SymbolDiagnostics result={query.result} />}
    <button type="button" className="text-button" onClick={onFeedback}>报告缺失参考</button>
    <details><summary>覆盖明细与查询编号</summary>
      <p>查询编号　<code>{query.id}</code></p>
      <p>查询条件　{query.condition.kind || '类型未记录'} · <code>{queryTitle(query)}</code></p>
      <p>创建时间　{formatTime(query.createdAt)} · 开始时间　{formatTime(query.timing?.startedAt)}</p>
      <p>返回上限 {query.condition.limit} 条 · 截断情况 {stats.resultLimitTruncated === true ? '已截断' : stats.resultLimitTruncated === false ? '未截断' : '未知'}</p>
      <QueryCapabilities capabilities={query.capabilities} />
      <ReasonCounts reasons={stats.reasonCounts} />
      <ul>{sourceOptions.filter(({ kind }) => selected.includes(kind)).map(({ kind, label }) =>
        <SourceCoverage key={kind} label={label} item={coverage?.sources?.[kind] ?? (selected.length === 1 && coverage?.capture ? coverage : undefined)} />)}</ul>
    </details>
  </div>;
}

export function QueryCapabilities({ capabilities, label = '本次入口能力' }: { capabilities?: ProjectQueryResponse['query']['capabilities']; label?: string }) {
  return <section aria-label={label} className="project-query-capabilities"><h3>{label}</h3>
    {capabilities?.items.length ? <dl>{capabilities.items.map(item => <div key={item.name}>
      <dt>{({ KEYWORD: '关键词', SYMBOL: '符号', SEMANTIC: '语义' } as Record<string, string>)[item.name] || item.name}</dt>
      <dd><strong>{({ AVAILABLE: '可用', NOT_CONFIGURED: '未配置', UNAVAILABLE: '不可用', ACTOR_UNSUPPORTED: '此入口不支持' } as Record<string, string>)[item.state] || item.state}</strong>
        <code>{item.state}</code>{item.reason && <span>{item.reason}</span>}</dd>
    </div>)}</dl> : <p>此查询未记录能力，不能据结果推断其他通道可用。</p>}
  </section>;
}

function SymbolDiagnostics({ result }: { result: ProjectQueryResponse['query']['result'] }) {
  return <section className="project-query-symbol-diagnostics" aria-label="符号分析诊断">
    <h3>TypeScript 符号分析</h3>
    <p>分析状态　{result?.queryStatus || '未记录'} · 空结果含义　{result?.emptyMeaning || '未记录'}</p>
    <p className="form-note">符号绑定不代表语义检索已配置；部分覆盖或未分析的空结果不能证明没有匹配。</p>
    {result?.kind === 'SYMBOL' && <details><summary>固定引擎、分析版本与覆盖</summary>
      <dl className="project-query-symbol-facts"><dt>分析视图</dt><dd><code>{result.analysisViewId || '未记录'}</code></dd>
        <dt>符号绑定级别</dt><dd>{result.semanticLevel || '未记录'}</dd></dl>
      <SymbolFacts title="固定引擎" value={result.engine} />
      <SymbolFacts title="原捕获覆盖" value={result.captureCoverage} /><SymbolFacts title="原分析覆盖" value={result.analyzerCoverage} />
      <SymbolFacts title="原合并覆盖" value={result.coverage} />
      <p>监管结果　{result.supervisor?.outcome || '未记录'} · 清理　{result.supervisor?.cleanup || '未记录'}</p>
      <SymbolFacts title="原监管回执" value={result.supervisor?.receipt} />
    </details>}
  </section>;
}

function SymbolFacts({ title, value }: { title: string; value?: Record<string, unknown> }) {
  return <section className="project-query-symbol-section"><h4>{title}</h4>{value ? <BoundedFacts value={value} /> : <p>未记录</p>}</section>;
}

function BoundedFacts({ value, depth = 0 }: { value: unknown; depth?: number }) {
  if (value === null || value === undefined) return <span>未记录</span>;
  if (typeof value !== 'object') return <span>{String(value)}</span>;
  if (depth >= 4) return <span>更深层事实未在此展开</span>;
  if (Array.isArray(value)) return <><ul>{value.slice(0, 20).map((item, index) => <li key={index}><BoundedFacts value={item} depth={depth + 1} /></li>)}</ul>
    {value.length > 20 && <p>本节显示前 20 / {value.length} 项。</p>}</>;
  const entries = Object.entries(value);
  return <><dl className="project-query-symbol-facts">{entries.slice(0, 30).map(([name, item]) => <div key={name}><dt>{name}</dt><dd><BoundedFacts value={item} depth={depth + 1} /></dd></div>)}</dl>
    {entries.length > 30 && <p>本节显示前 30 / {entries.length} 项。</p>}</>;
}

function QueryEmpty({ query }: { query: ProjectQueryResponse['query'] }) {
  let title: string, description: string;
  const stats = query.coverage?.query ?? query.coverage;
  if (query.condition.kind === 'TYPESCRIPT_SYMBOL_V1' && (query.result?.errorCode || query.result?.emptyMeaning === 'NOT_EVALUATED')) {
    title = '符号查询未提供可用结果'; description = '请核对分析状态、运行时配置和原失败原因；本次没有完成可用的符号分析。';
  } else if (query.condition.kind === 'TYPESCRIPT_SYMBOL_V1' && resultAvailable(query.status)
      && query.result?.emptyMeaning !== 'NO_MATCH_IN_COMPLETE_DECLARED_SCOPE') {
    title = '本页没有候选'; description = '本次符号分析没有证明完整范围内无匹配，请结合原分析状态与覆盖判断。';
  } else if (query.status === 'COMPLETED' && stats?.candidateCount === 0 && stats.scanComplete && stats.sourceSetComplete) {
    title = '在所选来源中未找到匹配'; description = query.condition.kind === 'TYPESCRIPT_SYMBOL_V1' ? '可以更换符号名称，并核对本次分析版本。' : '可以更换关键词或调整检索来源。';
  } else if (query.status === 'COMPLETED' || query.status === 'PARTIAL') {
    title = '本页没有候选'; description = '请结合本次扫描范围和覆盖明细判断。';
  } else if (['QUEUED', 'CAPTURING', 'RUNNING', 'CANCEL_REQUESTED'].includes(query.status)) {
    title = '查询尚未结束'; description = '刷新此查询可以查看最新状态。';
  } else {
    title = '查询未提供可用结果'; description = '可查看查询状态和覆盖原因，或重新检索。';
  }
  return <Empty icon={<Search size={25} />} title={title} description={description} />;
}

export function Candidate({ candidate, picked, full, available, onToggle, onFeedback, readOnly = false, onFollowup }: {
  candidate: RetrievalCandidate; picked: boolean; full: boolean; available: boolean; onToggle: () => void; onFeedback: () => void;
  readOnly?: boolean; onFollowup?: (operation: 'definition' | 'references') => void;
}) {
  const { location, freshness } = candidate, source = candidate.attribution.sourceKind;
  const symbol = Boolean(candidate.attribution.queryKind?.startsWith('TYPESCRIPT_'));
  const option = sourceOptions.find(({ kind }) => kind === source)!;
  const file = source === 'PROJECT_FILES', memory = source === 'PROJECT_MEMORY';
  const captured = file && freshness === 'CAPTURED_OBSERVATION', current = !file && freshness === 'CURRENT';
  const hasExcerpt = captured || current;
  const title = symbol ? candidate.attribution.symbolName || location.relativePath : file ? location.relativePath : memory ? (current && location.source) || location.memoryId : (current && location.sessionTitle) || location.sessionId;
  const positions = [
    memory && current && location.sourceTruncated && '来源节选',
    memory && current && location.kind && kindLabel(location.kind),
    memory && location.memoryVersion !== undefined && `记忆版本 ${location.memoryVersion}`,
    !file && !memory && location.sequence !== undefined && `消息 #${location.sequence}`,
    !file && !memory && current && location.sessionVersion !== undefined && `会话版本 ${location.sessionVersion}`,
    hasExcerpt && location.line !== undefined && `第 ${location.line} 行`,
    symbol && location.range && `第 ${location.range.start.character + 1} 列`,
  ].filter(Boolean);
  return <article data-source-kind={source} data-freshness={freshness}>
    <header>{!readOnly && <input type="checkbox" className="retrieval-pick" aria-label={`选择第 ${candidate.ordinal} 条作为任务资料`} checked={picked} disabled={!available || !hasExcerpt || (full && !picked)} onChange={onToggle} />}<option.icon size={17} /><strong>{title || option.label}</strong><span className={hasExcerpt ? '' : 'project-query-warning'}>
      {captured ? '捕获时的文件' : current ? '读取时版本一致' : freshness === 'STALE' ? '来源已变化' : '来源状态未知'}
    </span></header>
    <p>{[option.label, ...positions].join(' · ')}</p>
    {symbol && <p className="project-query-symbol-location"><strong>{location.relativePath}</strong> · {candidate.attribution.symbolKind || '符号类型未记录'} · {candidate.attribution.semanticLevel || '绑定级别未记录'}</p>}
    {location.entryRole && <p>{location.entryRole === 'DEFINITION' ? '定义' : '引用'} · {location.hitId}</p>}
    {hasExcerpt ? <><pre>{candidate.excerpt}</pre>{location.linePreviewTruncated && <small>此行摘录已截短。</small>}</>
      : <p className="project-query-warning">摘录已隐藏。重新检索可查看现有来源。</p>}
    <details><summary>来源记录</summary><dl>
      {symbol && <><dt>原符号编号</dt><dd><code>{location.symbolId || '未记录'}</code></dd>
        <dt>分组编号</dt><dd><code>{location.groupId || '未记录'}</code></dd><dt>来源编号</dt><dd><code>{location.sourceId || '未记录'}</code></dd>
        <dt>原分析视图</dt><dd><code>{candidate.attribution.analysisViewId || '未记录'}</code></dd>
        {location.range && <><dt>原零基 UTF-16 范围</dt><dd>{location.range.start.line}:{location.range.start.character}–{location.range.end.line}:{location.range.end.character}</dd></>}
        {location.start !== undefined && <><dt>原引擎位置 / 长度</dt><dd>{location.start} / {location.length ?? '未记录'}</dd></>}
        {location.startCharacter !== undefined && <><dt>UTF-16 绝对偏移</dt><dd>{location.startCharacter}–{location.endCharacter ?? '未记录'}</dd></>}
        {location.startByte !== undefined && <><dt>UTF-8 字节偏移</dt><dd>{location.startByte}–{location.endByte ?? '未记录'}</dd></>}
      </>}
      {memory && <><dt>记忆编号</dt><dd>{location.memoryId}</dd></>}
      {!memory && !file && <><dt>会话编号</dt><dd>{location.sessionId}</dd><dt>消息编号</dt><dd>{location.messageId}</dd>
        {current && location.taskId && <><dt>任务编号</dt><dd>{location.taskId}</dd></>}</>}
      {hasExcerpt && <><dt>内容摘要</dt><dd>{candidate.contentDigest}</dd>
        {candidate.observedAt && <><dt>捕获时间</dt><dd><time dateTime={candidate.observedAt}>{formatTime(candidate.observedAt)}</time></dd></>}</>}
    </dl></details>
    <button type="button" className="text-button" disabled={!hasExcerpt} onClick={onFeedback}>标记无关资料</button>
    {onFollowup && <><button type="button" className="text-button" onClick={() => onFollowup('definition')}>查定义</button>
      <button type="button" className="text-button" onClick={() => onFollowup('references')}>查引用</button></>}
  </article>;
}
