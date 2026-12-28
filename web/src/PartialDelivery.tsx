import { Fragment, useEffect, useRef, useState } from 'react';
import type { FormEvent } from 'react';
import { api, ApiError, currentConnection } from './api';
import type { Task } from './types';
import { Field, formatTime, Modal, SaveButton, SectionHeading, shortHash, statusLabel } from './ui';

const fields = [
  ['confirmedFacts', '已确认事实'],
  ['failedAttempts', '失败尝试'],
  ['openIssues', '未解决问题'],
  ['artifacts', '现有成果'],
  ['resumeConditions', '恢复条件'],
] as const;

function validRecord(task: Task) {
  const record = task.partialDelivery;
  return task.state === 'CLOSED' && task.outcome === 'PARTIAL' && !task.acceptedAt && !task.integrationValidation
    && !!record && record.actor === 'USER' && typeof record.id === 'string' && !!record.id.trim()
    && record.version === (task.version ?? '') && record.taskExecutionId === (task.taskExecutionId ?? '')
    && typeof record.sourceUpdatedAt === 'string' && Number.isFinite(Date.parse(record.sourceUpdatedAt))
    && typeof record.createdAt === 'string' && Number.isFinite(Date.parse(record.createdAt))
    && ['PAUSED', 'FAILED', 'WAITING_INPUT', 'AWAITING_ACCEPTANCE'].includes(record.sourceState)
    && fields.every(([key]) => typeof record[key] === 'string' && !!record[key].trim());
}

export function PartialDeliveryRecord({ task }: { task: Task }) {
  const record = task.partialDelivery;
  return <section className="card partial-delivery" aria-label="部分交付记录">
    <SectionHeading title="部分交付记录" subtitle="任务已结束。若要继续，请核对恢复条件后新建任务。" />
    {record && validRecord(task) ? <>
      <p className="form-note">{formatTime(record.createdAt)} · 结束前{statusLabel(record.sourceState)} · {record.version ? '文件版本 ' + shortHash(record.version) : '尚无文件版本'}</p>
      <dl>{fields.map(([key, label]) => <Fragment key={key}><dt>{label}</dt><dd>{record[key]}</dd></Fragment>)}</dl>
    </> : <p className="form-note">请刷新任务详情以核对原交付说明。</p>}
  </section>;
}

type DialogProps = { task: Task; connected: boolean; onClose: () => void; onSaved: (task: Task) => void };

export function PartialDeliveryDialog({ task, connected, onClose, onSaved }: DialogProps) {
  const [snapshot] = useState(() => ({
    id: task.id, state: task.state, version: task.version ?? '', updatedAt: task.updatedAt,
    taskExecutionId: task.taskExecutionId ?? '', connection: currentConnection(),
  }));
  const [notes, setNotes] = useState({ confirmedFacts: '', failedAttempts: '', openIssues: '', artifacts: '', resumeConditions: '' });
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const submission = useRef<AbortController | null>(null);
  useEffect(() => () => submission.current?.abort(), []);
  const stale = snapshot.id !== task.id || snapshot.state !== task.state || snapshot.version !== (task.version ?? '')
    || snapshot.taskExecutionId !== (task.taskExecutionId ?? '')
    || !snapshot.updatedAt || snapshot.updatedAt !== task.updatedAt || snapshot.connection !== currentConnection()
    || task.partialDeliveryProtocolVersion !== 1 || !!task.integrationValidation;
  const ready = !stale && connected && fields.every(([key]) => notes[key].trim());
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
      const body = { ...notes, expectedVersion: snapshot.version, expectedUpdatedAt: snapshot.updatedAt, expectedState: snapshot.state };
      const result = await api<Task>('/tasks/' + encodeURIComponent(snapshot.id) + '/partial-delivery', {
        method: 'POST', body: JSON.stringify(body), signal: controller.signal,
      });
      if (controller.signal.aborted || snapshot.connection !== currentConnection()) return;
      const receipt = result?.partialDelivery;
      if (result?.id !== snapshot.id || !validRecord(result) || !receipt || receipt.sourceUpdatedAt !== snapshot.updatedAt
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

  return <Modal scrollable title="以部分交付结束任务" description="保存现有成果和证据，原任务将结束。本次不计入已验收交付。" onClose={() => { if (!busy) onClose(); }}>
    <form onSubmit={submit}>
      <div className="form-body">
        <p className="form-note">{task.title} · {snapshot.version ? '文件版本 ' + shortHash(snapshot.version) : '尚无文件版本'}</p>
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
