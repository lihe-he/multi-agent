import type { BaselineCheckComparison, Evidence, Task } from './types';
import { comparableEvidenceExecutions, instantKey } from './VerificationTimeline';
import { shortHash } from './ui';

const conclusions = {
  BOTH_PASSED: '基线与本次均通过', REPEATED_FAILURE: '与基线相同的失败',
  DIFFERENT_FAILURE: '失败结果有变化', POSSIBLE_REGRESSION: '可能新增回归',
  PASSED_AFTER_FAILURE: '基线失败，本次通过', SUSPECTED_FLAKY: '同版结果不一致',
  BASELINE_UNSTABLE: '基线结果不一致', ENVIRONMENT_CHANGED: '环境有变化',
  BASELINE_MISSING: '缺少该命令的基线', UNKNOWN: '归因待核对',
};
const environmentFields = ['os', 'osVersion', 'arch', 'java', 'workspace'] as const;
const nodeFields = ['executionNodeId', 'repositoryBindingId', 'bindingVersion'] as const;
const fieldNames: Record<string, string> = { os: '系统', osVersion: '系统版本', arch: '架构', java: 'Java',
  workspace: '工作区', executionNodeId: '执行节点', repositoryBindingId: '仓库绑定', bindingVersion: '绑定版本' };

function comparable(task: Task, item: Evidence) {
  const environment = item.environment;
  return typeof item.id === 'string' && !!item.id.trim()
    && task.evidence?.filter(original => original.id === item.id).length === 1
    && !task.invalidatedEvidence?.includes(item.id) && !item.handoffRestricted
    && typeof item.version === 'string' && !!item.version.trim() && item.version === item.resultVersion
    && Number.isInteger(item.exitCode) && item.exitCode! >= 0
    && item.status === (item.exitCode === 0 ? 'PASSED' : 'FAILED') && typeof item.output === 'string'
    && typeof item.executionNodeId === 'string' && !!item.executionNodeId.trim()
    && typeof item.repositoryBindingId === 'string' && !!item.repositoryBindingId.trim()
    && Number.isInteger(item.bindingVersion) && item.bindingVersion! > 0
    && !!instantKey(item.createdAt) && !!environment && Object.keys(environment).length === environmentFields.length
    && environmentFields.every(key => typeof environment[key] === 'string' && !!environment[key]!.trim());
}

function outcome(check: Evidence, originals: Evidence[], baselineVersion: string) {
  const failures = originals.filter(item => item.status === 'FAILED').length;
  if (failures > 0 && failures < originals.length) return 'BASELINE_UNSTABLE';
  const passed = check.status === 'PASSED';
  if (check.version === baselineVersion && passed !== (failures === 0)) return 'SUSPECTED_FLAKY';
  if (passed) return failures === 0 ? 'BOTH_PASSED' : 'PASSED_AFTER_FAILURE';
  if (failures === 0) return 'POSSIBLE_REGRESSION';
  if (originals.some(item => item.exitCode !== check.exitCode || item.output !== check.output)) return 'DIFFERENT_FAILURE';
  return check.output!.trim() ? 'REPEATED_FAILURE' : 'UNKNOWN';
}

function baselineReceipts(task: Task, check: Evidence, comparison: BaselineCheckComparison) {
  const items = task.evidence || [];
  const commands = task.contract?.commands || [];
  if (!comparable(task, check) || check.stage !== 'verify' || !['VERIFICATION', 'REPRODUCTION'].includes(check.kind || '')
    || !check.command || !commands.includes(check.command) || comparison.command !== check.command
    || comparison.version !== check.version || typeof comparison.baselineVersion !== 'string'
    || comparison.baselineVersion !== (task.baselineVersion || '')
    || !Object.hasOwn(conclusions, comparison.result) || !Array.isArray(comparison.baselineEvidenceIds)
    || !Array.isArray(comparison.environmentChanges)) return;
  const originals = items.filter(item => item.kind === 'BASELINE' && item.command === check.command);
  if (!originals.length) {
    if (comparison.result === 'BASELINE_MISSING' && !comparison.baselineEvidenceIds.length && !comparison.environmentChanges.length) return [];
    return;
  }
  if (!comparison.baselineVersion || originals.length !== commands.filter(command => command === check.command).length
    || originals.length !== comparison.baselineEvidenceIds.length) return;
  const changes = new Set<string>();
  for (const [index, original] of originals.entries()) {
    if (original.id !== comparison.baselineEvidenceIds[index] || !comparable(task, original)
      || original.stage !== 'baseline' || original.version !== comparison.baselineVersion || !comparableEvidenceExecutions(check, original)
      || instantKey(original.createdAt) >= instantKey(check.createdAt) || items.indexOf(original) >= items.indexOf(check)) return;
    for (const field of nodeFields) if (original[field] !== check[field]) changes.add(field);
    for (const field of environmentFields) if (original.environment![field] !== check.environment![field]) changes.add(field);
  }
  if (comparison.environmentChanges.length !== changes.size || !comparison.environmentChanges.every(field => changes.has(field))
    || new Set(comparison.environmentChanges).size !== comparison.environmentChanges.length) return;
  const expected = changes.size ? 'ENVIRONMENT_CHANGED' : outcome(check, originals, comparison.baselineVersion);
  return comparison.result === expected ? originals : undefined;
}

export function BaselineComparison({ task, check }: { task: Task; check: Evidence }) {
  const timeline = task.verificationTimeline;
  if (!timeline || !('comparisons' in timeline)) return null;
  const comparisons = Array.isArray(timeline.comparisons) ? timeline.comparisons.filter(item => item?.evidenceId === check.id) : [];
  const [comparison] = comparisons;
  const originals = timeline.schemaVersion === 1 && timeline.taskId === task.id && comparisons.length === 1
    ? baselineReceipts(task, check, comparison) : undefined;
  return <section className="verification-timeline" aria-label="基线对照">
    <p><strong>{originals ? conclusions[comparison.result] : '归因待核对'}</strong></p>
    {originals && <>
      <p>基线 <code>{shortHash(comparison.baselineVersion)}</code> → 本次 <code>{shortHash(comparison.version)}</code></p>
      <p>对照限于原命令和记录的环境信息，依赖与测试数据仍需核对。</p>
      {originals.map(original => <details key={original.id}>
        <summary>基线 {original.status === 'PASSED' ? '通过' : '失败'} · <code>{original.command}</code></summary>
        <p>回执编号 <code>{original.id}</code></p>
        <p>检查时间 <code>{original.createdAt}</code></p>
        <p>{original.environment!.os} {original.environment!.osVersion} · {original.environment!.arch} · Java {original.environment!.java}</p>
        {comparison.environmentChanges.map(field => {
          const before = nodeFields.includes(field as typeof nodeFields[number]) ? original[field as typeof nodeFields[number]]
            : original.environment![field as typeof environmentFields[number]];
          const after = nodeFields.includes(field as typeof nodeFields[number]) ? check[field as typeof nodeFields[number]]
            : check.environment![field as typeof environmentFields[number]];
          return <p key={field}>{fieldNames[field]} {before} → {after}</p>;
        })}
        <pre>{original.output || '该检查没有文本输出。'}</pre>
      </details>)}
    </>}
  </section>;
}
