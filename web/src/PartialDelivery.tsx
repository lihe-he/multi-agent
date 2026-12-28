import { Fragment, useEffect, useRef, useState } from 'react';
import type { FormEvent } from 'react';
import { api, ApiError, currentConnection } from './api';
import type { StopReason, Task } from './types';
import { Field, formatTime, Modal, SaveButton, SectionHeading, shortHash, statusLabel } from './ui';

const fields = [
  ['confirmedFacts', '已确认事实'],
  ['failedAttempts', '失败尝试'],
  ['openIssues', '未解决问题'],
  ['artifacts', '现有成果'],
  ['resumeConditions', '恢复条件'],
] as const;

const stopReasons: { value: StopReason; label: string; advice: string }[] = [
  { value: 'GOAL_INVALID', label: '需求已失效', advice: '建议停止原计划。写明需求变更依据，确认新目标后再建任务。' },
  { value: 'PREREQUISITE_CHANGED', label: '关键前提已变化', advice: '建议先确认替代条件。注明哪些结论需要重新验证。' },
  { value: 'APPROACH_INVALID', label: '原方案不再适用', advice: '建议停止当前方案。列出可复用的成果和新方案需要解决的问题。' },
  { value: 'NO_NEW_EVIDENCE', label: '多次尝试没有新证据', advice: '建议停止重复尝试。列出已经试过的方法和再次执行所需的新证据。' },
];

function validRecord(task: Task) {
  const blocked = task.outcome === 'BLOCKED';
  if (blocked) {
    if (task.partialDelivery || !stopReasons.some(item => item.value === task.blockedDelivery?.reason)) return false;
  } else if (task.outcome !== 'PARTIAL' || task.blockedDelivery) return false;
  const record = blocked ? task.blockedDelivery : task.partialDelivery;
  return task.state === 'CLOSED' && !task.acceptedAt && !task.integrationValidation
    && !!record && record.actor === 'USER' && typeof record.id === 'string' && !!record.id.trim()
    && record.version === (task.version ?? '') && record.taskExecutionId === (task.taskExecutionId ?? '')
    && typeof record.sourceUpdatedAt === 'string' && Number.isFinite(Date.parse(record.sourceUpdatedAt))
    && typeof record.createdAt === 'string' && Number.isFinite(Date.parse(record.createdAt))
    && (['PAUSED', 'FAILED', 'WAITING_INPUT', 'AWAITING_ACCEPTANCE'].includes(record.sourceState) || (blocked && record.sourceState === 'DRAFT'))
    && fields.every(([key]) => typeof record[key] === 'string' && !!record[key].trim());
}

export function DeliveryRecord({ task }: { task: Task }) {
  const blocked = task.outcome === 'BLOCKED';
  const record = blocked ? task.blockedDelivery : task.partialDelivery;
  const title = blocked ? '停止投入记录' : '部分交付记录';
  const reason = stopReasons.find(item => item.value === task.blockedDelivery?.reason);
  return <section className="card partial-delivery" aria-label={title}>
    <SectionHeading title={title} subtitle="任务已结束。若要继续，请核对恢复条件后新建任务。" />
    {record && validRecord(task) ? <>
      <p className="form-note">{formatTime(record.createdAt)} · 结束前{statusLabel(record.sourceState)} · {record.version ? '文件版本 ' + shortHash(record.version) : '尚无文件版本'}</p>
      <dl>
        {blocked && reason && <><dt>停止原因</dt><dd>{reason.label}</dd></>}
        {fields.map(([key, label]) => <Fragment key={key}><dt>{label}</dt><dd>{record[key]}</dd></Fragment>)}
      </dl>
    </> : <p className="form-note">请刷新任务详情以核对原交付说明。</p>}
  </section>;
}

type DialogProps = { task: Task; outcome: 'PARTIAL' | 'BLOCKED'; connected: boolean; onClose: () => void; onSaved: (task: Task) => void };

export function DeliveryDialog({ task, outcome, connected, onClose, onSaved }: DialogProps) {
  const blocked = outcome === 'BLOCKED';
  const [reason, setReason] = useState('');
  const selected = stopReasons.find(item => item.value === reason);
  const [snapshot] = useState(() => ({
    id: task.id, state: task.state, version: task.version ?? '', updatedAt: task.updatedAt,
    taskExecutionId: task.taskExecutionId ?? '', connection: currentConnection(),
  }));
  const draft = snapshot.state === 'DRAFT' && !snapshot.taskExecutionId && !snapshot.version;
  const [notes, setNotes] = useState({ confirmedFacts: '', failedAttempts: draft ? '尚未执行' : '', openIssues: '',
    artifacts: draft ? '任务计划和完成约定' : '', resumeConditions: '' });
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const submission = useRef<AbortController | null>(null);
  useEffect(() => () => submission.current?.abort(), []);
  const stale = snapshot.id !== task.id || snapshot.state !== task.state || snapshot.version !== (task.version ?? '')
    || snapshot.taskExecutionId !== (task.taskExecutionId ?? '')
    || !snapshot.updatedAt || snapshot.updatedAt !== task.updatedAt || snapshot.connection !== currentConnection()
    || (blocked ? task.blockedDeliveryProtocolVersion : task.partialDeliveryProtocolVersion) !== 1 || !!task.integrationValidation;
  const ready = !stale && connected && (!blocked || !!selected) && fields.every(([key]) => notes[key].trim());
  let notice = error;
  if (stale) notice = '任务已变化，请保留说明并返回任务重新核对。';
  else if (!connected) notice = '请等待核心重新连接。';

  async function submit(event: FormEvent) {
    event.preventDefault();
    if (submission.current || !ready || snapshot.connection !== currentConnection()) return;
    const controller = new AbortController();
    submission.current = controller;
    setBusy(true);
    setError('');
    try {
      const decision = blocked ? { reason, expectedTaskExecutionId: snapshot.taskExecutionId } : {};
      const body = { ...notes, ...decision, expectedVersion: snapshot.version, expectedUpdatedAt: snapshot.updatedAt, expectedState: snapshot.state };
      const path = blocked ? '/blocked-delivery' : '/partial-delivery';
      const result = await api<Task>('/tasks/' + encodeURIComponent(snapshot.id) + path, {
        method: 'POST', body: JSON.stringify(body), signal: controller.signal,
      });
      if (controller.signal.aborted || snapshot.connection !== currentConnection()) return;
      const receipt = blocked ? result?.blockedDelivery : result?.partialDelivery;
      if (result?.id !== snapshot.id || result.outcome !== outcome || !validRecord(result) || !receipt
          || (blocked && result.blockedDelivery?.reason !== reason) || receipt.sourceUpdatedAt !== snapshot.updatedAt
          || receipt.sourceState !== snapshot.state || receipt.version !== snapshot.version || receipt.taskExecutionId !== snapshot.taskExecutionId) {
        setError('交付回执与原任务不符，请返回任务核对已保存的说明。');
        return;
      }
      onSaved(result);
    } catch (reason) {
      if (!controller.signal.aborted && snapshot.connection === currentConnection()) {
        setError(reason instanceof ApiError ? reason.message : '未收到交付回执，请先查看任务当前状态。');
      }
    } finally {
      submission.current = null;
      if (!controller.signal.aborted) setBusy(false);
    }
  }

  return <Modal scrollable title={blocked ? '停止投入并保留现场' : '以部分交付结束任务'}
    description="保存现有成果和证据，原任务将结束。本次不计入已验收交付。" onClose={() => { if (!busy) onClose(); }}>
    <form onSubmit={submit}>
      <div className="form-body">
        <p className="form-note">{task.title} · {snapshot.version ? '文件版本 ' + shortHash(snapshot.version) : '尚无文件版本'}</p>
        {blocked && <Field label="停止原因" hint={selected?.advice}>
          <select value={reason} onChange={event => setReason(event.target.value)} required disabled={busy}>
            <option value="">请选择停止原因</option>
            {stopReasons.map(item => <option key={item.value} value={item.value}>{item.label}</option>)}
          </select>
        </Field>}
        {fields.map(([key, label]) => <Field label={label} key={key}>
          <textarea rows={2} required maxLength={2000} disabled={busy} value={notes[key]} onChange={event => setNotes({ ...notes, [key]: event.target.value })} />
        </Field>)}
        {notice && <p role="alert" className="form-error">{notice}</p>}
      </div>
      <footer>
        <button type="button" className="button secondary" disabled={busy} onClick={onClose}>返回任务</button>
        <SaveButton busy={busy} disabled={!ready}>保存并结束任务</SaveButton>
      </footer>
    </form>
  </Modal>;
}
