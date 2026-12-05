import { useEffect, useState } from 'react';
import { api, currentConnection } from './api';
import type { CandidatePage } from './agent-definition-candidates';
import { requireCandidatePage } from './agent-definition-candidates';
import { pendingDefinitionCandidates } from './DefinitionCandidateCreation';
import { formatTime } from './ui';
import './agent-definition-candidates.css';

export function AgentDefinitionCandidateList({ revision, onOpen }: { revision: number; onOpen: (id: string) => void }) {
  const [page, setPage] = useState<CandidatePage | null>(null), [before, setBefore] = useState(0), [refresh, setRefresh] = useState(0);
  const [busy, setBusy] = useState(false), [error, setError] = useState('');
  const connection = currentConnection();
  useEffect(() => {
    const controller = new AbortController(); setBusy(true); setError(''); setPage(null);
    api<unknown>(`/agent-definition-candidates?before=${before}&limit=15`, { signal: controller.signal }).then(value => {
      if (!controller.signal.aborted && connection === currentConnection()) setPage(requireCandidatePage(value, before));
    }).catch(failure => { if (!controller.signal.aborted && connection === currentConnection()) setError((failure as Error).message); })
      .finally(() => { if (!controller.signal.aborted && connection === currentConnection()) setBusy(false); });
    return () => controller.abort();
  }, [before, refresh, revision, connection]);
  return <section className="card definition-candidate-list" aria-label="待发布职责候选">
    <div className="workflow-actions"><h3>职责候选与试运行</h3><button className="button secondary small" disabled={busy} onClick={() => { setBefore(0); setRefresh(value => value + 1); }}>刷新候选</button></div>
    <p>保存候选不会更新正式职责。试运行和发布分别确认；重载后可以重新打开原候选和执行记录。</p>
    {pendingDefinitionCandidates().map(item => <div className="definition-candidate-row" key={item.id}><div><strong>待核对创建回执</strong><code>{item.id}</code></div><button className="text-button" onClick={() => onOpen(item.id)}>读取原候选</button></div>)}
    {busy && <p role="status">正在读取候选…</p>}
    {error && <p role="alert" className="form-error">{error}</p>}
    {page?.candidates.map(candidate => <div className="definition-candidate-row" key={candidate.id}><div><strong>{candidate.definition.name}</strong><span>{candidate.state === 'PUBLISHED' ? '已发布' : '待试运行或发布'} · 基准 {candidate.expectedBaseVersion ? `v${candidate.expectedBaseVersion}` : '新建'} · {formatTime(candidate.createdAt)}</span><code>{candidate.id}</code></div><button className="button secondary small" onClick={() => onOpen(candidate.id)}>查看候选与试运行</button></div>)}
    {page && !page.candidates.length && !busy && <p>当前没有职责候选。</p>}
    <div className="workflow-actions">{before > 0 && <button className="text-button" disabled={busy} onClick={() => setBefore(0)}>返回最新候选</button>}{page?.hasMore && <button className="text-button" disabled={busy} onClick={() => setBefore(page.next)}>读取更早候选</button>}</div>
  </section>;
}
