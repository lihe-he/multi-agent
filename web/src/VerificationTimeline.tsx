import type { Evidence, PlatformCheckTime, Task } from './types';

const stages = new Map([['implement', '实施答复'], ['repair-1', '首次修复答复'], ['repair-2', '第二次修复答复']]);

export function writerTitle(item: Evidence) {
  return item.kind === 'AGENT' && item.stage ? stages.get(item.stage) : undefined;
}

function receiptTime(value: string) {
  const stamp = new Date(value);
  return <time dateTime={value} title={value}>{stamp.toLocaleString('zh-CN', {
    month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', second: '2-digit', hour12: false,
  })}</time>;
}

// 核心使用 UTC Instant，同一毫秒内的两个回执仍可能有严格先后。
export function instantKey(value?: string) {
  if (typeof value !== 'string') return '';
  const parts = /^(\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2})(?:\.(\d{1,9}))?Z$/.exec(value);
  if (!parts || !Number.isFinite(Date.parse(value))) return '';
  return parts[1] + '.' + (parts[2] || '').padEnd(9, '0');
}

function matchesTiming(check: PlatformCheckTime, writer: Evidence, original: Evidence, items: Evidence[]) {
  const reported = instantKey(writer.createdAt);
  const checked = instantKey(check.checkedAt);
  const confirmed = instantKey(check.acknowledgedAt);
  if (!reported || !checked || !confirmed || confirmed < checked) return false;
  if (check.timing === 'BEFORE') return confirmed < reported && items.indexOf(original) < items.indexOf(writer);
  return check.timing === 'AFTER' && checked > reported && items.indexOf(original) > items.indexOf(writer);
}

export function sameEvidenceExecution(left: Evidence | Task, right: Evidence) {
  return typeof left.taskExecutionId === 'string' && !!left.taskExecutionId.trim() && left.taskExecutionId === right.taskExecutionId
    && typeof left.dispatchActionId === 'string' && !!left.dispatchActionId.trim() && left.dispatchActionId === right.dispatchActionId
    && left.workspaceWriteLeaseId === right.workspaceWriteLeaseId;
}

export function comparableEvidenceExecutions(left: Evidence, right: Evidence) {
  const sources = [left, right];
  if (!sources.every(item => typeof item.taskExecutionId === 'string' && !!item.taskExecutionId.trim()
    && typeof item.dispatchActionId === 'string' && !!item.dispatchActionId.trim())) return false;
  if (left.taskExecutionId === right.taskExecutionId) return sameEvidenceExecution(left, right);
  return left.dispatchActionId !== right.dispatchActionId;
}

function PlatformCheck({ check, writer, task }: { check: PlatformCheckTime; writer: Evidence; task: Task }) {
  const items = task.evidence || [];
  const matches = items.filter(item => item.id === check.evidenceId);
  const [original] = matches;
  if (check.timing === 'INVALIDATED' || task.invalidatedEvidence?.includes(check.evidenceId)) {
    return <p>检查已失效 · <code>{check.command}</code></p>;
  }
  if (matches.length !== 1 || !['VERIFICATION', 'REPRODUCTION'].includes(original.kind || '') || original.stage !== 'verify'
    || original.command !== check.command || !task.contract?.commands?.includes(check.command)
    || !sameEvidenceExecution(writer, original)
    || writer.version !== original.version || writer.version !== original.resultVersion
    || !check.checkedAt || check.checkedAt !== original.createdAt || !matchesTiming(check, writer, original, items)
    || check.status !== original.status
    || !(check.status === 'PASSED' && original.exitCode === 0
      || check.status === 'FAILED' && Number.isInteger(original.exitCode) && original.exitCode !== 0)) {
    return <p>检查回执待核对 · <code>{check.command}</code></p>;
  }
  return <details>
    <summary>
      <span>{check.timing === 'BEFORE' ? '答复前' : '答复后'} · {receiptTime(check.checkedAt)}</span>
      <code>{check.command}</code>
      {original.kind === 'REPRODUCTION' && <span>追加复现</span>}
      <strong className={check.status === 'PASSED' ? 'check-success' : 'check-failure'}>
        {check.status === 'PASSED' ? '检查通过' : '检查失败'}
      </strong>
    </summary>
    <p>回执编号 <code>{check.evidenceId}</code></p>
    <p>答复记录时间 <code>{writer.createdAt}</code></p>
    <p>检查结果时间 <code>{check.checkedAt}</code></p>
    <p>平台确认时间 <code>{check.acknowledgedAt}</code></p>
    <pre>{original.output || '该检查没有文本输出。'}</pre>
  </details>;
}

export function ReproductionDetails({ item }: { item: Evidence }) {
  const record = item.reproduction;
  if (!record || typeof record.version !== 'string' || !record.version.trim() || record.version !== item.version || record.limit !== 2
    || !Number.isInteger(record.attempt) || record.attempt < 1 || record.attempt > 2
    || typeof record.sourceEvidenceId !== 'string' || !record.sourceEvidenceId.trim()
    || typeof record.opposingEvidenceId !== 'string' || !record.opposingEvidenceId.trim()
    || record.sourceEvidenceId === record.opposingEvidenceId
    || typeof item.elapsedMs !== 'number' || !Number.isSafeInteger(item.elapsedMs) || item.elapsedMs < 0) {
    return <p className="verification-timeline">复现记录待核对。</p>;
  }
  return <section className="verification-timeline" aria-label="追加复现记录">
    <p><strong>追加复现 {record.attempt}/{record.limit}</strong> · 命令耗时 {item.elapsedMs} ms</p>
    <p>原检查编号 <code>{record.sourceEvidenceId}</code></p>
    <p>对照编号 <code>{record.opposingEvidenceId}</code></p>
  </section>;
}

export function VerificationTimeline({ task, writer }: { task: Task; writer: Evidence }) {
  const timeline = task.verificationTimeline;
  const reports = timeline?.schemaVersion === 1 && timeline.taskId === task.id && Array.isArray(timeline.reports)
    ? timeline.reports.filter(report => report?.evidenceId === writer.id) : [];
  const [report] = reports;
  if (reports.length !== 1 || report.state !== 'BOUND' || report.stage !== writer.stage || !writer.version
    || writer.status !== 'PASSED' || writer.exitCode !== 0 || task.evidence?.filter(item => item.id === writer.id).length !== 1
    || report.version !== writer.version || report.reportedAt !== writer.createdAt || !instantKey(report.reportedAt)
    || !Array.isArray(report.checks) || !report.checks.every(check => check && typeof check.command === 'string'
      && typeof check.evidenceId === 'string' && check.evidenceId.length > 0)
    || new Set(report.checks.map(check => check.evidenceId)).size !== report.checks.length) {
    return <p className="verification-timeline">答复与平台检查的先后关系待核对。</p>;
  }
  return <section className="verification-timeline" aria-label="同次执行与同版平台检查">
    <p><strong>Agent 答复</strong> · {receiptTime(report.reportedAt)}</p>
    {report.checks.length === 0 && <p>同次执行下，尚无此版本的平台检查回执。</p>}
    {report.checks.map((check, index) => <PlatformCheck key={index} check={check} writer={writer} task={task} />)}
  </section>;
}
