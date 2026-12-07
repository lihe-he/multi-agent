import { useEffect, useRef, useState } from 'react';
import { RefreshCw, TriangleAlert } from 'lucide-react';
import { api, currentConnection } from './api';
import { ModelRequestReservationFacts } from './ModelRequestLeaseDiagnostics';
import type { ModelRequestLeaseSnapshot, ModelRequestReconciliation } from './model-request-leases';
import { requireModelRequestLeases, taskModelRequestLeaseLimit } from './model-request-leases';
import type { Task } from './types';
import { Field, formatTime, Modal, SaveButton } from './ui';
import './resource-diagnostics.css';

type RequestConfirmation = { modelRequestId: string; version: number; checked: boolean; note: string };

export function TaskReconciliationDialog({ task, connected, onClose, onSaved }: { task: Task; connected: boolean; onClose: () => void; onSaved: (signal: AbortSignal) => Promise<void> }) {
  const connection = currentConnection();
  const [stopped, setStopped] = useState(false), [checked, setChecked] = useState(false), [note, setNote] = useState('');
  const [confirmations, setConfirmations] = useState<Record<string, RequestConfirmation>>({});
  const [snapshot, setSnapshot] = useState<ModelRequestLeaseSnapshot | null>(null);
  const [busy, setBusy] = useState(true), [saving, setSaving] = useState(false), [error, setError] = useState(''), [paused, setPaused] = useState(false), [refresh, setRefresh] = useState(0);
  const epoch = useRef(0), readController = useRef<AbortController | null>(null), submission = useRef<AbortController | null>(null);
  const captured = useRef({ connection, taskId: task.id, snapshot: null as ModelRequestLeaseSnapshot | null });
  const activeSnapshot = useRef<ModelRequestLeaseSnapshot | null>(null), manualRequired = useRef(!connected);
  function clearConfirmations() { setStopped(false); setChecked(false); setNote(''); setConfirmations({}); }
  function clearSnapshot() { activeSnapshot.current = null; setSnapshot(null); clearConfirmations(); }
  useEffect(() => {
    const controller = new AbortController(), requestEpoch = ++epoch.current;
    readController.current = controller;
    if (captured.current.connection !== connection || captured.current.taskId !== task.id) {
      captured.current = { connection, taskId: task.id, snapshot: null }; manualRequired.current = true;
    }
    const current = () => !controller.signal.aborted && requestEpoch === epoch.current && connection === currentConnection();
    const invalidate = () => {
      ++epoch.current; controller.abort(); submission.current?.abort(); manualRequired.current = true; clearSnapshot();
      setBusy(false); setSaving(false); setPaused(true); setError('');
    };
    window.addEventListener('pagehide', invalidate); window.addEventListener('offline', invalidate);
    clearSnapshot(); setError(''); setSaving(false);
    if (!connected) manualRequired.current = true;
    if (connected && !manualRequired.current) {
      setBusy(true); setPaused(false);
      queueMicrotask(() => {
        if (!current()) return;
        void api<unknown>(`/tasks/${encodeURIComponent(task.id)}/model-request-leases?limit=${taskModelRequestLeaseLimit}`, { signal: controller.signal, cache: 'no-store' }).then(value => {
          if (!current()) return;
          const next = requireModelRequestLeases(value, { taskId: task.id, limit: taskModelRequestLeaseLimit, previous: captured.current.snapshot });
          captured.current.snapshot = next; activeSnapshot.current = next; setSnapshot(next);
          setConfirmations(Object.fromEntries(next.reservations.items.map(item => [item.id, { modelRequestId: item.modelRequestId, version: item.version, checked: false, note: '' }])));
        }).catch(failure => {
          if (current()) { clearSnapshot(); setError(failure instanceof Error ? failure.message : '无法读取原任务的未决模型调用。'); }
        }).finally(() => { if (current()) setBusy(false); });
      });
    } else setBusy(false);
    return () => {
      ++epoch.current; controller.abort(); submission.current?.abort();
      if (readController.current === controller) readController.current = null;
      window.removeEventListener('pagehide', invalidate); window.removeEventListener('offline', invalidate);
    };
  }, [connected, connection, task.id, refresh]);
  const valid = connected && !paused && captured.current.connection === connection && captured.current.taskId === task.id ? snapshot : null;
  const ready = !!valid && valid.taskId === task.id && !valid.reservations.hasMore && !valid.issues.hasMore && valid.issues.total === 0;
  const allConfirmed = !!valid && valid.reservations.items.every(item => {
    const confirmation = confirmations[item.id];
    return confirmation?.checked && confirmation.modelRequestId === item.modelRequestId && confirmation.version === item.version && !!confirmation.note.trim();
  });
  const canSubmit = ready && allConfirmed && stopped && checked && !!note.trim() && !busy && !saving;
  function refreshRequests() {
    ++epoch.current; readController.current?.abort(); clearSnapshot(); manualRequired.current = false; setRefresh(value => value + 1);
  }
  function changeConfirmation(id: string, changes: Partial<RequestConfirmation>) {
    setConfirmations(current => current[id] ? { ...current, [id]: { ...current[id], ...changes } } : current);
  }
  return <Modal title="核对结果未知的操作" description="中断或丢失响应不能证明操作未执行。请核对实际现场后再记录。" onClose={onClose} scrollable><form onSubmit={async event => {
    event.preventDefault();
    if (submission.current) return;
    const controller = readController.current, requestEpoch = epoch.current;
    if (!canSubmit || !valid || activeSnapshot.current !== valid || !controller || controller.signal.aborted || connection !== currentConnection()) {
      clearSnapshot(); setError('请重新读取原任务未决模型调用，完成全部现场核对后再提交。'); return;
    }
    const submitController = new AbortController(); submission.current = submitController;
    const submissionSignal = AbortSignal.any([controller.signal, submitController.signal]);
    const current = () => !controller.signal.aborted && !submitController.signal.aborted && requestEpoch === epoch.current && connection === currentConnection();
    const modelRequestReconciliations: ModelRequestReconciliation[] = valid.reservations.items.map(item => ({
      modelRequestId: item.modelRequestId, modelRequestLeaseId: item.id, expectedVersion: item.version, remoteExecutionChecked: true, note: confirmations[item.id].note,
    }));
    setSaving(true); setError('');
    try {
      await api(`/tasks/${encodeURIComponent(task.id)}/reconcile`, { method: 'POST', signal: submissionSignal,
        body: JSON.stringify({ processesStopped: true, sideEffectsChecked: true, note, modelRequestReconciliations }) });
      if (!current()) return;
      await onSaved(submissionSignal);
      if (current()) onClose();
    } catch (failure) {
      if (current()) {
        clearSnapshot(); manualRequired.current = true;
        setError(`${failure instanceof Error ? failure.message : '人工核对未完成'}。请重新读取后逐项确认，不能重用旧版本。`);
      }
    } finally {
      if (submission.current === submitController) submission.current = null;
      if (current()) setSaving(false);
    }
  }}><div className="form-body"><div className="info-box"><TriangleAlert size={19} /><p>工作现场：{task.workspace || '请查看事件中的操作目标'}。不要仅凭界面没有进度认定进程已停止。</p></div>
    <section className="model-request-reconciliation" aria-label="原任务未决模型调用核对"><header><h3>原任务未决模型调用核对</h3><button type="button" className="button secondary small" disabled={!connected || busy || saving} onClick={refreshRequests}><RefreshCw size={14} />重新读取未决调用</button></header>
      <p className="form-note">请逐项核对原请求、远端租约和记录版本，并填写各自依据。人工记录不证明供应商已停止或停止计费；原请求 UNKNOWN、累计预算与费用未知事实保留。</p>
      {busy && <p role="status" className="form-note">正在读取原任务未决模型调用…</p>}
      {!connected && <p role="status" className="form-note">连接未确认，原请求清单与核对确认已清除。恢复后请重新读取。</p>}
      {connected && paused && <p role="status" className="form-note">连接或页面已暂停，原请求清单与核对确认已清除。请重新读取。</p>}
      {connected && !paused && !busy && !valid && !error && <p className="form-note">请重新读取原任务的完整未决调用后，再进行现场核对。</p>}
      {valid && <><p className="form-note">任务 {valid.taskId} · 核心会话 {valid.coreSessionId} · {formatTime(valid.capturedAt)}。显示 {valid.reservations.returned} / {valid.reservations.total} 个未释放预约。</p>
        {(valid.reservations.hasMore || valid.issues.hasMore) && <p role="alert" className="form-error">原任务清单超过本次读取范围，不能提交部分核对。未释放预约 {valid.reservations.returned} / {valid.reservations.total}，恢复问题 {valid.issues.returned} / {valid.issues.total}。</p>}
        {(valid.recovery.state === 'BLOCKED' || valid.admission.blocked) && <p role="alert" className="form-error">全局模型预约恢复或资源准入仍受阻：{valid.recovery.state === 'BLOCKED' ? valid.recovery.reason : valid.admission.reason}。本任务仅在原预约完整且没有本任务恢复问题时可逐项核对；本次核对不代表全局恢复或其他任务已核对。</p>}
        {valid.issues.total > 0 && <div role="alert" className="form-error"><p>原任务存在 {valid.issues.total} 个模型预约恢复问题，不能将缺失的原授予当作可释放预约。</p>{valid.issues.items.map((item, index) => <p key={index}>{item.code} · 请求 {item.modelRequestId || '原记录缺失'} · 租约 {item.modelRequestLeaseId || '原记录缺失'}：{item.reason}</p>)}</div>}
        {valid.reservations.returned ? <ul className="resource-records">{valid.reservations.items.map(item => <li key={item.id}><b>{item.state === 'UNKNOWN' ? '原远端结果未知' : '原模型与路由预约尚未释放'}</b><ModelRequestReservationFacts reservation={item} />
          <label className="checkbox-card"><input type="checkbox" required disabled={!ready || saving} checked={confirmations[item.id]?.checked || false} onChange={event => changeConfirmation(item.id, { checked: event.target.checked })} /><span><b>我已逐项核对原模型请求 {item.modelRequestId}、租约 {item.id}、版本 {item.version}</b><small>已检查该请求可能发生的远端执行与副作用，不能仅依据本机进程停止判断远端结果。</small></span></label>
          <Field label={`请求核对依据 · ${item.id}`}><textarea required rows={3} disabled={!ready || saving} value={confirmations[item.id]?.note || ''} onChange={event => changeConfirmation(item.id, { note: event.target.value })} placeholder="记录该原请求检查了什么、实际结果及核对来源…" /></Field>
        </li>)}</ul> : <p className="form-note">{ready ? '本次完整清单没有未释放模型预约，仍需完成下方原有现场核对。' : '当前返回内容不能确认未决调用已清空，请先处理范围或恢复问题。'}</p>}
      </>}
    </section>
    <label className="checkbox-card"><input type="checkbox" required disabled={!ready || saving} checked={stopped} onChange={event => setStopped(event.target.checked)} /><span><b>我已确认相关执行与子进程停止</b><small>旧执行不再写入本次任务现场。</small></span></label>
    <label className="checkbox-card"><input type="checkbox" required disabled={!ready || saving} checked={checked} onChange={event => setChecked(event.target.checked)} /><span><b>我已核对未确认操作的实际副作用</b><small>包括文件变更及可能已经发生的外部操作。</small></span></label>
    <Field label="核对依据"><textarea required rows={4} disabled={!ready || saving} value={note} onChange={event => setNote(event.target.value)} placeholder="记录检查了什么、实际结果，以及可以恢复的依据…" /></Field>
    {error && <div className="form-error" role="alert">{error}</div>}
  </div><footer><button type="button" className="button secondary" onClick={onClose}>取消</button><SaveButton busy={saving} disabled={!canSubmit}>记录人工核对</SaveButton></footer></form></Modal>;
}
