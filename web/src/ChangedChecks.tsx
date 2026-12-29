import type { ChangedCheck, Evidence, Task } from './types';
import { SectionHeading, shortHash } from './ui';
import { sameEvidenceExecution } from './VerificationTimeline';

const reasons = { COMMAND: '必要命令', TEST: '测试文件', BUILD: '构建脚本', CONFIG: '检查配置', ASSERTION: '断言变更' };
const digest = (value?: string) => typeof value === 'string' && /^[a-f0-9]{64}$/.test(value);
const count = (value: unknown): value is number => typeof value === 'number' && Number.isSafeInteger(value) && value >= 0;

function validSide(exists: boolean, executable: boolean, hash: string) {
  return typeof exists === 'boolean' && typeof executable === 'boolean' && (exists ? digest(hash) : !executable && hash === '');
}

function validFile(file: ChangedCheck) {
  if (!file || typeof file.path !== 'string' || !file.path.trim() || typeof file.textCompared !== 'boolean'
      || !Array.isArray(file.reasons) || !file.reasons.length || new Set(file.reasons).size !== file.reasons.length
      || !file.reasons.every(key => typeof key === 'string' && Object.hasOwn(reasons, key))) return false;
  if (!validSide(file.beforeExists, file.beforeExecutable, file.beforeSha256)
      || !validSide(file.afterExists, file.afterExecutable, file.afterSha256)) return false;
  if (file.beforeSha256 === file.afterSha256 && file.beforeExecutable === file.afterExecutable) return false;
  if (!file.reasons.includes('ASSERTION')) return file.removedAssertions === undefined && file.addedAssertions === undefined;
  return file.textCompared && count(file.removedAssertions) && count(file.addedAssertions)
    && file.removedAssertions + file.addedAssertions > 0 && (file.beforeExists || !file.removedAssertions)
    && (file.afterExists || !file.addedAssertions);
}

function matchesReview(task: Task, item: Evidence) {
  const changes = item.verificationChanges;
  return changes?.schemaVersion === 1 && item.stage === 'review' && item.independent === true
    && typeof item.id === 'string' && !!item.id.trim() && task.evidence?.filter(entry => entry.id === item.id).length === 1
    && item.exitCode === 0 && item.status === 'PASSED' && !item.handoffRestricted && !task.invalidatedEvidence?.includes(item.id)
    && sameEvidenceExecution(task, item) && digest(changes.version) && digest(changes.baselineVersion)
    && changes.baselineVersion === task.baselineVersion && changes.baselineCheckpointId === task.verificationBaselineCheckpointId
    && typeof changes.baselineCheckpointId === 'string' && !!changes.baselineCheckpointId.trim()
    && typeof changes.reviewCheckpointId === 'string' && !!changes.reviewCheckpointId.trim()
    && changes.reviewCheckpointId !== changes.baselineCheckpointId && changes.version === item.inputVersion
    && changes.version === item.version && changes.version === item.resultVersion && changes.version === task.version
    && task.review?.version === item.version && task.review?.output === item.output
    && count(changes.unscannedFiles) && Array.isArray(changes.files) && changes.files.every(validFile)
    && changes.unscannedFiles >= changes.files.filter(file => !file.textCompared).length
    && new Set(changes.files.map(file => file.path)).size === changes.files.length;
}

function validSuggestion(issue: Record<string, unknown>) {
  const required = ['title', 'severity', 'evidence'];
  if (!issue || typeof issue !== 'object' || typeof issue.severity !== 'string'
      || issue.severity.trim().toLowerCase() !== 'suggestion') return false;
  const size = Object.keys(issue).length;
  if (size === 8) required.push('location', 'reason', 'impact', 'suggestion', 'verification');
  return size === required.length && required.every(key => typeof issue[key] === 'string' && issue[key].trim());
}

function fileOpinions(task: Task, files: ChangedCheck[]) {
  const result = new Map<string, { reason: string; evidence: string }>();
  if (task.review?.status !== 'APPROVED' || typeof task.review.output !== 'string') return;
  try {
    const text = task.review.output.trim().replace(/^```(?:json)?\s*\n([\s\S]*)\n```$/i, '$1');
    const response = JSON.parse(text);
    if (response?.approved !== true || !Array.isArray(response.checkReviews) || response.checkReviews.length !== files.length
        || !Array.isArray(response.issues) || !response.issues.every(validSuggestion)
        || Object.keys(response).some(key => !['approved', 'checkReviews', 'issues', 'summary'].includes(key))
        || ('summary' in response && (typeof response.summary !== 'string' || !response.summary.trim()))) return;
    for (const decision of response.checkReviews) {
      if (decision?.preserved !== true || Object.keys(decision).length !== 4 || typeof decision.path !== 'string'
          || typeof decision.reason !== 'string' || !decision.reason.trim()
          || typeof decision.evidence !== 'string' || !decision.evidence.trim() || result.has(decision.path)) return;
      result.set(decision.path, decision);
    }
    if (files.every(file => result.has(file.path))) return result;
  } catch {
    return;
  }
}

export function ChangedChecks({ task }: { task: Task }) {
  const item = task.evidence?.filter(entry => entry.kind === 'REVIEW').at(-1);
  const changes = item?.verificationChanges;
  if (!item || !changes || (Array.isArray(changes.files) && !changes.files.length && changes.unscannedFiles === 0)) return null;
  if (!matchesReview(task, item)) {
    return <section className="card changed-checks" aria-label="验收检查变更">
      <h3>验收检查变更</h3><p>变更记录与当前审查不符，请核对原始审查证据。</p>
    </section>;
  }
  const opinions = fileOpinions(task, changes.files);
  return <section className="card changed-checks" aria-label="验收检查变更">
    <SectionHeading title="验收检查变更" subtitle={'基线 ' + shortHash(changes.baselineVersion) + ' → 审查版本 ' + shortHash(changes.version)} />
    {!!changes.files.length && !opinions && <p className="check-notice">尚未逐文件确认原检查是否保留，请核对以下变更。</p>}
    {changes.unscannedFiles > 0 && <p className="check-notice">有 {changes.unscannedFiles} 个变更文件无法比对断言文本。</p>}
    {changes.files.map(file => {
      const opinion = opinions?.get(file.path);
      return <article key={file.path}>
        <h4><code>{file.path}</code></h4>
        <p>{file.reasons.map(key => reasons[key]).join(' · ')}
          {!!file.removedAssertions && <strong> · 移除 {file.removedAssertions} 行断言</strong>}
          {!!file.addedAssertions && <span> · 新增 {file.addedAssertions} 行断言</span>}
        </p>
        <p><code title={file.beforeSha256}>{file.beforeExists ? shortHash(file.beforeSha256) : '新增文件'}</code> → <code title={file.afterSha256}>{file.afterExists ? shortHash(file.afterSha256) : '已删除'}</code>
          {file.beforeExecutable !== file.afterExecutable && (file.afterExecutable ? ' · 增加执行权限' : ' · 移除执行权限')}
          {!file.textCompared && ' · 文本未比对'}
        </p>
        {opinion && <><p className="check-opinion">{opinion.reason}</p><p>依据 · {opinion.evidence}</p></>}
      </article>;
    })}
  </section>;
}
