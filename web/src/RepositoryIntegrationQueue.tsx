import { useEffect, useMemo, useRef, useState } from 'react';
import { AlertTriangle, Check, Eye, FileCode2, RefreshCw, SkipForward } from 'lucide-react';
import { api, post } from './api';
import { Badge, Empty, SectionHeading, shortHash } from './ui';

type JsonObject = Record<string, unknown>;

type ChangedPath = {
  path: string;
  beforeExists?: boolean;
  afterExists?: boolean;
};

type QueueCandidate = {
  id: string;
  sequence: number;
  taskId: string;
  state: string;
  reason: string;
  changedPaths: ChangedPath[];
  targetSnapshot: JsonObject;
  sourcePath: string;
};

type QueueConflict = { path: string; reason: string };

type QueuePreview = {
  candidate: QueueCandidate;
  state: string;
  conflicts: QueueConflict[];
  currentTarget: JsonObject;
  canAdopt: boolean;
  reviewRequired: boolean;
  codeBlockAdoption?: string;
};

type RepositoryIntegrationQueueProps = {
  taskId: string;
  bindingId: string;
  onNotice: (message: string, error?: boolean) => void;
};

const stateLabels: Record<string, string> = {
  PENDING: '待采纳', READY: '可采纳', ADOPTED: '已采纳', SKIPPED: '已跳过', STALE: '已过期',
  BLOCKED: '已阻塞', UNKNOWN: '状态未知',
};

const reasonLabels: Record<string, string> = {
  SOURCE_BASELINE_UNAVAILABLE: '缺少可核对的源基线。',
  TARGET_CHANGED_BEFORE_REGISTRATION: '登记前目标仓库已经变化。',
  REQUIRED_CHECKPOINT_MISSING: '缺少任务开始或结束检查点。',
  REQUIRED_CHECKPOINT_INCOMPLETE: '任务检查点不完整，不能安全组合。',
  NO_CHANGES: '任务没有可采纳的文件变化。',
};

function object(value: unknown): JsonObject {
  return value && typeof value === 'object' && !Array.isArray(value) ? value as JsonObject : {};
}

function text(value: unknown) {
  return typeof value === 'string' ? value : '';
}

function number(value: unknown, fallback: number) {
  return typeof value === 'number' && Number.isSafeInteger(value) ? value : fallback;
}

function pathValue(value: unknown): ChangedPath | null {
  if (typeof value === 'string' && value.trim()) return { path: value };
  const item = object(value), path = text(item.path).trim();
  return path ? { path, beforeExists: typeof item.beforeExists === 'boolean' ? item.beforeExists : undefined, afterExists: typeof item.afterExists === 'boolean' ? item.afterExists : undefined } : null;
}

function changedPaths(value: unknown) {
  if (!Array.isArray(value)) return [];
  return value.map(pathValue).filter((item): item is ChangedPath => !!item);
}

function conflicts(value: unknown) {
  if (!Array.isArray(value)) return [];
  return value.map(item => {
    const entry = object(item);
    return { path: text(entry.path) || '<repository>', reason: text(entry.reason) || '目标现场与候选不一致。' };
  });
}

function candidateValue(value: unknown, index: number): QueueCandidate | null {
  const item = object(value), id = text(item.id);
  if (!id) return null;
  return {
    id,
    sequence: number(item.sequence, index + 1),
    taskId: text(item.taskId),
    state: text(item.state) || 'UNKNOWN',
    reason: text(item.reason),
    changedPaths: changedPaths(item.changedPaths),
    targetSnapshot: object(item.targetSnapshot),
    sourcePath: text(item.sourcePath),
  };
}

function candidateList(value: unknown) {
  if (Array.isArray(value)) return value;
  const root = object(value);
  for (const key of ['candidates', 'items', 'queue']) if (Array.isArray(root[key])) return root[key];
  return [];
}

function sourceVersion(value: unknown) {
  const root = object(value);
  const source = object(root.source);
  return text(source.version) || text(root.version) || text(root.targetVersion);
}

function targetVersion(candidate: QueueCandidate) {
  return sourceVersion(candidate.targetSnapshot);
}

function statusLabel(state: string) {
  return stateLabels[state] || state;
}

function reasonLabel(reason: string) {
  return reasonLabels[reason] || reason;
}

export function RepositoryIntegrationQueue({ taskId, bindingId, onNotice }: RepositoryIntegrationQueueProps) {
  const [candidates, setCandidates] = useState<QueueCandidate[]>([]);
  const [selectedId, setSelectedId] = useState('');
  const [preview, setPreview] = useState<QueuePreview | null>(null);
  const [selectedPaths, setSelectedPaths] = useState<string[]>([]);
  const [reviewConfirmed, setReviewConfirmed] = useState(false);
  const [skipConfirmed, setSkipConfirmed] = useState(false);
  const [skipNote, setSkipNote] = useState('');
  const [loading, setLoading] = useState<'loading' | 'preview' | 'adopt' | 'skip' | ''>('');
  const [error, setError] = useState('');
  const epoch = useRef(0);
  const requestController = useRef<AbortController | null>(null);

  const selected = useMemo(() => candidates.find(candidate => candidate.id === selectedId), [candidates, selectedId]);
  const previewPaths = preview?.candidate.changedPaths || selected?.changedPaths || [];
  const expectedVersion = preview ? targetVersion(preview.candidate) : selected ? targetVersion(selected) : '';
  const currentVersion = preview ? sourceVersion(preview.currentTarget) : expectedVersion;
  const targetChanged = !!expectedVersion && !!currentVersion && expectedVersion !== currentVersion;
  const hasConflicts = !!preview?.conflicts.length || targetChanged;
  const canAdopt = !!preview && preview.canAdopt && !hasConflicts && selectedPaths.length > 0 && reviewConfirmed && !loading;
  const canSkip = !!preview && ['PENDING', 'READY', 'STALE', 'BLOCKED'].includes(preview.candidate.state);

  function abortRequest() {
    requestController.current?.abort();
    requestController.current = null;
  }

  async function request<T>(path: string, options: RequestInit = {}) {
    abortRequest();
    const controller = new AbortController();
    requestController.current = controller;
    return api<T>(path, { ...options, signal: AbortSignal.any([controller.signal, AbortSignal.timeout(30_000)]) });
  }

  async function loadQueue(current = epoch.current) {
    if (!bindingId) { setCandidates([]); setSelectedId(''); setPreview(null); return; }
    setLoading('loading'); setError('');
    try {
      const raw = await request<unknown>(`/repository-integration-queue?bindingId=${encodeURIComponent(bindingId)}`);
      if (current !== epoch.current) return;
      const values = candidateList(raw).map((item, index) => candidateValue(item, index)).filter((item): item is QueueCandidate => !!item);
      setCandidates(values);
      setSelectedId(old => values.some(item => item.id === old) ? old : '');
      setPreview(old => old && values.some(item => item.id === old.candidate.id) ? old : null);
    } catch (failure) {
      if (current === epoch.current && (failure as Error).name !== 'AbortError') setError((failure as Error).message);
    } finally {
      if (current === epoch.current) setLoading('');
    }
  }

  useEffect(() => {
    const current = ++epoch.current;
    abortRequest();
    setCandidates([]); setSelectedId(''); setPreview(null); setSelectedPaths([]); setError('');
    void loadQueue(current);
    return () => { ++epoch.current; abortRequest(); };
  }, [bindingId]);

  async function inspect(candidate: QueueCandidate) {
    const current = ++epoch.current;
    abortRequest();
    setSelectedId(candidate.id); setPreview(null); setSelectedPaths([]); setReviewConfirmed(false); setSkipConfirmed(false); setSkipNote(''); setError(''); setLoading('preview');
    try {
      const raw = await request<unknown>(`/repository-integration-queue/${encodeURIComponent(candidate.id)}/preview`);
      if (current !== epoch.current) return;
      const value = object(raw), returned = candidateValue(value.candidate, candidate.sequence);
      if (!returned || returned.id !== candidate.id) throw new Error('整合候选预览与队列项不一致，请刷新后重试。');
      const next: QueuePreview = {
        candidate: returned,
        state: text(value.state) || returned.state,
        conflicts: conflicts(value.conflicts),
        currentTarget: object(value.currentTarget),
        canAdopt: value.canAdopt === true,
        reviewRequired: value.reviewRequired !== false,
        codeBlockAdoption: text(value.codeBlockAdoption),
      };
      setPreview(next);
      setSelectedPaths(next.candidate.changedPaths.map(item => item.path));
    } catch (failure) {
      if (current === epoch.current && (failure as Error).name !== 'AbortError') setError((failure as Error).message);
    } finally {
      if (current === epoch.current) setLoading('');
    }
  }

  async function adopt() {
    if (!preview || !canAdopt || !expectedVersion) return;
    const current = epoch.current, paths = [...selectedPaths];
    setLoading('adopt'); setError('');
    try {
      await post(`/repository-integration-queue/${encodeURIComponent(preview.candidate.id)}/adopt`, { expectedTargetVersion: expectedVersion, paths, confirmReview: true });
      if (current !== epoch.current) return;
      onNotice('候选已采纳到原项目，请重新运行验证和独立审查。');
      setPreview(null); setSelectedId(''); setSelectedPaths([]); setReviewConfirmed(false);
      await loadQueue(current);
    } catch (failure) {
      if (current === epoch.current) { setError((failure as Error).message); onNotice((failure as Error).message, true); }
    } finally {
      if (current === epoch.current) setLoading('');
    }
  }

  async function skip() {
    if (!preview || !skipConfirmed || !skipNote.trim() || loading) return;
    const current = epoch.current;
    setLoading('skip'); setError('');
    try {
      await post(`/repository-integration-queue/${encodeURIComponent(preview.candidate.id)}/skip`, { note: skipNote.trim() });
      if (current !== epoch.current) return;
      onNotice('已跳过该整合候选。');
      setPreview(null); setSelectedId(''); setSelectedPaths([]); setSkipConfirmed(false); setSkipNote('');
      await loadQueue(current);
    } catch (failure) {
      if (current === epoch.current) { setError((failure as Error).message); onNotice((failure as Error).message, true); }
    } finally {
      if (current === epoch.current) setLoading('');
    }
  }

  return <section className="card" aria-label="仓库整合队列" aria-busy={!!loading}>
    <SectionHeading title="仓库整合队列" subtitle={bindingId ? `绑定 ${shortHash(bindingId)} · 每项采纳前都会重新核对目标版本` : '尚未选择仓库绑定'}
      action={<button className="button secondary small" disabled={!!loading || !bindingId} onClick={() => void loadQueue()}><RefreshCw size={14} className={loading === 'loading' ? 'spin' : ''} />刷新队列</button>} />
    {error && <div className="form-error" role="alert">{error}</div>}
    {!bindingId ? <Empty icon={<FileCode2 size={27} />} title="尚未绑定仓库" description="选择有效的仓库绑定后，才能读取整合候选。" /> : loading === 'loading' && !candidates.length ? <div className="loading-content" role="status">正在读取整合队列…</div> : !candidates.length ? <Empty icon={<Check size={27} />} title="整合队列为空" description="已验收任务的可采纳成果会在这里等待核对。" /> : <div style={{ display: 'grid', gridTemplateColumns: 'minmax(240px, .8fr) minmax(0, 1.2fr)', gap: 20, padding: '0 22px 22px' }}>
      <section className="card" aria-label="整合候选列表" style={{ padding: 8, minWidth: 0 }}>
        {candidates.map(candidate => <button key={candidate.id} type="button" className={`checkpoint-choice${selectedId === candidate.id ? ' selected' : ''}`} aria-pressed={selectedId === candidate.id} disabled={!!loading} onClick={() => void inspect(candidate)}>
          <span className="checkpoint-choice-title"><FileCode2 size={16} /><b>#{candidate.sequence} · {candidate.taskId === taskId ? '当前任务候选' : '任务候选'}</b><Badge state={candidate.state}>{statusLabel(candidate.state)}</Badge></span>
          <span className="checkpoint-choice-details"><code>{candidate.id}</code><span>{candidate.changedPaths.length} 个变化文件</span></span>
          {candidate.reason && <span className="checkpoint-choice-details">{reasonLabel(candidate.reason)}</span>}
        </button>)}
      </section>
      <section className="card" aria-label="整合候选预览" style={{ padding: 22, minWidth: 0 }}>
        {!preview ? <Empty icon={<Eye size={27} />} title="选择候选查看预览" description="预览会列出变化文件、阻塞原因、冲突和目标版本变化。" /> : <>
          <div className="section-heading" style={{ padding: 0 }}><div><h3>候选 #{preview.candidate.sequence}</h3><p>{statusLabel(preview.state)} · 任务 <code>{preview.candidate.taskId || '未提供'}</code></p></div><Badge state={preview.state}>{statusLabel(preview.state)}</Badge></div>
          <p className="muted-text" style={{ marginTop: 12 }}>目标版本：记录 <code>{shortHash(expectedVersion)}</code> · 当前 <code>{shortHash(currentVersion)}</code></p>
          {preview.candidate.reason && <div className="info-banner" style={{ margin: '18px 0 0' }}><AlertTriangle size={17} /><span>{reasonLabel(preview.candidate.reason)}</span></div>}
          <h4 style={{ margin: '22px 0 12px', fontSize: 13 }}>变化文件 · {previewPaths.length}</h4>
          {previewPaths.length ? <div style={{ display: 'grid', gap: 7 }}>{previewPaths.map(item => <label key={item.path} className="checkbox-card" style={{ alignItems: 'center' }}><input type="checkbox" checked={selectedPaths.includes(item.path)} disabled={!!loading || hasConflicts} onChange={event => setSelectedPaths(old => event.target.checked ? [...old, item.path] : old.filter(path => path !== item.path))} /><code>{item.path}</code></label>)}</div> : <p className="muted-text">没有可采纳的文件变化。</p>}
          {preview.codeBlockAdoption === 'UNSUPPORTED' && <p className="muted-text" style={{ marginTop: 14 }}>当前版本支持按文件采纳，代码块级采纳暂不可用。</p>}
          {!!preview.conflicts.length && <div className="checkpoint-conflicts" role="alert"><h4>当前冲突 · {preview.conflicts.length}</h4>{preview.conflicts.map((item, index) => <p key={`${item.path}-${index}`}><code>{item.path}</code><span>{item.reason}</span></p>)}</div>}
          {targetChanged && <div className="form-error" role="alert" style={{ marginTop: 16 }}>目标版本已变化：候选记录为 <code>{shortHash(expectedVersion)}</code>，当前为 <code>{shortHash(currentVersion)}</code>。请刷新并重新预览。</div>}
          <label className="checkbox-card" style={{ marginTop: 18 }}><input type="checkbox" checked={reviewConfirmed} disabled={!!loading || hasConflicts} onChange={event => setReviewConfirmed(event.target.checked)} /><span><b>我已查看变化文件和冲突，并确认采纳</b><small>采纳后必须重新运行验证和独立审查。</small></span></label>
          <div style={{ display: 'flex', flexWrap: 'wrap', gap: 9, marginTop: 18 }}><button className="button primary small" disabled={!canAdopt} onClick={() => void adopt()}><Check size={15} />{loading === 'adopt' ? '正在采纳…' : '采纳选中文件'}</button></div>
          {canSkip && <div style={{ borderTop: '1px solid var(--border)', marginTop: 22, paddingTop: 18 }}><h4 style={{ margin: 0, fontSize: 13 }}>跳过候选</h4><p className="muted-text">跳过会留下原因，后续不会自动写入原项目。</p><textarea aria-label="跳过原因" maxLength={2000} value={skipNote} disabled={!!loading} onChange={event => setSkipNote(event.target.value)} placeholder="说明为什么暂不采纳此候选" style={{ marginTop: 10, width: '100%', minHeight: 70 }} /><label className="checkbox-card" style={{ marginTop: 10 }}><input type="checkbox" checked={skipConfirmed} disabled={!!loading} onChange={event => setSkipConfirmed(event.target.checked)} /><span><b>确认跳过此候选</b><small>请确认已记录足够的跳过原因。</small></span></label><button className="button secondary small" disabled={!!loading || !skipConfirmed || !skipNote.trim()} onClick={() => void skip()} style={{ marginTop: 12 }}><SkipForward size={15} />{loading === 'skip' ? '正在跳过…' : '确认跳过'}</button></div>}
        </>}
      </section>
    </div>}
  </section>;
}
