import { useEffect, useRef, useState } from 'react';
import { AlertTriangle, Check, Eye, FileCode2, RefreshCw, SkipForward, X } from 'lucide-react';
import { api, currentConnection } from './api';
import { Badge, Empty, SectionHeading, shortHash } from './ui';
import './repository-integration-queue.css';

type JsonObject = Record<string, unknown>;
type ChangedPath = { path: string; beforeExists: boolean; afterExists: boolean };
type QueueCandidate = {
  id: string; queuePosition: number; queueKey: string; repositoryBindingId: string; taskId: string;
  state: string; reason?: string; changedPaths: ChangedPath[]; targetSnapshot?: JsonObject; sourcePath?: string;
  adoptedPaths?: string[]; recoveryBindings?: RecoveryBinding[];
};
type RecoveryBinding = { id: string; name: string; path: string; version: number };
type BlockingCandidate = QueueCandidate & { recoveryBindings: RecoveryBinding[] };
type QueuePage = { queueKey: string; bindingId: string; candidates: QueueCandidate[]; blockingCandidates: BlockingCandidate[]; recoveryBindings: RecoveryBinding[]; hasMore: boolean; total: number; nextPosition: number };
type EvidenceScope = {
  originalAcceptanceVersion: string; targetVersion: string; predecessorAttemptCount: number;
  combinationChanged: boolean; originalVerificationAppliesToCurrentCombination: boolean;
  originalReviewAppliesToCurrentCombination: boolean; revalidation: string;
};
type SemanticWarning = {
  kind: string; resource: string; manifestPath: string; lockfilePath: string;
  manifestSpec: string; lockfileSpec: string; reason: string;
};
type SemanticCoverage = {
  status: string; checkedPairs: number; issues: { path: string; status: string; reason: string }[];
};
type QueuePreview = {
  candidate: QueueCandidate; state: string; reason?: string; conflicts: { path: string; reason: string }[];
  currentTarget?: JsonObject; canAdopt: boolean; blockerCandidateId?: string; codeBlockAdoption?: string;
  fileConflicts?: { path: string; reason: string }[]; adoptablePaths?: string[];
  predecessorAttemptIds?: string[]; selectionDigest?: string; evidenceScope?: EvidenceScope;
  semanticWarnings?: SemanticWarning[]; semanticCoverage?: SemanticCoverage;
};
type FileContent = { exists: boolean; sha256: string; bytes: number; format: 'UTF8_TEXT' | 'BINARY' | 'TOO_LARGE' | 'ABSENT'; text?: string };
type FilePreview = { candidateId: string; path: string; before: FileContent; after: FileContent };
type ReconciliationPreview = {
  candidateId: string; state: 'ADOPTION_UNKNOWN'; resolution: 'CLOSE_REMAINING_WITHOUT_WRITING'; binding: RecoveryBinding; currentTarget: JsonObject;
  attempt: { id: string; candidateId: string; state: string; paths: string[]; attemptedPaths: string[]; writtenPaths: string[] };
};

const stateLabels: Record<string, string> = {
  PENDING: '待核对', READY: '可采纳', ADOPTING: '采纳中', ADOPTED: '已采纳', PARTIALLY_ADOPTED: '部分采纳',
  SKIPPED: '已跳过', STALE: '已过期', BLOCKED: '已阻塞', ADOPTION_UNKNOWN: '采纳结果待核对', NO_CHANGES: '没有文件变化',
};
const reasonLabels: Record<string, string> = {
  SOURCE_BASELINE_UNAVAILABLE: '缺少可核对的源基线。', TARGET_CHANGED_BEFORE_REGISTRATION: '登记前目标仓库已经变化。',
  REQUIRED_CHECKPOINT_MISSING: '缺少任务开始或结束检查点。', REQUIRED_CHECKPOINT_INCOMPLETE: '任务检查点不完整。',
  NO_CHANGES: '任务没有可采纳的文件变化。', QUEUE_PREDECESSOR_PENDING: '请先处理队列中的前序候选。',
  TARGET_UNAVAILABLE: '原仓库当前不可用，请核对目录与仓库绑定。', SOURCE_IDENTITY_UNAVAILABLE: '任务缺少可核对的原目录身份。',
  SOURCE_IDENTITY_CHANGED: '原项目目录或仓库身份已经变化。', CHECKPOINT_UNAVAILABLE: '任务文件检查点当前不可用。',
  RESULT_VERSION_MISMATCH: '成果检查点与已验收的执行版本不一致。', TARGET_OR_AUTHORIZATION_CHANGED: '目标仓库或原执行授权已变化。',
  ADOPTION_INTERRUPTED: '采纳写入或结果保存中断，需要人工核对原现场。', CORE_RESTARTED_DURING_ADOPTION: '核心在采纳期间重启，需要人工核对原现场。',
  UNKNOWN_EFFECTS_RECONCILED: '已人工核对未知写入，剩余成果已关闭。',
};

function object(value: unknown): JsonObject {
  return value && typeof value === 'object' && !Array.isArray(value) ? value as JsonObject : {};
}
function text(value: unknown) { return typeof value === 'string' ? value : ''; }
function sourceVersion(value: unknown) { return text(object(object(value).source).version); }
function statusLabel(state: string) { return stateLabels[state] || state; }
function badgeState(state: string) { return ({ ADOPTION_UNKNOWN: 'UNKNOWN', ADOPTING: 'RUNNING', ADOPTED: 'COMPLETED' } as Record<string, string>)[state] || state; }
function reasonLabel(reason: string) { return Object.hasOwn(reasonLabels, reason) ? reasonLabels[reason] : reason; }
function validCandidate(value: QueueCandidate): boolean {
  return !!value && typeof value.id === 'string' && !!value.id && Number.isSafeInteger(value.queuePosition) && value.queuePosition > 0
    && typeof value.queueKey === 'string' && !!value.queueKey && typeof value.repositoryBindingId === 'string'
    && typeof value.taskId === 'string' && !!value.taskId && Object.hasOwn(stateLabels, value.state)
    && (value.reason === undefined || typeof value.reason === 'string') && Array.isArray(value.changedPaths) && value.changedPaths.length <= 100
    && value.changedPaths.every(item => item && typeof item.path === 'string' && !!item.path && typeof item.beforeExists === 'boolean' && typeof item.afterExists === 'boolean')
    && new Set(value.changedPaths.map(item => item.path)).size === value.changedPaths.length
    && (value.adoptedPaths === undefined || Array.isArray(value.adoptedPaths) && value.adoptedPaths.every(path => typeof path === 'string'))
    && (value.recoveryBindings === undefined || Array.isArray(value.recoveryBindings) && value.recoveryBindings.length <= 100
      && value.recoveryBindings.every(validRecoveryBinding) && new Set(value.recoveryBindings.map(item => item.id)).size === value.recoveryBindings.length);
}
function validRecoveryBinding(value: RecoveryBinding): boolean {
  return !!value && typeof value.id === 'string' && !!value.id && typeof value.name === 'string' && !!value.name
    && typeof value.path === 'string' && !!value.path && Number.isSafeInteger(value.version) && value.version > 0;
}
function validatePage(value: QueuePage, bindingId: string, after: number, expectedQueueKey?: string): QueuePage {
  if (!value || typeof value.queueKey !== 'string' || value.bindingId !== bindingId || expectedQueueKey !== undefined && value.queueKey !== expectedQueueKey
    || typeof value.hasMore !== 'boolean' || !Number.isSafeInteger(value.total) || value.total < 0
    || !Number.isSafeInteger(value.nextPosition) || value.nextPosition < after
    || !Array.isArray(value.candidates) || value.candidates.length > 100 || value.total < value.candidates.length
    || !Array.isArray(value.blockingCandidates) || value.blockingCandidates.length > 100
    || value.blockingCandidates.some(item => !validCandidate(item) || !Array.isArray(item.recoveryBindings)
      || item.recoveryBindings.some(binding => !validRecoveryBinding(binding)))
    || new Set(value.blockingCandidates.map(item => item.id)).size !== value.blockingCandidates.length
    || !Array.isArray(value.recoveryBindings) || value.recoveryBindings.length > 100
    || value.recoveryBindings.some(item => !validRecoveryBinding(item))
    || new Set(value.recoveryBindings.map(item => item.id)).size !== value.recoveryBindings.length
    || value.candidates.some(item => !validCandidate(item) || item.queueKey !== value.queueKey)
    || new Set(value.candidates.map(item => item.id)).size !== value.candidates.length
    || new Set(value.candidates.map(item => item.queuePosition)).size !== value.candidates.length
    || value.candidates.some(item => item.queuePosition <= after)
    || value.hasMore && !value.candidates.length) throw new Error('仓库整合队列响应格式无效，请刷新后重试。');
  const candidates = [...value.candidates].sort((left, right) => left.queuePosition - right.queuePosition);
  if (value.nextPosition !== (candidates.at(-1)?.queuePosition ?? after)) throw new Error('仓库整合队列分页位置无效，请刷新后重试。');
  return { ...value, candidates };
}
function validatePreview(value: QueuePreview, selected: QueueCandidate): QueuePreview {
  if (!value || !validCandidate(value.candidate) || value.candidate.id !== selected.id || value.candidate.taskId !== selected.taskId
    || value.candidate.queueKey !== selected.queueKey || value.candidate.queuePosition !== selected.queuePosition
    || value.candidate.repositoryBindingId !== selected.repositoryBindingId || !Object.hasOwn(stateLabels, value.state)
    || typeof value.canAdopt !== 'boolean' || !Array.isArray(value.conflicts)
    || value.conflicts.some(item => !item || typeof item.path !== 'string' || typeof item.reason !== 'string')
    || value.blockerCandidateId !== undefined && typeof value.blockerCandidateId !== 'string'
    || value.reason !== undefined && typeof value.reason !== 'string'
    || value.fileConflicts !== undefined && (!Array.isArray(value.fileConflicts)
      || value.fileConflicts.some(item => !item || typeof item.path !== 'string' || typeof item.reason !== 'string'
        || !value.candidate.changedPaths.some(change => change.path === item.path))
      || new Set(value.fileConflicts.map(item => item.path)).size !== value.fileConflicts.length)
    || value.adoptablePaths !== undefined && (!Array.isArray(value.adoptablePaths)
      || value.adoptablePaths.some(path => typeof path !== 'string' || !value.candidate.changedPaths.some(change => change.path === path)
        || value.fileConflicts?.some(item => item.path === path))
      || new Set(value.adoptablePaths).size !== value.adoptablePaths.length)
    || value.predecessorAttemptIds !== undefined && (!Array.isArray(value.predecessorAttemptIds)
      || value.predecessorAttemptIds.some(item => typeof item !== 'string' || !item))
    || value.selectionDigest !== undefined && typeof value.selectionDigest !== 'string'
    || value.semanticWarnings !== undefined && (!Array.isArray(value.semanticWarnings)
      || value.semanticWarnings.some(item => !item || typeof item.resource !== 'string' || typeof item.reason !== 'string'))
    || value.canAdopt && (value.state !== 'READY' || !['PENDING', 'READY', 'PARTIALLY_ADOPTED'].includes(value.candidate.state)
      || !!value.blockerCandidateId || value.conflicts.length > 0 || value.candidate.changedPaths.length === 0
      || value.adoptablePaths !== undefined && value.adoptablePaths.length === 0
      || !/^[0-9a-f]{64}$/.test(sourceVersion(value.candidate.targetSnapshot))
      || !/^[0-9a-f]{64}$/.test(sourceVersion(value.currentTarget)))) throw new Error('整合候选预览与所选队列项不一致，请刷新后重试。');
  return value;
}
function changedTarget(expected: unknown, current: unknown) {
  const left = object(object(expected).source), right = object(object(current).source);
  return Object.keys(left).length > 0 && Object.keys(right).length > 0
    && [...new Set([...Object.keys(left), ...Object.keys(right)])].some(key => left[key] !== right[key]);
}
function validFileContent(value: FileContent) {
  if (!value || typeof value.exists !== 'boolean' || typeof value.sha256 !== 'string' || !Number.isSafeInteger(value.bytes) || value.bytes < 0) return false;
  if (!value.exists) return value.format === 'ABSENT' && value.sha256 === '' && value.bytes === 0;
  return /^[0-9a-f]{64}$/.test(value.sha256) && (value.format === 'BINARY' || value.format === 'TOO_LARGE'
    || value.format === 'UTF8_TEXT' && value.bytes <= 65_536 && typeof value.text === 'string' && new TextEncoder().encode(value.text).length === value.bytes);
}
function validReconciliation(value: ReconciliationPreview, candidateId: string) {
  const source = object(object(value?.currentTarget).source), attempt = value?.attempt;
  const paths = (list: unknown): list is string[] => Array.isArray(list) && list.length <= 100
    && list.every(path => typeof path === 'string' && !!path) && new Set(list).size === list.length;
  return !!value && value.candidateId === candidateId && value.state === 'ADOPTION_UNKNOWN' && value.resolution === 'CLOSE_REMAINING_WITHOUT_WRITING'
    && validRecoveryBinding(value.binding)
    && !!text(object(value.currentTarget).sourcePath) && /^[0-9a-f]{64}$/.test(text(source.version))
    && typeof source.head === 'string' && typeof source.branch === 'string' && typeof source.index === 'string'
    && !!attempt && typeof attempt.id === 'string' && !!attempt.id && attempt.candidateId === candidateId && attempt.state === 'UNKNOWN'
    && paths(attempt.paths) && paths(attempt.attemptedPaths) && paths(attempt.writtenPaths)
    && attempt.attemptedPaths.every(path => attempt.paths.includes(path)) && attempt.writtenPaths.every(path => attempt.attemptedPaths.includes(path));
}

export function RepositoryIntegrationQueue({ taskId, bindingId, connected, onNotice }: {
  taskId: string; bindingId: string; connected: boolean; onNotice: (message: string, error?: boolean) => void;
}) {
  const [candidates, setCandidates] = useState<QueueCandidate[]>([]);
  const [blockingCandidates, setBlockingCandidates] = useState<QueueCandidate[]>([]);
  const [recoveryBindings, setRecoveryBindings] = useState<RecoveryBinding[]>([]);
  const [recoveryBindingId, setRecoveryBindingId] = useState(bindingId);
  const [pagination, setPagination] = useState<QueuePage | null>(null);
  const [selectedId, setSelectedId] = useState('');
  const [preview, setPreview] = useState<QueuePreview | null>(null);
  const [filePreview, setFilePreview] = useState<FilePreview | null>(null);
  const [filePath, setFilePath] = useState('');
  const [reconciliation, setReconciliation] = useState<ReconciliationPreview | null>(null);
  const [filesChecked, setFilesChecked] = useState(false);
  const [reconciliationNote, setReconciliationNote] = useState('');
  const [selectedPaths, setSelectedPaths] = useState<string[]>([]);
  const [reviewConfirmed, setReviewConfirmed] = useState(false);
  const [skipConfirmed, setSkipConfirmed] = useState(false);
  const [skipNote, setSkipNote] = useState('');
  const [loading, setLoading] = useState('');
  const [loaded, setLoaded] = useState(false);
  const [error, setError] = useState('');
  const epoch = useRef(0), controller = useRef<AbortController | null>(null);
  const connection = currentConnection();
  const expectedVersion = sourceVersion(preview?.candidate.targetSnapshot);
  const currentVersion = sourceVersion(preview?.currentTarget);
  const candidateRecoveryBindings = preview?.candidate.recoveryBindings ?? recoveryBindings;
  const targetChanged = !!preview && changedTarget(preview.candidate.targetSnapshot, preview.currentTarget);
  const hasConflicts = !!preview?.conflicts.length || targetChanged;
  const canSelect = !!preview && preview.canAdopt && !preview.blockerCandidateId && !hasConflicts && connected && !loading;
  const adoptablePaths = preview?.adoptablePaths ?? preview?.candidate.changedPaths.map(item => item.path) ?? [];
  const canAdopt = canSelect && selectedPaths.length > 0 && reviewConfirmed && !!expectedVersion;
  const canSkip = !!preview && ['PENDING', 'READY', 'PARTIALLY_ADOPTED', 'STALE', 'BLOCKED'].includes(preview.candidate.state);

  function active(current: number) { return current === epoch.current && connection === currentConnection(); }
  function clearReconciliation() { setReconciliation(null); setFilesChecked(false); setReconciliationNote(''); }
  function clearPreview() { setPreview(null); setFilePreview(null); setFilePath(''); clearReconciliation(); setSelectedPaths([]); setReviewConfirmed(false); setSkipConfirmed(false); setSkipNote(''); }
  function beginRequest() {
    controller.current?.abort(); controller.current = new AbortController(); return ++epoch.current;
  }
  function request<T>(path: string, options: RequestInit = {}) {
    if (connection !== currentConnection()) throw new Error('核心连接已变化，请刷新队列后重新核对。');
    return api<T>(path, { ...options, signal: controller.current?.signal });
  }
  async function loadQueue(current: number, more = false) {
    const after = more ? pagination?.nextPosition ?? 0 : 0;
    const result = validatePage(await request<QueuePage>(`/repository-integration-queue?bindingId=${encodeURIComponent(bindingId)}${after ? `&after=${after}` : ''}`), bindingId, after, more ? pagination?.queueKey : undefined);
    if (!active(current)) return;
    if (more && result.candidates.some(item => candidates.some(old => old.id === item.id || old.queuePosition === item.queuePosition))) throw new Error('仓库整合队列分页内容重复，请刷新后重试。');
    setCandidates(old => more ? [...old, ...result.candidates] : result.candidates); setBlockingCandidates(result.blockingCandidates); setRecoveryBindings(result.recoveryBindings);
    setRecoveryBindingId(old => result.recoveryBindings.some(item => item.id === old) ? old
      : result.recoveryBindings.some(item => item.id === bindingId) ? bindingId : result.recoveryBindings[0]?.id ?? '');
    setPagination(result); setLoaded(true);
  }
  async function refresh(more = false) {
    if (!bindingId || !connected || loading || connection !== currentConnection()) return;
    const current = beginRequest(); clearPreview(); setSelectedId(''); setLoading('loading'); setError('');
    try { await loadQueue(current, more); }
    catch (failure) { if (active(current)) { if (!more) { setCandidates([]); setBlockingCandidates([]); setRecoveryBindings([]); setPagination(null); setLoaded(false); } setError((failure as Error).message); } }
    finally { if (active(current)) setLoading(''); }
  }
  useEffect(() => {
    const current = beginRequest(); clearPreview(); setCandidates([]); setBlockingCandidates([]); setRecoveryBindings([]); setRecoveryBindingId(bindingId); setPagination(null); setSelectedId(''); setLoaded(false); setError('');
    if (bindingId && connected) {
      setLoading('loading');
      loadQueue(current).catch(failure => { if (active(current)) setError((failure as Error).message); })
        .finally(() => { if (active(current)) setLoading(''); });
    } else setLoading('');
    return () => { ++epoch.current; controller.current?.abort(); };
  }, [taskId, bindingId, connected, connection]);

  async function inspect(candidate: QueueCandidate) {
    if (!connected || loading || connection !== currentConnection()) return;
    const current = beginRequest(); clearPreview(); setSelectedId(candidate.id); setError(''); setLoading('preview');
    try {
      const value = validatePreview(await request<QueuePreview>(`/repository-integration-queue/${encodeURIComponent(candidate.id)}/preview`), candidate);
      if (!active(current)) return;
      const bindings = value.candidate.recoveryBindings ?? recoveryBindings;
      setRecoveryBindingId(bindings.some(item => item.id === bindingId) ? bindingId : bindings[0]?.id ?? '');
      setPreview(value); setSelectedPaths(value.adoptablePaths ?? value.candidate.changedPaths.map(item => item.path));
    } catch (failure) { if (active(current)) setError((failure as Error).message); }
    finally { if (active(current)) setLoading(''); }
  }
  async function adopt() {
    if (!preview || !canAdopt || connection !== currentConnection()) return;
    const current = beginRequest(), id = preview.candidate.id, paths = [...selectedPaths];
    setLoading('adopt'); setError('');
    try {
      const result = await request<{ candidate: QueueCandidate; state: string }>(`/repository-integration-queue/${encodeURIComponent(id)}/adopt`, {
        method: 'POST', body: JSON.stringify({ expectedTargetVersion: expectedVersion, paths, confirmReview: true }),
      });
      if (!active(current)) return;
      if (!result || !validCandidate(result.candidate) || result.candidate.id !== id || result.candidate.state !== result.state
        || !['ADOPTED', 'PARTIALLY_ADOPTED'].includes(result.state)) throw new Error('采纳回执与原候选不一致。');
      clearPreview(); setSelectedId('');
      onNotice(result?.candidate?.state === 'PARTIALLY_ADOPTED' ? '所选文件已采纳，剩余文件继续保留在队首；请重新验证并独立审查。' : '候选已采纳到原项目，请重新运行验证和独立审查。');
      await loadQueue(current);
    } catch (failure) {
      if (active(current)) { clearPreview(); setError(`${(failure as Error).message} 请刷新队列并核对实际采纳结果后继续。`); }
    } finally { if (active(current)) setLoading(''); }
  }
  async function inspectFile(path: string) {
    if (!preview || loading || !connected || connection !== currentConnection()) return;
    const current = beginRequest(), candidateId = preview.candidate.id;
    setFilePath(path); setFilePreview(null); setReviewConfirmed(false); setLoading('file'); setError('');
    try {
      const value = await request<FilePreview>(`/repository-integration-queue/${encodeURIComponent(candidateId)}/files?path=${encodeURIComponent(path)}`);
      if (!active(current)) return;
      if (!value || value.candidateId !== candidateId || value.path !== path || !validFileContent(value.before) || !validFileContent(value.after)) throw new Error('文件预览与所选整合候选不一致，请重新读取。');
      setFilePreview(value);
    } catch (failure) { if (active(current)) setError((failure as Error).message); }
    finally { if (active(current)) setLoading(''); }
  }
  async function skip() {
    if (!preview || !canSkip || !skipConfirmed || !skipNote.trim() || loading || !connected || connection !== currentConnection()) return;
    const current = beginRequest(), id = preview.candidate.id, note = skipNote.trim(); setLoading('skip'); setError('');
    try {
      const result = await request<QueueCandidate>(`/repository-integration-queue/${encodeURIComponent(id)}/skip`, { method: 'POST', body: JSON.stringify({ note }) });
      if (!active(current)) return;
      if (!validCandidate(result) || result.id !== id || result.state !== 'SKIPPED') throw new Error('跳过回执与原候选不一致。');
      clearPreview(); setSelectedId(''); onNotice('已跳过该整合候选。'); await loadQueue(current);
    } catch (failure) { if (active(current)) { clearPreview(); setError(`${(failure as Error).message} 请刷新队列后核对候选状态。`); } }
    finally { if (active(current)) setLoading(''); }
  }
  async function readReconciliation(selectedBindingId = recoveryBindingId) {
    if (!preview || preview.candidate.state !== 'ADOPTION_UNKNOWN' || loading || !connected || connection !== currentConnection()) return;
    const current = beginRequest(), id = preview.candidate.id; clearReconciliation(); setError(''); setLoading('reconciliation-preview');
    try {
      const value = await request<ReconciliationPreview>(`/repository-integration-queue/${encodeURIComponent(id)}/reconciliation-preview?bindingId=${encodeURIComponent(selectedBindingId)}`);
      if (!active(current)) return;
      if (!validReconciliation(value, id) || value.binding.id !== selectedBindingId) throw new Error('现场核对预览与原未知采纳尝试不一致，或所选仓库绑定已变化，请重新读取。');
      setReconciliation(value);
    } catch (failure) { if (active(current)) setError((failure as Error).message); }
    finally { if (active(current)) setLoading(''); }
  }
  async function reconcile() {
    if (!preview || !reconciliation || !filesChecked || !reconciliationNote.trim() || loading || !connected || connection !== currentConnection()) return;
    const current = beginRequest(), id = preview.candidate.id;
    const body = { bindingId: reconciliation.binding.id, expectedBindingVersion: reconciliation.binding.version,
      expectedAttemptId: reconciliation.attempt.id, expectedTargetSnapshot: reconciliation.currentTarget, filesChecked: true, note: reconciliationNote.trim() };
    setError(''); setLoading('reconcile');
    try {
      const result = await request<{ candidate: QueueCandidate; state: string; filesWritten: boolean }>(`/repository-integration-queue/${encodeURIComponent(id)}/reconcile`, { method: 'POST', body: JSON.stringify(body) });
      if (!active(current)) return;
      if (!result || !validCandidate(result.candidate) || result.candidate.id !== id || result.state !== 'SKIPPED'
        || result.candidate.state !== 'SKIPPED' || result.filesWritten !== false) throw new Error('现场核对回执与原未知候选不一致。');
      clearPreview(); setSelectedId(''); onNotice('核对已记录，未知尝试及剩余成果已关闭；请验证原项目的最终内容并独立审查。'); await loadQueue(current);
    } catch (failure) { if (active(current)) { clearReconciliation(); setError(`${(failure as Error).message} 请重新读取现场并核对后继续。`); } }
    finally { if (active(current)) setLoading(''); }
  }

  const reason = preview?.reason || preview?.candidate.reason;
  return <section className="card integration-panel" aria-label="仓库整合队列" aria-busy={!!loading}>
    <SectionHeading title="仓库整合队列" subtitle={bindingId ? `绑定 ${shortHash(bindingId)} · 依次核对并采纳同仓库成果` : '尚未选择仓库绑定'}
      action={<button className="button secondary small" disabled={!!loading || !bindingId || !connected} onClick={() => void refresh()}><RefreshCw size={14} className={loading === 'loading' ? 'spin' : ''} />刷新队列</button>} />
    <p className="integration-intro">每项可选择部分文件采纳到原项目。采纳后的组合版本需要重新运行验证和独立审查，当前任务的通过记录仅对应原任务现场。</p>
    {error && <div className="form-error" role="alert">{error}</div>}
    {!connected ? <Empty icon={<AlertTriangle size={27} />} title="核心连接不可用" description="恢复连接后重新读取队列，并核对原项目的采纳结果。" />
      : !bindingId ? <Empty icon={<FileCode2 size={27} />} title="尚未绑定仓库" description="选择有效的仓库绑定后，才能读取整合候选。" />
        : loading === 'loading' && !loaded ? <div className="loading-content" role="status">正在读取整合队列…</div>
          : loaded && !candidates.length && !blockingCandidates.length ? <Empty icon={<Check size={27} />} title="整合队列为空" description="已验收任务的成果会在这里等待核对。" />
            : (candidates.length > 0 || blockingCandidates.length > 0) && <>
            {!!blockingCandidates.length && <section className="integration-blocking" aria-label="阻塞当前仓库的未决候选">
              <h4>其他仓库的未决采纳</h4><p className="muted-text">这些记录会阻止当前仓库写入。打开候选可查看原尝试，并选择可用绑定进行人工核对。</p>
              <div className="integration-blocking-list">{blockingCandidates.map(candidate => <button key={candidate.id} type="button" className="checkpoint-choice" disabled={!!loading}
                onClick={() => void inspect(candidate)}><span className="checkpoint-choice-title"><FileCode2 size={16} /><b>候选 #{candidate.queuePosition} · {candidate.taskId === taskId ? '当前任务' : '其他任务'}</b><Badge state={badgeState(candidate.state)}>{statusLabel(candidate.state)}</Badge></span>
                <span className="checkpoint-choice-details"><code>{candidate.id}</code><span>{candidate.changedPaths.length} 个剩余文件</span></span><span className="checkpoint-choice-details">打开并核对此候选</span></button>)}</div>
            </section>}
            <div className="integration-grid">
              <section className="card integration-list" aria-label="整合候选列表">
                <p className="integration-count">已读取 {candidates.length} / {pagination?.total ?? candidates.length} 项</p>
                {candidates.map(candidate => <button key={candidate.id} type="button" className={`checkpoint-choice${selectedId === candidate.id ? ' selected' : ''}`} aria-pressed={selectedId === candidate.id} disabled={!!loading} onClick={() => void inspect(candidate)}>
                  <span className="checkpoint-choice-title"><FileCode2 size={16} /><b>#{candidate.queuePosition} · {candidate.taskId === taskId ? '当前任务候选' : '任务候选'}</b><Badge state={badgeState(candidate.state)}>{statusLabel(candidate.state)}</Badge></span>
                  <span className="checkpoint-choice-details"><code>{candidate.id}</code><span>{candidate.changedPaths.length} 个待采纳文件</span></span>
                  {candidate.repositoryBindingId !== bindingId && <span className="checkpoint-choice-details">来自同仓库其他绑定</span>}
                  {candidate.reason && <span className="checkpoint-choice-details">{reasonLabel(candidate.reason)}</span>}
                </button>)}
                {pagination?.hasMore && <button className="button secondary small integration-more" disabled={!!loading} onClick={() => void refresh(true)}>读取后续候选</button>}
              </section>
              <section className="card integration-preview" aria-label="整合候选预览">
                {!preview ? <Empty icon={<Eye size={27} />} title="选择候选查看预览" description="预览会列出变化文件、阻塞原因、冲突和目标版本变化。" /> : <>
                  <div className="section-heading"><div><h3>候选 #{preview.candidate.queuePosition}</h3><p>{statusLabel(preview.state)} · 任务 <code>{preview.candidate.taskId}</code></p></div><Badge state={badgeState(preview.state)}>{statusLabel(preview.state)}</Badge></div>
                  <p className="muted-text">目标版本：记录 <code>{shortHash(expectedVersion)}</code> · 当前 <code>{shortHash(currentVersion)}</code></p>
                  {preview.evidenceScope && <p className="muted-text">原验收版本 <code>{shortHash(preview.evidenceScope.originalAcceptanceVersion)}</code>{preview.evidenceScope.predecessorAttemptCount > 0 ? ` · 已核实 ${preview.evidenceScope.predecessorAttemptCount} 项前序整合` : ''} · 原验证与独立审查不自动适用于新组合</p>}
                  {!!preview.semanticWarnings?.length && <div className="checkpoint-conflicts" role="alert"><h4>跨文件语义预警 · {preview.semanticWarnings.length}</h4>{preview.semanticWarnings.map((item, index) => <p key={`${item.resource}-${index}`}><code>{item.resource}</code><span>{item.reason}</span></p>)}</div>}
                  {preview.semanticCoverage?.status === 'INSUFFICIENT_COVERAGE' && <div className="info-banner" role="status"><AlertTriangle size={17} /><span>部分关联文件未能完成语义核对（{preview.semanticCoverage.issues.map(item => `${item.path}: ${item.reason}`).join('，')}）。</span></div>}
                  {reason && <div className="info-banner"><AlertTriangle size={17} /><span>{reasonLabel(reason)}</span></div>}
                  {preview.blockerCandidateId && <div className="info-banner" role="status"><AlertTriangle size={17} /><span>请先处理前序候选 <code>{preview.blockerCandidateId}</code>，随后刷新队列。</span>
                    {[...blockingCandidates, ...candidates].some(item => item.id === preview.blockerCandidateId) && <button className="button secondary small" disabled={!!loading} onClick={() => {
                      const blocker = [...blockingCandidates, ...candidates].find(item => item.id === preview.blockerCandidateId);
                      if (blocker) void inspect(blocker);
                    }}>打开阻塞候选</button>}</div>}
                  {['ADOPTING', 'ADOPTION_UNKNOWN'].includes(preview.candidate.state) && <div className="info-banner" role="alert"><AlertTriangle size={17} /><span>{preview.candidate.state === 'ADOPTING' ? '采纳仍在执行，请稍后刷新队列。' : '写入可能已部分完成，请先核对原项目、文件与暂存状态，再处理后续候选。'}</span></div>}
                  {preview.candidate.state === 'ADOPTION_UNKNOWN' && <section className="integration-reconciliation" aria-label="核对未知采纳"><h4>核对原现场</h4><p className="muted-text">选择仍可访问的仓库绑定后读取原目录与写入记录。核对只关闭未知尝试和剩余成果，不会补写文件；已发生的部分写入保留在原目录。</p>
                    <label className="field integration-recovery-binding"><span>用于核对的仓库绑定</span><select aria-label="核对仓库绑定" value={recoveryBindingId} disabled={!!loading || !candidateRecoveryBindings.length} onChange={event => { const next = event.target.value; setRecoveryBindingId(next); clearReconciliation(); void readReconciliation(next); }}>
                      {candidateRecoveryBindings.map(item => <option key={item.id} value={item.id}>{item.name} · {item.path}</option>)}
                    </select></label>
                    {!candidateRecoveryBindings.length && <p className="muted-text">当前没有启用的仓库绑定。请前往资源设置，为该候选的原项目建立指向移动后目录的绑定，再刷新队列。核对时仍会检查是否为原物理仓库。</p>}
                    <button className="button secondary small" disabled={!!loading || !recoveryBindingId || !candidateRecoveryBindings.some(item => item.id === recoveryBindingId)} onClick={() => void readReconciliation()}><RefreshCw size={14} />读取当前现场</button>{reconciliation && <>
                    <dl className="integration-target"><dt>核对绑定</dt><dd><code>{reconciliation.binding.name}</code></dd><dt>绑定目录</dt><dd><code>{reconciliation.binding.path}</code></dd><dt>绑定版本</dt><dd><code>{reconciliation.binding.version}</code></dd><dt>实际目录</dt><dd><code>{text(reconciliation.currentTarget.sourcePath)}</code></dd><dt>HEAD / 分支</dt><dd><code>{text(object(reconciliation.currentTarget.source).head)}</code> / {text(object(reconciliation.currentTarget.source).branch) || '分离 HEAD'}</dd><dt>暂存区摘要</dt><dd><code>{text(object(reconciliation.currentTarget.source).index)}</code></dd><dt>内容版本</dt><dd><code>{text(object(reconciliation.currentTarget.source).version)}</code></dd><dt>原采纳尝试</dt><dd><code>{reconciliation.attempt.id}</code></dd></dl>
                    <AttemptPaths title="原选中文件" paths={reconciliation.attempt.paths} /><AttemptPaths title="已尝试写入" paths={reconciliation.attempt.attemptedPaths} /><AttemptPaths title="已记录写入" paths={reconciliation.attempt.writtenPaths} />
                    <label className="field"><span>现场核对依据</span><textarea maxLength={2000} value={reconciliationNote} disabled={!!loading} onChange={event => { setReconciliationNote(event.target.value); setFilesChecked(false); }} /></label>
                    <label className="checkbox-card"><input type="checkbox" checked={filesChecked} disabled={!!loading || !reconciliationNote.trim()} onChange={event => setFilesChecked(event.target.checked)} /><span><b>我已核对原项目目录、文件与部分写入效果</b><small>确认保留现场，并关闭这项候选的剩余成果。</small></span></label>
                    <button className="button secondary small" disabled={!!loading || !filesChecked || !reconciliationNote.trim()} onClick={() => void reconcile()}><Check size={14} />{loading === 'reconcile' ? '正在记录核对…' : '核对并关闭剩余成果'}</button>
                  </>}</section>}
                  {!!preview.candidate.adoptedPaths?.length && <p className="muted-text">此前已采纳 {preview.candidate.adoptedPaths.length} 个文件，以下仅列出剩余成果。</p>}
                  <h4>待采纳文件 · {preview.candidate.changedPaths.length}</h4>
                  {preview.candidate.changedPaths.length ? <div className="integration-paths">{preview.candidate.changedPaths.map(item => <div key={item.path} className="integration-path-row"><label className="checkbox-card"><input type="checkbox" checked={selectedPaths.includes(item.path)} disabled={!canSelect || !adoptablePaths.includes(item.path)} onChange={event => { setSelectedPaths(old => event.target.checked ? [...old, item.path] : old.filter(path => path !== item.path)); setReviewConfirmed(false); }} /><code>{item.path}</code><span>{!item.afterExists ? '删除' : !item.beforeExists ? '新增' : '修改'}</span></label><button className="text-button" disabled={!!loading} aria-label={`查看内容 · ${item.path}`} onClick={() => void inspectFile(item.path)}><Eye size={14} />查看内容</button></div>)}</div> : <p className="muted-text">没有可采纳的文件变化。</p>}
                  {!!preview.fileConflicts?.length && <div className="checkpoint-conflicts" role="status"><h4>文件采纳受阻 · {preview.fileConflicts.length}</h4>{preview.fileConflicts.map(item => <p key={item.path}><code>{item.path}</code><span>{item.reason}</span></p>)}<p>可先采纳其余通过预检的文件，受阻文件继续保留在队列。</p></div>}
                  {filePath && <section className="integration-file" aria-label="候选文件内容"><div className="integration-file-heading"><h4><code>{filePath}</code></h4><button className="icon-button" aria-label="关闭文件内容" disabled={!!loading} onClick={() => { setFilePath(''); setFilePreview(null); }}><X size={15} /></button></div>{loading === 'file' ? <p role="status">正在读取文件内容…</p> : filePreview ? <div className="integration-file-grid"><FileSide title="任务开始时" content={filePreview.before} /><FileSide title="任务完成后" content={filePreview.after} /></div> : <p className="muted-text">文件内容读取未完成，请重新选择查看。</p>}</section>}
                  {preview.codeBlockAdoption === 'UNSUPPORTED' && <p className="muted-text">当前版本支持按文件采纳，代码块级采纳暂不可用。</p>}
                  {!!preview.conflicts.length && <div className="checkpoint-conflicts" role="alert"><h4>当前冲突 · {preview.conflicts.length}</h4>{preview.conflicts.map((item, index) => <p key={`${item.path}-${index}`}><code>{item.path}</code><span>{item.reason}</span></p>)}</div>}
                  {targetChanged && <div className="form-error" role="alert">目标仓库的提交、暂存区或工作树已变化，请刷新队列并重新核对。</div>}
                  <label className="checkbox-card integration-confirm"><input type="checkbox" checked={reviewConfirmed} disabled={!canSelect || !selectedPaths.length} onChange={event => setReviewConfirmed(event.target.checked)} /><span><b>确认将所选 {selectedPaths.length} 个文件采纳到原项目</b><small>其余文件保留在队列；采纳后需要重新运行验证和独立审查。</small></span></label>
                  <button className="button primary small" disabled={!canAdopt} onClick={() => void adopt()}><Check size={15} />{loading === 'adopt' ? '正在采纳…' : '采纳选中文件'}</button>
                  {canSkip && <div className="integration-skip"><h4>跳过剩余成果</h4><p className="muted-text">跳过会保留原因，已采纳的文件保留当前状态。</p><textarea aria-label="跳过原因" maxLength={2000} value={skipNote} disabled={!!loading} onChange={event => { setSkipNote(event.target.value); setSkipConfirmed(false); }} placeholder="说明为什么跳过此候选的剩余成果" /><label className="checkbox-card"><input type="checkbox" checked={skipConfirmed} disabled={!!loading || !skipNote.trim()} onChange={event => setSkipConfirmed(event.target.checked)} /><span><b>确认跳过此候选的剩余成果</b><small>请先记录足够的跳过原因。</small></span></label><button className="button secondary small" disabled={!!loading || !skipConfirmed || !skipNote.trim()} onClick={() => void skip()}><SkipForward size={15} />{loading === 'skip' ? '正在跳过…' : '确认跳过'}</button></div>}
                </>}
              </section>
            </div>
            </>}
  </section>;
}

function FileSide({ title, content }: { title: string; content: FileContent }) {
  return <section aria-label={title}><h5>{title}</h5><p className="muted-text">{content.bytes} 字节 · SHA-256 <code>{content.sha256 || '无文件'}</code></p>{content.format === 'UTF8_TEXT' ? <>{content.bytes === 0 && <p className="muted-text">空文件。</p>}<pre tabIndex={0}>{content.text}</pre></> : <p className="muted-text">{content.format === 'ABSENT' ? '此时文件不存在。' : content.format === 'TOO_LARGE' ? '文件超过 64 KiB，显示大小和摘要。' : '二进制文件，显示大小和摘要。'}</p>}</section>;
}

function AttemptPaths({ title, paths }: { title: string; paths: string[] }) {
  return <section className="integration-attempt-paths" aria-label={title}><h5>{title} · {paths.length}</h5>{paths.length ? <ul>{paths.map(path => <li key={path}><code>{path}</code></li>)}</ul> : <p className="muted-text">没有已记录的文件。</p>}</section>;
}
