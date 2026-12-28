import type { Evidence, Task } from './types';
import { formatTime, SectionHeading, shortHash } from './ui';
import { sameEvidenceExecution } from './VerificationTimeline';

function linkedFailures(task: Task): Evidence[] | null {
  const plan = task.repairReplan;
  if (!plan || plan.schemaVersion !== 1 || plan.taskId !== task.id || task.integrationValidation
      || typeof plan.taskExecutionId !== 'string' || !plan.taskExecutionId.trim()
      || typeof plan.version !== 'string' || !plan.version.trim() || typeof plan.createdAt !== 'string' || !Number.isFinite(Date.parse(plan.createdAt))
      || !['verify', 'review'].includes(plan.trigger) || !Array.isArray(plan.steps) || plan.steps.length !== 3
      || !plan.steps.every(step => typeof step === 'string' && step.trim())
      || !Array.isArray(plan.failureEvidenceIds) || plan.failureEvidenceIds.length !== 3
      || new Set(plan.failureEvidenceIds).size !== 3) return null;

  const ids = plan.failureEvidenceIds;
  const reports = (task.evidence ?? []).filter(item => ids.includes(item.id));
  if (reports.length !== 3) return null;
  const first = reports[0];
  if (task.taskExecutionId === plan.taskExecutionId && !sameEvidenceExecution(task, first)) return null;
  for (const [index, item] of reports.entries()) {
    if (typeof item.id !== 'string' || !item.id.trim() || item.id !== ids[index] || task.invalidatedEvidence?.includes(item.id)
        || item.handoffRestricted || !sameEvidenceExecution(first, item)
        || item.taskExecutionId !== plan.taskExecutionId || item.version !== plan.version || item.resultVersion !== plan.version
        || item.stage !== plan.trigger || item.exitCode !== first.exitCode || item.command !== first.command
        || typeof item.output !== 'string' || item.output !== first.output) return null;
    if (plan.trigger === 'verify') {
      const env = item.environment;
      if (item.kind !== 'VERIFICATION' || item.status !== 'FAILED' || !Number.isInteger(item.exitCode) || item.exitCode === 0
          || typeof item.command !== 'string' || !item.command.trim() || !task.contract?.commands?.includes(item.command)
          || !env?.os || !env.java || !env.workspace || env.os !== first.environment?.os || env.java !== first.environment.java
          || env.workspace !== first.environment.workspace) return null;
    } else if (item.kind !== 'REVIEW' || item.status !== 'PASSED' || item.exitCode !== 0
        || item.independent !== true || item.inputVersion !== plan.version) return null;
  }
  return reports;
}

export function RepairReplan({ task, onEvidence }: { task: Task; onEvidence: (id: string) => void }) {
  const plan = task.repairReplan;
  if (!plan) return null;
  const reports = linkedFailures(task);
  const current = task.state === 'WAITING_INPUT' && task.taskExecutionId === plan.taskExecutionId && task.version === plan.version;
  return <section className="card repair-replan" aria-label="重新规划">
    <SectionHeading title="重新规划" subtitle={current ? '两轮修复已用完，等待你决定下一步。' : '历史记录'} />
    {reports ? <>
      <p>{formatTime(plan.createdAt)} · 文件版本 {shortHash(plan.version)}</p>
      <p>{plan.trigger === 'verify'
        ? <>必要验证 <code>{reports[0].command}</code> 连续三次返回相同的失败结果。</>
        : '独立审查连续三次返回相同的答复，均未批准。'}</p>
      <ol>{plan.steps.map((step, index) => <li key={index}>{step}</li>)}</ol>
      <div className="recovery-actions">{reports.map((item, index) =>
        <button key={item.id} className="button secondary small" onClick={() => onEvidence(item.id)}>第 {index + 1} 次证据</button>)}</div>
    </> : <p>重新规划记录与任务不符，请核对原始证据。</p>}
  </section>;
}
