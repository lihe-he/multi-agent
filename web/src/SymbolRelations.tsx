import { useEffect, useRef, useState } from 'react';
import { api, ApiError, currentConnection } from './api';
import type { ProjectQueryResponse, RetrievalCandidate } from './types';
import { Candidate, Pagination, QueryDiagnostics, queryTitle } from './ProjectQuery';
import { RetrievalFeedback } from './RetrievalFeedback';

export type RelationAnchor = {
  parent: ProjectQueryResponse['query']; candidate: RetrievalCandidate; operation: 'definition' | 'references'; includeDeclaration: boolean;
};
type Frame = { key: string; label: string; anchor: RelationAnchor };
const pending = (status: string) => ['QUEUED', 'CAPTURING', 'RUNNING', 'CANCEL_REQUESTED'].includes(status);
const published = (status: string) => ['COMPLETED', 'PARTIAL'].includes(status);
const frameFor = (anchor: RelationAnchor): Frame => ({ key: crypto.randomUUID(),
  label: `${anchor.operation === 'definition' ? '定义' : '引用'} · ${anchor.candidate.location.relativePath}:${anchor.candidate.location.line}`, anchor });

export function SymbolRelations({ projectId, root, initial, onRoot }: {
  projectId: string; root: ProjectQueryResponse; initial: RelationAnchor; onRoot: () => void;
}) {
  const [frame, setFrame] = useState(() => frameFor(initial));
  const [history, setHistory] = useState<Frame[]>([]), [cursors, setCursors] = useState([0]);
  const [response, setResponse] = useState<ProjectQueryResponse | null>(null), [error, setError] = useState('');
  const [refresh, setRefresh] = useState(0), [reading, setReading] = useState(false), [cancelling, setCancelling] = useState(false);
  const [feedback, setFeedback] = useState<{ candidateId?: string; label: string } | null>(null);
  const known = useRef(new Map<string, string>()), revisions = useRef(new Map<string, number>());
  const active = useRef<AbortController | null>(null), connection = currentConnection();
  const expectedView = root.query.result?.analysisViewId, expectedCapture = root.query.result?.captureSnapshotId;
  useEffect(() => {
    const controller = new AbortController(); active.current?.abort(); active.current = controller;
    let timer: ReturnType<typeof setTimeout> | undefined;
    setReading(true); setResponse(null); setError(''); setFeedback(null); setCancelling(false);
    const current = () => active.current === controller && !controller.signal.aborted && connection === currentConnection();
    const base = `/projects/${encodeURIComponent(projectId)}/queries`;
    function validate(next: ProjectQueryResponse, id?: string) {
      const condition = next?.query?.condition, result = next?.query?.result, expectedKind = frame.anchor.operation === 'definition' ? 'TYPESCRIPT_DEFINITION_V1' : 'TYPESCRIPT_REFERENCES_V1';
      if (!next || next.query.projectId !== projectId || next.query.id !== next.page.queryId || id && next.query.id !== id
          || condition.kind !== expectedKind || condition.parentQueryId !== frame.anchor.parent.id || condition.rootQueryId !== root.query.id
          || condition.candidateId !== frame.anchor.candidate.id || condition.limit !== 100
          || condition.sourceKinds.length !== 1 || condition.sourceKinds[0] !== 'PROJECT_FILES'
          || frame.anchor.operation === 'references' && condition.includeDeclaration !== frame.anchor.includeDeclaration
          || !Array.isArray(next.page.candidates) || next.page.candidates.length > 100
          || !Number.isSafeInteger(next.query.revision) || (next.query.revision ?? -1) < (revisions.current.get(next.query.id) ?? -1)) throw new Error('续查响应与当前原记录不一致。');
      if (published(next.query.status)) {
        if (!expectedView || !expectedCapture || result?.analysisViewId !== expectedView || result.captureSnapshotId !== expectedCapture
            || result.rootQueryId !== root.query.id || result.parentQueryId !== frame.anchor.parent.id || !Array.isArray(result.groups)
            || !Array.isArray(result.libraryLocations) || result.engineResultCount !== (result.projectHitCount ?? -1) + (result.libraryLocationCount ?? -1)
            || result.projectHitCount !== result.projectedCandidateCount || result.groupCount !== result.groups.length
            || result.libraryLocationCount !== result.libraryLocations.length) throw new Error('续查视图或分组计数无法核对。');
        for (const row of next.page.candidates) {
          const group = result.groups.find(item => item.groupId === row.location.groupId);
          if (row.attribution.projectId !== projectId || row.attribution.sourceKind !== 'PROJECT_FILES' || row.attribution.queryKind !== expectedKind
              || row.attribution.analysisViewId !== expectedView || !row.location.hitId || row.location.namespace !== 'PROJECT' || !group
              || row.location.symbolId !== group.symbolId || !['DEFINITION', 'REFERENCE'].includes(row.location.entryRole || '')) throw new Error('续查项目命中身份不一致。');
        }
      }
      revisions.current.set(next.query.id, next.query.revision!);
    }
    async function read() {
      try {
        let id = known.current.get(frame.key), next: ProjectQueryResponse;
        if (!id) {
          next = await api(`${base}/${encodeURIComponent(frame.anchor.parent.id)}/followups/async`, { method: 'POST', signal: controller.signal,
            body: JSON.stringify({ requestId: frame.key, operation: frame.anchor.operation, candidateId: frame.anchor.candidate.id, limit: 100,
              ...(frame.anchor.operation === 'references' ? { includeDeclaration: frame.anchor.includeDeclaration } : {}) }) });
          if (!current()) return;
          validate(next); id = next.query.id; known.current.set(frame.key, id);
        } else {
          const cursor = cursors.at(-1) ?? 0;
          next = await api(`${base}/${encodeURIComponent(id)}${cursor ? `/candidates?afterOrdinal=${cursor}&limit=100` : ''}`, { signal: controller.signal });
          if (!current()) return;
          validate(next, id);
        }
        if (!current()) return;
        setResponse(next); setReading(false);
        if (pending(next.query.status)) timer = setTimeout(() => void read(), 1000);
      } catch (cause) {
        if (!current()) return;
        setResponse(null); setReading(false); setFeedback(null);
        setError(cause instanceof Error ? cause.message : '无法读取原续查。');
      }
    }
    void read();
    return () => { controller.abort(); clearTimeout(timer); if (active.current === controller) active.current = null; };
  }, [projectId, frame, cursors, refresh, connection, expectedView, expectedCapture, root.query.id]);

  function navigate(anchor: RelationAnchor) {
    active.current?.abort(); setResponse(null); setFeedback(null); setError(''); setCursors([0]);
    setHistory(previous => [...previous, frame].slice(-12)); setFrame(frameFor(anchor));
  }
  async function cancel() {
    if (!response || cancelling || response.query.revision === undefined) return;
    const original = response, controller = active.current; setCancelling(true);
    try {
      await api(`/projects/${encodeURIComponent(projectId)}/queries/${encodeURIComponent(original.query.id)}/cancel?expectedRevision=${original.query.revision}`,
        { method: 'POST', body: '{}', signal: controller?.signal });
    } catch (cause) {
      if (controller !== active.current || controller?.signal.aborted) return;
      if (!(cause instanceof ApiError && cause.status === 409)) setError(cause instanceof Error ? cause.message : '取消请求失败。');
    } finally {
      if (controller === active.current && !controller?.signal.aborted) { setCancelling(false); setRefresh(value => value + 1); }
    }
  }
  const selected = response?.query.result;
  return <section aria-label="同视图定义与引用" className="symbol-relations">
    <nav aria-label="查询路径"><button className="text-button" onClick={onRoot}>名称 {queryTitle(root.query)}</button>
      {history.map(item => <button key={item.key} className="text-button" onClick={() => {
        active.current?.abort(); setResponse(null); setFeedback(null); setCursors([0]); setFrame(item);
        setHistory(previous => previous.slice(0, previous.findIndex(entry => entry.key === item.key)));
      }}>{item.label}</button>)}<strong>{frame.label}</strong></nav>
    <p>沿用原捕获视图；后来编辑的实时文件不补入本次分析。定义与引用结果本轮只读，不能作为任务资料。</p>
    <p>原捕获时间　{root.query.createdAt || '未记录'} · <code>{expectedView}</code></p>
    <p>直接父查询　<code>{frame.anchor.parent.id}</code> · 根查询　<code>{root.query.id}</code></p>
    {history.length === 12 && <p>查询路径最多显示最近十二步；完整根与直接父编号见当前记录。</p>}
    {frame.anchor.operation === 'references' && <label><input type="checkbox" aria-label="包含声明" checked={frame.anchor.includeDeclaration}
      onChange={event => navigate({ ...frame.anchor, includeDeclaration: event.target.checked })} />包含声明（切换后创建独立查询）</label>}
    {reading && <p role="status">正在读取同视图续查…</p>}
    {error && <div role="alert"><p>{error}</p><p>原编号　{known.current.get(frame.key) || frame.key}</p>
      <button className="button secondary small" onClick={() => setRefresh(value => value + 1)}>按原编号恢复读取</button></div>}
    {response && !error && <>
      <QueryDiagnostics response={response} onRefresh={() => setRefresh(value => value + 1)} onFeedback={() => setFeedback({ label: queryTitle(response.query) })} />
      {pending(response.query.status) && <button className="button secondary small" disabled={cancelling || response.query.status === 'CANCEL_REQUESTED'} onClick={() => void cancel()}>取消此查询</button>}
      {response.query.status === 'UNKNOWN' && <p>停止情况未知，请核对宿主进程记录。</p>}
      {published(response.query.status) && <>
        <p>捕获快照　<code>{selected?.captureSnapshotId}</code> · 发布快照　<code>{selected?.publicationSnapshotId}</code></p>
        <p>本次引擎条目 {selected?.engineResultCount} · 项目命中 {selected?.projectHitCount} · 标准库条目 {selected?.libraryLocationCount} · 分组 {selected?.groupCount} · 本页 {response.page.candidates.length}</p>
        <details><summary>完整分组与标准库定位（只读）</summary>
          {selected?.groups?.map(group => <section key={group.groupId} aria-label={`分组 ${group.definition.name}`}>
            <h4>{group.definition.name} · {group.definition.location.namespace} · {group.definition.location.path}:{group.definition.location.range.start.line + 1}</h4>
            <p>组头只描述定义，不另计为项目候选。<code>{group.groupId}</code></p><pre>{JSON.stringify(group, null, 2)}</pre>
          </section>)}
          {selected?.libraryLocations?.length ? <section aria-label="标准库只读定位"><h4>固定标准库（只读）</h4><pre>{JSON.stringify(selected.libraryLocations, null, 2)}</pre></section> : null}
        </details>
        <Pagination result={{ response, cursors }} label="关系候选分页" onPage={setCursors} />
        <div className="project-query-results">{response.page.candidates.map(candidate => <Candidate key={`${response.query.id}:${candidate.id}`} candidate={candidate}
          picked={false} full={false} available readOnly onToggle={() => {}} onFeedback={() => setFeedback({ candidateId: candidate.id, label: `${candidate.location.relativePath}:${candidate.location.line}` })}
          onFollowup={selected?.navigation?.available ? operation => navigate({ parent: response.query, candidate, operation, includeDeclaration: true }) : undefined} />)}</div>
        {!response.page.candidates.length && <p>没有可分页的项目命中。请核对分组、标准库定位与原覆盖；本页为空不能证明没有定义或引用。</p>}
      </>}
    </>}
    {feedback && response && !error && <RetrievalFeedback key={`${response.query.id}:${feedback.candidateId || ''}`} endpoint={`/projects/${encodeURIComponent(projectId)}/retrieval-feedback`}
      projectId={projectId} target={{ queryId: response.query.id, ...(feedback.candidateId ? { candidateId: feedback.candidateId } : {}) }} label={feedback.label}
      initialKind={feedback.candidateId ? 'IRRELEVANT' : 'MISSING_REFERENCE'} onClose={() => setFeedback(null)}
      onUnavailable={message => { active.current?.abort(); setResponse(null); setFeedback(null); setError(message); }} />}
  </section>;
}
