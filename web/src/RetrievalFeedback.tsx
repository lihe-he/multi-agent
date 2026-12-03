import { useEffect, useRef, useState } from 'react';
import { api, ApiError, currentConnection } from './api';
import type { RetrievalFeedbackKind, RetrievalFeedbackRecord, RetrievalFeedbackTarget } from './types';
import { Field, formatTime, Modal, SaveButton } from './ui';
import './retrieval-feedback.css';

interface FeedbackPage { feedback: RetrievalFeedbackRecord[]; cursor: number; hasMore: boolean }
interface Edit { kind: RetrievalFeedbackKind; comment: string; supersedesId?: string; target?: RetrievalFeedbackTarget }
const labels: Record<RetrievalFeedbackKind, string> = { IRRELEVANT: '无关资料', MISSING_REFERENCE: '缺失参考', WITHDRAWAL: '撤回意见' };
const sameTarget = (left: RetrievalFeedbackTarget, right: RetrievalFeedbackTarget) => left.queryId === right.queryId
  && left.diagnosticId === right.diagnosticId && left.candidateId === right.candidateId;

export function RetrievalFeedback({ endpoint, projectId, taskId, target, label, initialKind, existingOnly = false, onClose, onUnavailable }: {
  endpoint: string; projectId: string; taskId?: string; target: RetrievalFeedbackTarget; label: string;
  initialKind: 'IRRELEVANT' | 'MISSING_REFERENCE'; existingOnly?: boolean; onClose: () => void; onUnavailable: (message: string) => void;
}) {
  const connection = currentConnection();
  const [page, setPage] = useState<FeedbackPage | null>(null), [before, setBefore] = useState(0), [refresh, setRefresh] = useState(0);
  const [edit, setEdit] = useState<Edit>({ kind: initialKind, comment: '' });
  const [error, setError] = useState(''), [saving, setSaving] = useState(false), [notice, setNotice] = useState('');
  const pending = useRef<{ id: string; body: string } | null>(null), submission = useRef<AbortController | null>(null);
  const mounted = useRef(true);
  const targetKey = JSON.stringify(target);
  const matchesTarget = (other: RetrievalFeedbackTarget) => existingOnly && target.diagnosticId
    ? other.diagnosticId === target.diagnosticId : sameTarget(other, target);
  const validRecord = (record: RetrievalFeedbackRecord) => record && typeof record.id === 'string' && record.id.length > 0
    && record.projectId === projectId && (!taskId || record.taskId === taskId) && record.target
    && (typeof record.target.queryId === 'string' || typeof record.target.diagnosticId === 'string')
    && Object.hasOwn(labels, record.kind) && record.authorSource === 'LOCAL_OWNER_ANNOTATION'
    && typeof record.comment === 'string' && typeof record.createdAt === 'string';
  const rejectUnavailable = (cause: unknown) => {
    if (cause instanceof ApiError && [401, 403, 404, 410].includes(cause.status)) { onUnavailable(cause.message); return true; }
    return false;
  };
  useEffect(() => {
    mounted.current = true;
    return () => { mounted.current = false; submission.current?.abort(); };
  }, []);
  useEffect(() => {
    const controller = new AbortController(); setPage(null); setError('');
    const query = new URLSearchParams({ before: String(before), limit: '30' });
    void api<FeedbackPage>(`${endpoint}?${query}`, { signal: controller.signal }).then(next => {
      if (controller.signal.aborted || connection !== currentConnection()) return;
      if (!next || !Array.isArray(next.feedback) || !Number.isSafeInteger(next.cursor) || next.cursor < 0 || typeof next.hasMore !== 'boolean'
        || next.feedback.length > 100 || !next.feedback.every(validRecord)) throw new Error('意见记录与当前来源不一致，请重新读取。');
      setPage(next);
    }).catch(cause => {
      if (controller.signal.aborted || connection !== currentConnection()) return;
      if (!rejectUnavailable(cause)) setError(cause instanceof Error ? cause.message : '无法读取人工意见。');
    });
    return () => controller.abort();
  }, [endpoint, projectId, taskId, targetKey, connection, before, refresh]);

  function change(next: Edit) { pending.current = null; setEdit(next); setError(''); setNotice(''); }
  async function save() {
    if (saving || connection !== currentConnection() || existingOnly && !edit.supersedesId || (edit.kind === 'MISSING_REFERENCE' && !edit.comment.trim())) return;
    const submittedTarget = edit.target || target;
    const fields = { target: submittedTarget, kind: edit.kind, comment: edit.comment.trim(), ...(edit.supersedesId ? { supersedesId: edit.supersedesId } : {}) };
    const body = JSON.stringify(fields);
    if (!pending.current || pending.current.body !== body) pending.current = { id: crypto.randomUUID(), body };
    const requestId = pending.current.id, controller = new AbortController(); submission.current = controller;
    setSaving(true); setError(''); setNotice('');
    try {
      const record = await api<RetrievalFeedbackRecord>(endpoint, { method: 'POST', body: JSON.stringify({ requestId, ...fields }), signal: controller.signal });
      if (!mounted.current || controller.signal.aborted || connection !== currentConnection()) return;
      if (!validRecord(record) || !sameTarget(record.target, submittedTarget) || record.requestId !== requestId) throw new Error('返回的意见与本次提交不一致，请沿原编号重新核对。');
      pending.current = null; setEdit({ kind: initialKind, comment: '' }); setBefore(0); setRefresh(value => value + 1);
      setNotice(edit.kind === 'WITHDRAWAL' ? '撤回意见已记录，原判断保留在历史中。' : '人工意见已记录，原检索与任务资料保持。');
    } catch (cause) {
      if (!mounted.current || controller.signal.aborted || connection !== currentConnection()) return;
      if (rejectUnavailable(cause)) return;
      if (cause instanceof ApiError && cause.status < 500 && ![408, 429].includes(cause.status)) pending.current = null;
      setError(cause instanceof Error ? cause.message : '提交结果尚未确认，可沿原编号重试。');
    } finally {
      if (mounted.current && submission.current === controller) { submission.current = null; setSaving(false); }
    }
  }
  return <Modal title="检索人工意见" description={label} onClose={onClose} scrollable>
    <div className="retrieval-feedback">
      <p className="form-note">此意见仅记录你的判断；检索结果和任务资料不会随之改变。</p>
      {existingOnly && <p className="form-note">原 SOURCE 当前不可读取，不能新增判断；已有意见仍可沿原目标更正或撤回。</p>}
      {error && <p role="alert" className="form-error">{error}</p>}
      {notice && <p role="status">{notice}</p>}
      {(!existingOnly || edit.supersedesId) && <form onSubmit={event => { event.preventDefault(); void save(); }}>
        <p><strong>{edit.supersedesId ? '更正或撤回已有意见' : '记录判断'} · {labels[edit.kind]}</strong></p>
        <Field label={edit.kind === 'MISSING_REFERENCE' ? '缺少什么参考？' : edit.kind === 'WITHDRAWAL' ? '撤回原因（可选）' : '判断依据（可选）'}>
          <textarea value={edit.comment} maxLength={1000} rows={3} required={edit.kind === 'MISSING_REFERENCE'} disabled={saving}
            onChange={event => change({ ...edit, comment: event.target.value })} />
        </Field>
        <p className="form-note">{edit.comment.length} / 1000{edit.kind === 'MISSING_REFERENCE' && ' · 描述预期资料；保存不会读取路径或发起新检索。'}</p>
        <div className="retrieval-feedback-actions">
          {edit.supersedesId && <button className="button secondary small" type="button" disabled={saving} onClick={() => change({ kind: initialKind, comment: '' })}>取消更正</button>}
          <SaveButton busy={saving} disabled={edit.kind === 'MISSING_REFERENCE' && !edit.comment.trim()}>记录意见</SaveButton>
          {pending.current && error && <span className="form-note">重试会沿用原提交编号。</span>}
        </div>
      </form>}
      <section aria-label="意见与更正历史"><h3>意见与更正历史</h3>
        {!page && !error && <p role="status">正在读取人工意见…</p>}
        {page && !page.feedback.some(item => matchesTarget(item.target)) && <p className="form-note">本页没有此来源的人工意见。{page.hasMore && '可继续读取更早记录。'}</p>}
        {page?.feedback.filter(item => matchesTarget(item.target)).map(item => <article key={item.id}>
          <header><strong>{labels[item.kind]}</strong><span>本地用户判断 · {formatTime(item.createdAt)}</span></header>
          <p>{item.comment || '未附加说明'}</p>
          {existingOnly && item.target.candidateId && <small>原候选 <code>{item.target.candidateId}</code></small>}
          <small>{item.historyState === 'SUPERSEDED' ? '已被后续意见更正' : item.historyState === 'WITHDRAWN' ? '已撤回' : item.kind === 'WITHDRAWAL' ? '撤回记录' : '已记录'} · <code>{item.id}</code></small>
          {item.supersedesId && <small>关联前一意见 <code>{item.supersedesId}</code></small>}
          {item.targetVersion && <details><summary>意见关联的捕获版本</summary><dl>{Object.entries(item.targetVersion).filter(([, value]) => typeof value === 'string' || typeof value === 'number').map(([name, value]) =>
            <div key={name}><dt>{name}</dt><dd><code>{String(value)}</code></dd></div>)}</dl></details>}
          {item.kind !== 'WITHDRAWAL' && !['SUPERSEDED', 'WITHDRAWN'].includes(item.historyState || '') && <div className="retrieval-feedback-actions">
            <button type="button" className="text-button" disabled={saving} onClick={() => change({ kind: item.kind, comment: item.comment, supersedesId: item.id, target: item.target })}>更正此意见</button>
            <button type="button" className="text-button" disabled={saving} onClick={() => change({ kind: 'WITHDRAWAL', comment: '', supersedesId: item.id, target: item.target })}>撤回此意见</button>
          </div>}
        </article>)}
        <div className="retrieval-feedback-actions">
          <button className="text-button" type="button" disabled={saving} onClick={() => setRefresh(value => value + 1)}>刷新意见</button>
          {before > 0 && <button className="text-button" type="button" onClick={() => setBefore(0)}>返回最新意见</button>}
          {page?.hasMore && <button className="text-button" type="button" onClick={() => setBefore(page.cursor)}>加载更早意见</button>}
        </div>
      </section>
    </div>
  </Modal>;
}
