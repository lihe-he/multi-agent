import { useEffect, useRef, useState } from 'react';
import { api, currentConnection, post } from './api';
import { startPagePolling } from './page-polling';
import { readBrowserValue, writeBrowserValue } from './browser-storage';
import { candidatePath, definitionCapabilityNames, isRecord, rejectedDefinitionRequest, requireCandidate, requirePublishedCandidate, requireTrial, requireTrialMcpActions, requireTrialMcpOperationIdentities, requireTrialPreview, requireTrialSamples, trialMcpSelectionMatches, trialPath, trialSupportedCapabilities } from './agent-definition-candidates';
import { forgetPendingDefinitionCandidate, requirePendingDefinitionCandidate } from './DefinitionCandidateCreation';
import type { DefinitionCandidate, DefinitionTrial, DefinitionTrialPreview, TrialBudget, TrialMcpActions, TrialMcpBinding, TrialMcpBudgetLimits, TrialMcpBudgetUsage, TrialSample } from './agent-definition-candidates';
import type { AgentDefinition, Project, Route } from './types';
import { Badge, Field, formatTime, lines, Modal, shortHash } from './ui';
import './agent-definition-candidates.css';

const activeStates = new Set(['QUEUED', 'RUNNING']);
const terminalStates: Record<string, string> = { QUEUED: '已排队', RUNNING: '试运行中', SUCCEEDED: '执行收尾成功', FAILED: '执行失败', UNKNOWN: '结果待核对', CANCELLED: '已取消', PAUSED: '已暂停', BUDGET_EXHAUSTED: '开发额度不足', WAITING_INPUT: '等待处理' };
type PendingTrial = { requestId: string; taskId: string; previewDigest: string };
const budgetValue = (budget: TrialBudget, key: string) => typeof budget[key] === 'number' ? String(budget[key]) : '未提供';
const rememberedTrials = new Map<string, PendingTrial | null>();
const publicationRequests = new Map<string, string>();

function TrialMcpBindingDetails({ binding }: { binding: TrialMcpBinding }) {
  return <><dl><dt>固定服务与工具</dt><dd>{binding.serverName} / {binding.name} · <code>{binding.serverId}</code></dd><dt>动作摘要</dt><dd><code>{binding.actionKey}</code></dd><dt>模型固定别名</dt><dd><code>{binding.alias}</code>（模型参数仅为空对象）</dd><dt>服务身份</dt><dd><code>{binding.identity}</code></dd><dt>配置 / 定义版本</dt><dd>v{binding.configVersion} / <code>{binding.definitionVersion}</code></dd><dt>超时承诺</dt><dd>{binding.timeoutMs} 毫秒</dd></dl><h4>完整固定参数</h4><pre>{JSON.stringify(binding.fixedArguments, null, 2)}</pre><details><summary>原工具参数 Schema</summary><pre>{JSON.stringify(binding.inputSchema, null, 2)}</pre></details></>;
}

function TrialMcpBudgetDetails({ limits, before, after }: { limits: TrialMcpBudgetLimits; before: TrialMcpBudgetUsage; after?: TrialMcpBudgetUsage }) {
  return <dl><dt>根 MCP 调用预算</dt><dd>{before.usedCalls}{after ? ` → ${after.usedCalls}` : ''} / {limits.maxCalls} 次</dd><dt>根累计超时承诺</dt><dd>{before.committedDurationMs}{after ? ` → ${after.committedDurationMs}` : ''} / {limits.maxDurationMs} 毫秒</dd></dl>;
}

function pendingTrialKey(candidateId: string) { return `workbench-definition-trial:${currentConnection().baseUrl}:${candidateId}`; }
function readPendingTrial(candidateId: string): PendingTrial | null {
  if (rememberedTrials.has(pendingTrialKey(candidateId))) return rememberedTrials.get(pendingTrialKey(candidateId)) || null;
  try {
    const value: unknown = JSON.parse(readBrowserValue('sessionStorage', pendingTrialKey(candidateId)) || 'null');
    return isRecord(value) && typeof value.requestId === 'string' && typeof value.taskId === 'string' && typeof value.previewDigest === 'string' ? value as PendingTrial : null;
  } catch { return null; }
}
function storePendingTrial(candidateId: string, pending: PendingTrial | null) {
  rememberedTrials.set(pendingTrialKey(candidateId), pending);
  writeBrowserValue('sessionStorage', pendingTrialKey(candidateId), JSON.stringify(pending));
}
function publicationRequest(candidate: DefinitionCandidate, trial: DefinitionTrial) {
  const key = `workbench-definition-publish:${currentConnection().baseUrl}:${candidate.id}:${trial.id}:${trial.sourceDigest}`;
  const original = publicationRequests.get(key) || readBrowserValue('sessionStorage', key);
  if (original && /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/.test(original)) return original;
  const requestId = crypto.randomUUID(); publicationRequests.set(key, requestId); writeBrowserValue('sessionStorage', key, requestId); return requestId;
}

export function AgentDefinitionCandidateDialog({ candidateId, definitions, projects, routes, connected, onClose, onPublished }: {
  candidateId: string; definitions: AgentDefinition[]; projects: Project[]; routes: Route[]; connected: boolean; onClose: () => void; onPublished: () => Promise<void>;
}) {
  const [candidate, setCandidate] = useState<DefinitionCandidate | null>(null), [samples, setSamples] = useState<TrialSample[]>([]);
  const [history, setHistory] = useState<DefinitionTrial[]>([]), [trialId, setTrialId] = useState(''), [trial, setTrial] = useState<DefinitionTrial | null>(null);
  const [taskId, setTaskId] = useState(''), [permissions, setPermissions] = useState<string[]>(['read']), [scope, setScope] = useState('**'), [maxCalls, setMaxCalls] = useState(1);
  const [preview, setPreview] = useState<DefinitionTrialPreview | null>(null), [confirmedTrial, setConfirmedTrial] = useState(''), [confirmedPublish, setConfirmedPublish] = useState('');
  const [mcpActions, setMcpActions] = useState<TrialMcpActions | null>(null), [mcpActionKeys, setMcpActionKeys] = useState<string[]>([]), [mcpLoading, setMcpLoading] = useState(false);
  const [pendingTrial, setPendingTrial] = useState<PendingTrial | null>(() => readPendingTrial(candidateId)), [publicationPending, setPublicationPending] = useState(false);
  const [cancellationPending, setCancellationPending] = useState('');
  const [revision, setRevision] = useState(0), [busy, setBusy] = useState(false), [loading, setLoading] = useState(true);
  const [error, setError] = useState(''), [trialError, setTrialError] = useState(''), [notice, setNotice] = useState('');
  const alive = useRef(true), inFlight = useRef(false), connection = useRef(currentConnection()), previewRequest = useRef<AbortController | null>(null);
  const mcpActionsRequest = useRef<AbortController | null>(null);
  const trialPublicationBinding = useRef('');
  const activeConnection = currentConnection();
  const currentConnectionValid = () => connection.current === currentConnection();
  const stillCurrent = () => alive.current && currentConnectionValid();
  const currentDefinition = definitions.find(item => item.id === candidate?.definitionId);
  const baseChanged = !!candidate && candidate.state === 'DRAFT' && (currentDefinition?.version || 0) !== candidate.expectedBaseVersion;
  const routeSignature = JSON.stringify(routes.map(route => [route.id, route.version, route.enabled, route.engine, route.model]));
  const publicationKey = trial?.sourceDigest ? `${candidate?.digest}:${trial.id}:${trial.sourceDigest}` : '';
  const fullyCovered = !!candidate && !!trial && !candidate.unsupportedCapabilities.length && !trial.unsupportedCapabilities.length
    && candidate.declaredCapabilities.every(capability => trial.coveredCapabilities.includes(capability));
  const currentTrialRoute = routes.find(route => route.id === trial?.routeSnapshot.id);
  const trialRouteCurrent = !!trial && !!currentTrialRoute && currentTrialRoute.enabled && currentTrialRoute.engine === 'API'
    && currentTrialRoute.version === trial.routeSnapshot.version;
  const canPublish = candidate?.state === 'DRAFT' && trial?.state === 'SUCCEEDED' && trial.publishable === true && fullyCovered
    && trial.cancelable !== true && trialRouteCurrent && !!publicationKey && !trialError && !baseChanged && !publicationPending && connected && currentConnectionValid();

  function invalidatePreview() {
    previewRequest.current?.abort(); setPreview(null); setConfirmedTrial(''); setConfirmedPublish('');
  }
  function invalidateMcpActions() {
    mcpActionsRequest.current?.abort(); mcpActionsRequest.current = null; setMcpActions(null); setMcpActionKeys([]); setMcpLoading(false);
    invalidatePreview();
  }
  function refresh() {
    if (inFlight.current || !currentConnectionValid()) return;
    invalidateMcpActions(); setTrial(null); setError(''); setCancellationPending(''); setRevision(value => value + 1);
  }
  useEffect(() => {
    alive.current = true;
    const invalidate = () => invalidateMcpActions();
    const visibility = () => { if (document.visibilityState === 'hidden') invalidate(); };
    window.addEventListener('offline', invalidate); window.addEventListener('pagehide', invalidate); document.addEventListener('visibilitychange', visibility);
    return () => {
      alive.current = false; previewRequest.current?.abort(); mcpActionsRequest.current?.abort();
      window.removeEventListener('offline', invalidate); window.removeEventListener('pagehide', invalidate); document.removeEventListener('visibilitychange', visibility);
    };
  }, []);
  useEffect(() => { invalidateMcpActions(); }, [currentDefinition?.version, routeSignature, activeConnection]);
  useEffect(() => { if (!connected) invalidateMcpActions(); }, [connected]);

  useEffect(() => {
    const controller = new AbortController(); setLoading(true); setError('');
    async function read() {
      const loaded = requireCandidate(await api<unknown>(candidatePath(candidateId), { signal: controller.signal }));
      if (loaded.id !== candidateId) throw new Error('候选不属于原请求编号。');
      const [samplePage, trialPage] = await Promise.all([
        loaded.state === 'DRAFT' ? api<unknown>(`${candidatePath(candidateId)}/samples`, { signal: controller.signal }) : Promise.resolve({ tasks: [] }),
        api<unknown>(`${candidatePath(candidateId)}/trials`, { signal: controller.signal }),
      ]);
      const availableSamples = requireTrialSamples(samplePage);
      if (!isRecord(trialPage) || !Array.isArray(trialPage.trials) || trialPage.trials.length > 30) throw new Error('试运行历史回执无效。');
      const trials = await Promise.all(trialPage.trials.map(value => requireTrialMcpOperationIdentities(requireTrial(value, loaded))));
      if (new Set(trials.map(item => item.id)).size !== trials.length) throw new Error('试运行历史包含重复编号。');
      if (controller.signal.aborted || !stillCurrent()) return;
      requirePendingDefinitionCandidate(loaded);
      forgetPendingDefinitionCandidate(loaded.id);
      setCandidate(loaded); setSamples(availableSamples); setHistory(trials); setPublicationPending(false);
      setTrialId(old => trials.some(item => item.id === old) ? old : [...trials].sort((left, right) => right.createdAt.localeCompare(left.createdAt))[0]?.id || '');
      const pending = readPendingTrial(candidateId);
      if (loaded.state === 'PUBLISHED' || pending && trials.some(item => item.requestId === pending.requestId && item.taskId === pending.taskId && item.previewDigest === pending.previewDigest)) {
        storePendingTrial(candidateId, null); setPendingTrial(null);
      }
    }
    void read().catch(failure => { if (!controller.signal.aborted && stillCurrent()) { invalidateMcpActions(); setCandidate(null); setTrial(null); setError((failure as Error).message); } })
      .finally(() => { if (!controller.signal.aborted && stillCurrent()) setLoading(false); });
    return () => controller.abort();
  }, [candidateId, revision]);

  useEffect(() => {
    setTrial(null); setTrialError(''); setConfirmedPublish(''); trialPublicationBinding.current = '';
    if (!candidate || !trialId || !currentConnectionValid()) return;
    return startPagePolling(async signal => {
      const loaded = await requireTrialMcpOperationIdentities(requireTrial(await api<unknown>(trialPath(trialId), { signal }), candidate));
      if (loaded.id !== trialId) throw new Error('试运行详情不属于所选记录。');
      if (!signal.aborted && stillCurrent()) {
        const binding = `${loaded.id}:${loaded.sourceDigest || ''}:${loaded.publishable}`;
        if (trialPublicationBinding.current !== binding) setConfirmedPublish('');
        trialPublicationBinding.current = binding;
        setTrial(loaded);
        setTrialError('');
      }
    }, 3000, { onError: failure => { if (stillCurrent()) { invalidateMcpActions(); setTrial(null); setConfirmedPublish(''); setTrialError((failure as Error).message); } } });
  }, [candidate?.id, candidate?.digest, trialId, revision]);

  async function readMcpActions() {
    if (!connected || !candidate || candidate.protocolVersion !== 4 || !taskId || !permissions.includes('mcp') || inFlight.current || pendingTrial || baseChanged || !stillCurrent()) return;
    invalidateMcpActions(); setError(''); setMcpLoading(true);
    const controller = new AbortController(); mcpActionsRequest.current = controller;
    try {
      const options = requireTrialMcpActions(await api<unknown>(`/tasks/${encodeURIComponent(taskId)}/agent-definition-trials/mcp-actions?candidateId=${encodeURIComponent(candidate.id)}`, { signal: controller.signal, cache: 'no-store' }), candidate, taskId);
      if (!controller.signal.aborted && mcpActionsRequest.current === controller && stillCurrent()) setMcpActions(options);
    } catch (failure) { if (!controller.signal.aborted && mcpActionsRequest.current === controller && stillCurrent()) { invalidateMcpActions(); setError((failure as Error).message); } }
    finally { if (mcpActionsRequest.current === controller && alive.current) { mcpActionsRequest.current = null; setMcpLoading(false); } }
  }

  async function checkPreview() {
    if (!connected || !candidate || !taskId || pendingTrial || inFlight.current || baseChanged || !stillCurrent()) return;
    if (candidate.protocolVersion === 4 && permissions.includes('mcp') && (!mcpActions || !mcpActionKeys.length || mcpLoading)) return;
    inFlight.current = true; setBusy(true); setError(''); invalidatePreview();
    const controller = new AbortController(); previewRequest.current = controller;
    try {
      const checked = requireTrialPreview(await api<unknown>(`/tasks/${encodeURIComponent(taskId)}/agent-definition-trials/preview`, {
        method: 'POST', body: JSON.stringify({ candidateId: candidate.id, permissions, scope: lines(scope), maxCalls, ...(candidate.protocolVersion === 4 ? { mcpActionKeys } : {}) }), signal: controller.signal,
      }), candidate, taskId);
      if (checked.maxCalls !== maxCalls || checked.permissions.capabilities.some(capability => !permissions.includes(capability))
          || candidate.definition.routeId && checked.route.id !== candidate.definition.routeId) throw new Error('实际试运行预览超出本次申请或绑定路由。');
      if (!trialMcpSelectionMatches(checked, mcpActions, mcpActionKeys)) throw new Error('固定 MCP 预览与本次读取、选择或根累计预算不一致，请重新读取动作。');
      if (!controller.signal.aborted && stillCurrent()) setPreview(checked);
    } catch (failure) { if (!controller.signal.aborted && stillCurrent()) { invalidateMcpActions(); setError((failure as Error).message); } }
    finally { inFlight.current = false; if (alive.current) setBusy(false); }
  }

  async function startTrial() {
    if (!connected || !candidate || !preview || confirmedTrial !== preview.previewDigest || pendingTrial || inFlight.current || baseChanged || !stillCurrent()) return;
    if (!trialMcpSelectionMatches(preview, mcpActions, mcpActionKeys)) { invalidateMcpActions(); return; }
    const pending = { requestId: crypto.randomUUID(), taskId: preview.taskId, previewDigest: preview.previewDigest };
    storePendingTrial(candidate.id, pending);
    setPendingTrial(pending); setConfirmedTrial(''); setConfirmedPublish(''); setError(''); setNotice(''); setBusy(true); inFlight.current = true;
    try {
      const started = await requireTrialMcpOperationIdentities(requireTrial(await post<unknown>(`/tasks/${encodeURIComponent(preview.taskId)}/agent-definition-trials`, {
        requestId: pending.requestId, candidateId: candidate.id, expectedPreviewDigest: preview.previewDigest, permissions, scope: lines(scope), maxCalls, confirmed: true,
        ...(candidate.protocolVersion === 4 ? { mcpActionKeys: preview.mcpActionKeys } : {}),
      }), candidate));
      if (started.requestId !== pending.requestId || started.taskId !== preview.taskId || started.previewDigest !== preview.previewDigest) throw new Error('试运行回执不属于原确认。');
      if (stillCurrent()) {
        storePendingTrial(candidate.id, null); setPendingTrial(null); invalidateMcpActions(); setHistory(items => [started, ...items.filter(item => item.id !== started.id)].slice(0, 30)); setTrialId(started.id); setTrial(started);
      }
    } catch (failure) {
      if (stillCurrent()) {
        if (rejectedDefinitionRequest(failure)) {
          storePendingTrial(candidate.id, null); setPendingTrial(null); invalidateMcpActions();
          setError(`启动请求未获准：${(failure as Error).message}。请重新核对输入与权限。`);
        } else setError(`启动回执未确认：${(failure as Error).message}。先读取原请求，不自动重试。`);
      }
    } finally { inFlight.current = false; if (alive.current) setBusy(false); }
  }

  async function findTrial() {
    if (!candidate || !pendingTrial || inFlight.current || !stillCurrent()) return;
    inFlight.current = true; setBusy(true); setError('');
    try {
      const page = await api<unknown>(`/tasks/${encodeURIComponent(pendingTrial.taskId)}/agent-definition-trials?requestId=${encodeURIComponent(pendingTrial.requestId)}`);
      if (!isRecord(page) || !Array.isArray(page.trials) || page.trials.length !== 1) throw new Error('尚无唯一的原请求回执，请保留原编号继续核对。');
      const found = await requireTrialMcpOperationIdentities(requireTrial(page.trials[0], candidate));
      if (found.requestId !== pendingTrial.requestId || found.taskId !== pendingTrial.taskId || found.previewDigest !== pendingTrial.previewDigest) throw new Error('原试运行编号与确认不一致。');
      if (stillCurrent()) { storePendingTrial(candidate.id, null); setPendingTrial(null); invalidateMcpActions(); setTrialId(found.id); setHistory(items => [found, ...items.filter(item => item.id !== found.id)].slice(0, 30)); }
    } catch (failure) { if (stillCurrent()) setError((failure as Error).message); }
    finally { inFlight.current = false; if (alive.current) setBusy(false); }
  }

  async function cancel() {
    if (!candidate || !trial || !(trial.cancelable === true || activeStates.has(trial.state)) || cancellationPending === trial.id || inFlight.current || !stillCurrent()) return;
    inFlight.current = true; setBusy(true); setCancellationPending(trial.id); setConfirmedPublish(''); setError('');
    try {
      const response = await post<unknown>(`${trialPath(trial.id)}/cancel`);
      if (!isRecord(response)) throw new Error('停止回执无效。');
      const stopped = await requireTrialMcpOperationIdentities(requireTrial(response.trial, candidate));
      if (stopped.id !== trial.id) throw new Error('停止回执不属于原试运行。');
      if (stillCurrent()) { setTrial(stopped); setNotice('已请求停止原样例根执行；请继续核对原试运行和在途操作的最终状态。'); }
    } catch (failure) { if (stillCurrent()) setError(`停止回执未确认：${(failure as Error).message}。请读取原试运行状态，不自动重发。`); }
    finally { inFlight.current = false; if (alive.current) setBusy(false); }
  }

  async function publish() {
    if (!candidate || !trial || !canPublish || confirmedPublish !== publicationKey || inFlight.current || !stillCurrent()) return;
    inFlight.current = true; setBusy(true); setError(''); setConfirmedPublish(''); setPublicationPending(true);
    try {
      const receipt = await post<unknown>(`${candidatePath(candidate.id)}/publish`, { requestId: publicationRequest(candidate, trial), trialId: trial.id,
        expectedCandidateDigest: candidate.digest, expectedBaseVersion: candidate.expectedBaseVersion, expectedSourceDigest: trial.sourceDigest });
      if (!isRecord(receipt) || receipt.candidateId !== candidate.id || receipt.trialId !== trial.id) throw new Error('发布回执不属于原候选或试运行。');
      const published = requirePublishedCandidate(receipt.definition, candidate);
      if (!stillCurrent()) return;
      setNotice(`已发布职责 v${published.version}。进行中任务保留原版本。`); setRevision(value => value + 1);
      await onPublished();
    } catch (failure) {
      if (stillCurrent()) setError(`发布回执未确认：${(failure as Error).message}。请读取候选发布记录，不自动重发。`);
    } finally { inFlight.current = false; if (alive.current) setBusy(false); }
  }

  const activeTrial = trial && (trial.cancelable === true || activeStates.has(trial.state));
  const controlsLocked = busy || !!pendingTrial || !!activeTrial || loading || !connected || !currentConnectionValid() || baseChanged;
  const requestsMcp = candidate?.protocolVersion === 4 && permissions.includes('mcp');
  const mcpPreviewReady = !requestsMcp || !!mcpActions && mcpActionKeys.length > 0 && !mcpLoading;
  const capabilityText = (values: string[]) => values.map(value => definitionCapabilityNames[value] || value).join('、') || '无';
  return <Modal wide title="职责候选、试运行与发布" description="候选不会改变正式职责。先确认真实试运行，再独立决定是否发布。" onClose={() => { if (!inFlight.current) onClose(); }}>
    <div className="form-body definition-candidate-dialog">
      <div className="workflow-actions"><button className="button secondary small" disabled={busy} onClick={refresh}>重新读取原记录</button><button className="button secondary small" disabled={busy} onClick={onClose}>关闭</button></div>
      {loading && <p role="status">正在读取原候选…</p>}
      {(error || trialError) && <p role="alert" className="form-error">{[error, trialError].filter(Boolean).join('；')}</p>}
      {!currentConnectionValid() && <p role="alert" className="form-error">核心连接已变化，请关闭并从候选列表重新打开。</p>}
      {!connected && <p role="status" className="form-note">核心连接未确认，原试运行与发布同意已清除。连接恢复后请重新核对。</p>}
      {candidate && <><section className="definition-candidate-block" aria-label="不可变职责候选"><div className="workflow-actions"><h3>{candidate.definition.name}</h3><span className="chip">{candidate.state === 'PUBLISHED' ? '已发布' : '未发布候选'}</span></div>
        <dl><dt>候选编号</dt><dd><code>{candidate.id}</code></dd><dt>目标与基准</dt><dd><code>{candidate.definitionId}</code> · {candidate.expectedBaseVersion ? `v${candidate.expectedBaseVersion}` : '新建'}</dd><dt>候选摘要</dt><dd><code title={candidate.digest}>{shortHash(candidate.digest)}</code></dd><dt>角色</dt><dd>{candidate.definition.role}</dd><dt>能力声明</dt><dd>{capabilityText(candidate.declaredCapabilities)}</dd><dt>范围</dt><dd>{candidate.definition.scope.join('，')}</dd><dt>调用上限</dt><dd>{candidate.definition.maxCalls} 次</dd><dt>项目</dt><dd>{projects.find(item => item.id === candidate.definition.projectId)?.name || candidate.definition.projectId || '全局可选'}</dd><dt>发布后路由</dt><dd>{routes.find(item => item.id === candidate.definition.routeId)?.name || candidate.definition.routeId || '继承根任务路由'}</dd><dt>发布后状态</dt><dd>{candidate.definition.enabled ? '启用' : '停用'}</dd></dl>
        <h4>完整职责与交付要求</h4><pre>{candidate.definition.instructions}</pre>
        {!!candidate.unsupportedCapabilities.length && <p role="status">尚未覆盖：{capabilityText(candidate.unsupportedCapabilities)}。本版不能发布这些能力。</p>}
      </section>
      {baseChanged && <p role="alert" className="form-error">正式职责基准已变化。原候选保持不变，需要基于当前版本建立新候选与试运行。</p>}
      {candidate.state === 'PUBLISHED' ? <section className="definition-candidate-block" aria-label="原发布记录"><h3>已发布职责 v{candidate.publicationReceipt!.definition.version}</h3><p>原试运行：<code>{candidate.publicationReceipt!.trialId}</code></p><p>发布结果为保存的原版本；后续正式编辑不会改写此回执。</p></section> : <section className="definition-candidate-block" aria-label="试运行确认">
        <h3>选择样例并核对实际授权</h3><p>这里只列出服务端确认可用于试运行的已准备样例；独立副本仅隔离本地文件，模型调用计入该根任务开发预算。</p>
        <Field label="试运行样例"><select disabled={controlsLocked} value={taskId} onChange={event => { setTaskId(event.target.value); invalidateMcpActions(); }}><option value="">选择已确认样例</option>{samples.map(sample => <option value={sample.id} key={sample.id}>{sample.title} · {sample.routeName}</option>)}</select></Field>
        {!samples.length && <p>没有可用样例。请先确认任务完成约定并准备现场，等待原执行完整收尾，再刷新此记录。</p>}
        <fieldset className="definition-trial-permissions" disabled={controlsLocked}><legend>本次申请的能力</legend>{candidate.declaredCapabilities.filter(value => trialSupportedCapabilities(candidate).has(value)).map(capability => <label key={capability}><input type="checkbox" checked={permissions.includes(capability)} onChange={event => { setPermissions(items => event.target.checked ? [...items, capability] : items.filter(value => value !== capability)); invalidateMcpActions(); }} />{definitionCapabilityNames[capability]}{capability === 'write' ? '（仅独立副本内）' : capability === 'verify' ? '（需完整读取与写入范围）' : capability === 'delegate' ? '（单层直接副任务）' : capability === 'mcp' ? '（真实外部固定动作）' : ''}</label>)}</fieldset>
        {candidate.protocolVersion !== undefined && candidate.protocolVersion >= 2 && candidate.declaredCapabilities.includes('verify') && <p>验证命令仅运行样例完成约定中已确认的命令；须同时申请修改能力，并使用完整的读取与写入范围。</p>}
        {(candidate.protocolVersion === 3 || candidate.protocolVersion === 4) && candidate.declaredCapabilities.includes('delegate') && <p>继续委派仅在已启用协作团队的样例中开放单层直接副任务、等待与副本内采纳；禁止递归委派和共享团队消息。直接副任务不继承 MCP。</p>}
        <div className="form-grid"><Field label="试运行文件范围"><textarea disabled={controlsLocked} rows={2} value={scope} onChange={event => { setScope(event.target.value); invalidateMcpActions(); }} /></Field><Field label="本次最多调用"><input type="number" min={1} max={candidate.definition.maxCalls} disabled={controlsLocked} value={maxCalls} onChange={event => { setMaxCalls(Number(event.target.value)); invalidatePreview(); }} /></Field></div>
        {requestsMcp && <section className="definition-candidate-block" aria-label="本次固定 MCP 动作选择"><h4>从样例根任务读取已确认动作</h4><p>MCP 会使用下列固定参数发起真实外部调用；独立副本不能隔离外部副作用。须有读取、修改能力及完整读写范围，每项沿根任务动作身份登记并消耗根 MCP 累计预算。</p><button className="button secondary" disabled={controlsLocked || !taskId || mcpLoading} onClick={() => void readMcpActions()}>读取当前固定 MCP 动作</button>
          {mcpLoading && <p role="status">正在读取当前根授权动作…</p>}
          {mcpActions && <><p>根授权版本 v{mcpActions.mcpAuthorizationVersion} · 已选 {mcpActionKeys.length} / {mcpActions.actions.length} 项（默认不选择）</p><TrialMcpBudgetDetails limits={mcpActions.mcpBudgetLimits} before={mcpActions.mcpBudgetBefore} />
            {!mcpActions.actions.length && <p role="status">样例没有已确认固定动作，请先在任务详情明确保存根 MCP 授权，再重新读取。</p>}
            {mcpActions.actions.map(action => <div className="definition-candidate-note" key={action.actionKey}><label className="definition-trial-consent"><input type="checkbox" disabled={controlsLocked || !action.selectable} checked={mcpActionKeys.includes(action.actionKey)} onChange={event => { setMcpActionKeys(keys => (event.target.checked ? [...keys, action.actionKey] : keys.filter(key => key !== action.actionKey)).sort()); invalidatePreview(); }} />选择 {action.serverName} / {action.name}</label><TrialMcpBindingDetails binding={action} />{!action.selectable && <p role="status">不可选择：{action.disabledReason}</p>}{!!action.operations.length && <details><summary>根任务已有原操作（{action.operations.length} 项）</summary>{action.operations.map(operation => <p key={operation.id}><code>{operation.id}</code> · {operation.state} / {operation.dispatchState} · 停止 {operation.stopState}；不能用于新试运行</p>)}</details>}</div>)}</>}
        </section>}
        <button className="button secondary" disabled={controlsLocked || !mcpPreviewReady || !taskId || !permissions.includes('read') || !lines(scope).length || !Number.isInteger(maxCalls) || maxCalls < 1 || maxCalls > candidate.definition.maxCalls} onClick={() => void checkPreview()}>核对试运行输入与权限</button>
        {preview && <section className="definition-candidate-preview" aria-label="实际试运行预览"><section className="definition-trial-inputs" aria-label="样例目标与原完成约定"><h4>样例目标与原完成约定</h4><p>{preview.inputs.goal}</p><dl><dt>原文件范围</dt><dd>{preview.inputs.contract.scope.join('，')}</dd><dt>验收条件</dt><dd>{preview.inputs.contract.acceptance.join('；')}</dd><dt>必要验证命令</dt><dd><pre>{preview.inputs.contract.commands.join('\n')}</pre></dd><dt>根授权能力</dt><dd>{capabilityText(preview.rootAuthorizedCapabilities || preview.inputs.contract.permissions)}</dd><dt>完成约定版本</dt><dd>v{preview.inputs.contract.version} · 已确认</dd></dl><details><summary>查看完整输入与规则来源</summary><pre>{JSON.stringify(preview.inputs, null, 2)}</pre></details></section><dl><dt>输入版本</dt><dd><code>{preview.inputVersion}</code></dd><dt>输入摘要</dt><dd><code>{preview.inputDigest}</code></dd><dt>授权摘要</dt><dd><code>{preview.authorizationDigest}</code></dd><dt>实际路由</dt><dd>{preview.route.name} v{preview.route.version} · {preview.route.model}</dd><dt>实际能力</dt><dd>{capabilityText(preview.permissions.capabilities)}</dd><dt>读取范围</dt><dd>{preview.permissions.readScopeLayers.map(layer => layer.join('，')).join(' ∩ ')}</dd><dt>写入范围</dt><dd>{preview.permissions.writeScopeLayers.map(layer => layer.join('，')).join(' ∩ ') || '无'}</dd><dt>调用上限</dt><dd>{preview.maxCalls} 次</dd><dt>根预算上限</dt><dd>{budgetValue(preview.budget, 'maxCalls')}</dd><dt>已用调用</dt><dd>{budgetValue(preview.budget, 'usedCalls')}</dd><dt>验证预留</dt><dd>{budgetValue(preview.budget, typeof preview.budget.verificationReserve === 'number' ? 'verificationReserve' : 'reserveCalls')}</dd></dl><p>{preview.coverageNote}</p>
          {preview.protocolVersion === 4 && <section className="definition-candidate-block" aria-label="冻结固定 MCP 预览"><h4>本次冻结的固定 MCP 授权</h4><p>根授权版本 v{preview.mcpAuthorizationVersion} · 已选 {preview.mcpActionKeys!.length} 项。模型调用上限与根 MCP 工具预算分别累计。</p><TrialMcpBudgetDetails limits={preview.mcpBudgetLimits!} before={preview.mcpBudgetBefore!} />{preview.mcpBindings!.map(binding => <div className="definition-candidate-note" key={binding.actionKey}><TrialMcpBindingDetails binding={binding} /></div>)}{!!preview.mcpBindings!.length && <p>确认后会按上述完整固定参数调用外部服务；本地独立副本不提供外部副作用隔离，同一根动作不会因新试运行自动重放。</p>}</section>}
          <label className="definition-trial-consent"><input type="checkbox" disabled={controlsLocked} checked={confirmedTrial === preview.previewDigest} onChange={event => setConfirmedTrial(event.target.checked ? preview.previewDigest : '')} />确认向上述路由发送样例和完整候选职责，按实际权限试运行并计入原根预算{preview.permissions.capabilities.includes('mcp') ? '；同时批准上述固定参数的真实外部调用和根 MCP 累计预算承诺，独立副本仅隔离本地文件' : ''}</label>
          <button className="button primary" disabled={controlsLocked || confirmedTrial !== preview.previewDigest} onClick={() => void startTrial()}>确认并开始真实试运行</button>
        </section>}
        {pendingTrial && <div className="definition-candidate-note"><p>原启动请求：<code>{pendingTrial.requestId}</code>。回执未确认，不自动重发。</p><button className="button secondary" disabled={busy} onClick={() => void findTrial()}>查找原试运行</button></div>}
      </section>}
      {!!history.length && <Field label="试运行历史"><select value={trialId} disabled={busy} onChange={event => { setTrialId(event.target.value); setTrial(null); setConfirmedPublish(''); }}>{history.map(item => <option value={item.id} key={item.id}>{terminalStates[item.state]} · {formatTime(item.createdAt)} · {item.id}</option>)}</select></Field>}
      {trial && <section className="definition-candidate-block" aria-label="原试运行结果"><div className="workflow-actions"><h3>{terminalStates[trial.state]}</h3><Badge state={trial.state} />{activeTrial && <button className="button secondary small" disabled={busy || cancellationPending === trial.id} onClick={() => void cancel()}>停止原试运行</button>}</div>
        <dl><dt>试运行编号</dt><dd><code>{trial.id}</code></dd><dt>请求编号</dt><dd><code>{trial.requestId}</code></dd><dt>执行来源</dt><dd><code>{trial.taskExecutionId}</code> / <code>{trial.dispatchActionId}</code></dd><dt>AgentRun</dt><dd><code>{trial.agentRunId || '尚无'}</code></dd><dt>证据</dt><dd><code>{trial.evidenceId || '尚无'}</code></dd><dt>已覆盖</dt><dd>{capabilityText(trial.coveredCapabilities)}</dd><dt>未覆盖</dt><dd>{capabilityText(candidate.declaredCapabilities.filter(value => !trial.coveredCapabilities.includes(value)))}</dd><dt>试运行前累计调用</dt><dd>{budgetValue(trial.budgetBefore, 'usedCalls')}</dd><dt>试运行后累计调用</dt><dd>{trial.budgetAfter ? budgetValue(trial.budgetAfter, 'usedCalls') : '尚无最终回执'}</dd>{typeof trial.collaborationSpawnedBefore === 'number' && <><dt>样例累计委派</dt><dd>{trial.collaborationSpawnedBefore}{typeof trial.collaborationSpawnedAfter === 'number' ? ` → ${trial.collaborationSpawnedAfter}` : ''}</dd></>}</dl>
        {trial.reason && <p>{trial.reason}</p>}{trial.publishBlockedReason && <p role="status">发布受阻：{trial.publishBlockedReason}</p>}
        {trial.protocolVersion === 4 && <section className="definition-candidate-block" aria-label="原固定 MCP 操作与累计预算"><h4>原固定 MCP 选择与操作</h4><p>冻结根授权版本 v{trial.mcpAuthorizationVersion} · 选定 {trial.mcpActionKeys!.length} 项 · 本试运行原登记 {trial.mcpOperations!.length} 项。只有全部选定动作拥有本次成功原结果并确认停止才覆盖 MCP。</p><TrialMcpBudgetDetails limits={trial.mcpBudgetLimits!} before={trial.mcpBudgetBefore!} after={trial.mcpBudgetAfter} />{!trial.mcpBudgetAfter && <p>尚无最终累计预算回执。</p>}{trial.mcpBindings!.map(binding => {
          const operation = trial.mcpOperations!.find(item => item.actionKey === binding.actionKey);
          const operationState = !operation ? '尚未登记' : operation.result?.isError === true ? '服务业务失败' : operation.state === 'UNKNOWN' ? '结果待核对，不自动重放' : operation.state;
          return <div className="definition-candidate-note" key={binding.actionKey}><h4>{binding.serverName} / {binding.name} · {operationState}</h4><TrialMcpBindingDetails binding={binding} />{operation && <><dl><dt>原操作 / 请求</dt><dd><code>{operation.id}</code> / <code>{operation.requestId}</code></dd><dt>派发 / 停止状态</dt><dd>{operation.dispatchState} / {operation.stopState}</dd><dt>本地收尾</dt><dd>{operation.localStoppedAt || '未确认'} · {operation.transport || '传输未登记'}</dd><dt>原模型请求</dt><dd><code>{operation.modelRequestId}</code></dd><dt>原工具调用</dt><dd><code>{operation.toolCallId}</code></dd><dt>原 Worker</dt><dd><code>{operation.workerId}</code> · 租约 <code>{operation.workerLeaseId}</code> · epoch {operation.workerEpoch}</dd><dt>现场写入保护</dt><dd><code>{operation.workspaceWriteLeaseId}</code></dd><dt>参数摘要</dt><dd>固定远端参数 <code>{operation.argumentHash}</code> · 原模型空参数 <code>{operation.toolArgumentsDigest}</code></dd></dl>{operation.error && <p>{operation.error}</p>}{operation.result && <><h4>原 MCP 服务结果</h4><pre>{JSON.stringify(operation.result, null, 2)}</pre></>}<details><summary>查看完整原操作与来源</summary><pre>{JSON.stringify(operation, null, 2)}</pre></details></>}</div>;
        })}</section>}
        {trial.evidence && <><h4>原始结果</h4><pre>{trial.evidence.output || '未提供输出'}</pre><p>变化文件：{trial.evidence.changedPaths?.join('，') || '无已报告文件变化'}</p><p>Worker：<code>{trial.evidence.workerId || '未提供'}</code> · 租约 <code>{trial.evidence.workerLeaseId || '未提供'}</code></p></>}
        {!!trial.subtasks?.length && <details open><summary>单层委派直接副任务（{trial.subtasks.length} 项）</summary>{trial.subtasks.map(subtask => <div key={subtask.id} className="definition-candidate-note"><p><strong>{subtask.title}</strong> · <code>{subtask.definitionId}</code> v{subtask.definitionVersion} · {terminalStates[subtask.state] || subtask.state} · {subtask.integrationState === 'ADOPTED' ? '已采纳至试运行副本' : '未采纳写入'}</p><p>副任务 <code>{subtask.id}</code> · AgentRun <code>{subtask.agentRunId}</code> · 实际能力：{capabilityText(subtask.permissions.capabilities)} · 等待回执：{subtask.waitReceipts?.length || 0} 条 · 模型请求：{subtask.requests?.length || 0} 条</p>{subtask.evidence && <p>副任务证据 <code>{subtask.evidenceId}</code>：{subtask.evidence.output || '未提供输出'}（变化文件：{subtask.evidence.changedPaths?.join('，') || '无'}）</p>}</div>)}</details>}
        {!!trial.requests?.length && <details><summary>原模型请求与用量（{trial.requests.length} 条）</summary>{trial.requests.map(request => <p key={request.id}><code>{request.id}</code> · {request.state} · {request.requestKind === 'CONTEXT_COMPACTION' ? '上下文压缩' : '普通请求'} · {JSON.stringify(request.usage || {})}</p>)}</details>}
        {canPublish && <div className="definition-candidate-preview"><label className="definition-trial-consent"><input type="checkbox" disabled={busy} checked={confirmedPublish === publicationKey} onChange={event => setConfirmedPublish(event.target.checked ? publicationKey : '')} />已核对原结果、变化文件和能力覆盖，批准将此候选发布为正式职责 v{candidate.expectedBaseVersion + 1}</label><button className="button primary" disabled={busy || confirmedPublish !== publicationKey} onClick={() => void publish()}>明确批准并发布职责</button></div>}
        {publicationPending && <p role="status">发布回执尚需核对。使用“重新读取原记录”查看候选保存的原发布结果；不会自动再次发布。</p>}
      </section>}
      </>}
      {notice && <p role="status" className="definition-candidate-note">{notice}</p>}
    </div>
  </Modal>;
}
