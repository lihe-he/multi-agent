import { useEffect, useRef, useState } from 'react';
import { lazyPanel } from './lazyPanel';
import { Activity, ArrowLeft, ArrowRight, Check, CheckCheck, ChevronDown, Circle, ClipboardCheck, Code2, Download, FileCode2, Fingerprint, Flag, FolderOpen, GitBranch, ListChecks, LockKeyhole, Pause, Play, RotateCcw, Search, ShieldCheck, Square, Terminal, TriangleAlert } from 'lucide-react';
import { api, currentConnection, downloadTask } from './api';
import { startPagePolling } from './page-polling';
import { AgentRuns } from './AgentRuns';
import { TaskExecutions } from './TaskExecutions';
import { ModelRequests } from './ModelRequests';
import { TaskReconciliationDialog } from './TaskReconciliationDialog';
import { DeliveryDialog, DeliveryRecord } from './PartialDelivery';
import { TaskMcpAuthorization } from './TaskMcpAuthorization';
import { TeamPanel } from './TeamPanel';
import { DelegationContract } from './DelegationContract';
import { ExecutionContract, WorkerActivity } from './WorkerActivity';
import { WorkspaceWrites } from './WorkspaceWrites';
import { FileToolOperations } from './FileToolOperations';
import { DiffView } from './DiffView';
import { Checkpoints } from './Checkpoints';
import { TaskWorkflow } from './TaskWorkflow';
import { RetrievalSelectionList } from './RetrievalSelection';
import { RetrievalDiagnostics } from './RetrievalDiagnostics';
import { RoundtableEvidence, roundtableTitle } from './RoundtableEvidence';
import { ReproductionDetails, VerificationTimeline, writerTitle } from './VerificationTimeline';
import { BaselineComparison } from './BaselineComparison';
import { ChangedChecks } from './ChangedChecks';
import { RepairReplan } from './RepairReplan';
import { EditReceipts, EditStepList } from './EditSteps';
import './task-detail.css';
import type { Evidence, Project, Route, RunEvent, Stage, Task } from './types';
import { Badge, Checklist, Empty, Field, formatTime, kindLabel, Modal, modeLabel, SaveButton, SectionHeading, shortHash, TaskBadge } from './ui';

type McpOperation = { actionKey?: string; state: string; dispatchState?: string; failureCode?: string; error?: string; result?: { isError?: boolean }; agentRunId?: string; modelRequestId?: string; toolCallId?: string; workspaceWriteLeaseId?: string };
const TaskTerminals = lazyPanel('终端查看器', () => import('./TaskTerminals').then(module => module.TaskTerminals));
const RepositoryIntegrationQueue = lazyPanel('仓库整合队列', () => import('./RepositoryIntegrationQueue').then(module => module.RepositoryIntegrationQueue));

function isOlderSnapshot(current: Task, incoming: Task) {
  const previous = current.updatedAt, next = incoming.updatedAt;
  if (typeof previous !== 'string' || typeof next !== 'string') return false;
  // 核心的 UTC 时间可精确到纳秒，同一毫秒内的旧回执也不能恢复已消费的轮次。
  if (previous.endsWith('Z') && next.endsWith('Z')) return previous.slice(0, -1) > next.slice(0, -1);
  return Date.parse(previous) > Date.parse(next);
}

function pendingRepairReason(task: Task) {
  const repair = task.pendingRepair, round = task.repairRounds;
  if (!repair || (round !== 1 && round !== 2) || repair.stage !== `repair-${round}`) return;
  if (typeof repair.inputVersion !== 'string' || !repair.inputVersion.trim() || repair.inputVersion !== task.version) return;
  if (typeof repair.inputDigest !== 'string' || !/^[a-f0-9]{64}$/.test(repair.inputDigest)) return;
  const evidenceCount = task.evidenceCount ?? task.evidence?.length;
  if (!Number.isSafeInteger(repair.repairEvidenceCount) || repair.repairEvidenceCount < 0) return;
  if (evidenceCount !== undefined && (!Number.isSafeInteger(evidenceCount) || repair.repairEvidenceCount > evidenceCount)) return;
  if (repair.trigger === 'verify') return '必要验证未通过';
  if (repair.trigger === 'review') return '独立审查未批准';
}

export function TaskDetail({ task: initial, project, routes, connected, onBack, onAction, onNotice, backLabel = '全部任务' }: {
  task: Task; project?: Project; routes: Route[]; connected: boolean; onBack: () => void;
  onAction: (id: string, action: string, body?: { expectedTaskExecutionId: string }) => Promise<void>;
  onNotice: (message: string, error?: boolean) => void; backLabel?: string;
}) {
  const [task, setTask] = useState(initial); const [tab, setTab] = useState('overview');
  const [events, setEvents] = useState<RunEvent[]>([]); const cursor = useRef(0);
  const [mcpOperations, setMcpOperations] = useState<McpOperation[]>([]);
  const [diff, setDiff] = useState<{ diff: string; version?: string; workspace?: string } | null>(null);
  const [diffError, setDiffError] = useState(''); const [busy, setBusy] = useState('');
  const [eventFilter, setEventFilter] = useState('');
  const [readError, setReadError] = useState('');
  const [evidenceTarget, setEvidenceTarget] = useState('');
  const [requestFocus, setRequestFocus] = useState('');
  const [diagnosticFocus, setDiagnosticFocus] = useState('');
  const [editBudget, setEditBudget] = useState(false);
  const [reconcile, setReconcile] = useState(false);
  const [delivery, setDelivery] = useState<'PARTIAL' | 'BLOCKED' | null>(null);
  const [pausePrompt, setPausePrompt] = useState<{ executionId?: string; connection: ReturnType<typeof currentConnection> } | null>(null);
  const canResume = !task.integrationValidation && ['PAUSED', 'WAITING_INPUT', 'FAILED'].includes(task.state);
  function updateDetail(detail: Task) {
    setTask(current => current.id === detail.id && !isOlderSnapshot(current, detail) ? detail : current);
  }
  useEffect(() => { if (!canResume) setEditBudget(false); }, [canResume]);
  useEffect(() => { setRequestFocus(''); setDiagnosticFocus(''); }, [initial.id]);
  useEffect(() => { setTask(current => {
    if (current.id !== initial.id) return initial;
    if (isOlderSnapshot(current, initial)) return current;
    return { ...current, ...initial,
      // 摘要省略已消费的待发安排，历史轮次仍保留。
      pendingRepair: initial.pendingRepair, repairRounds: initial.repairRounds,
      workflow: initial.workflow && { ...initial.workflow, ...(current.workflow?.snapshotDigest === initial.workflow.snapshotDigest ? current.workflow : {}) },
      collaboration: initial.collaboration ? { ...current.collaboration, ...initial.collaboration, definitions: initial.collaboration.definitions || current.collaboration?.definitions } : current.collaboration,
    };
  }); }, [initial]);
  useEffect(() => {
    let nextDelay = 2500;
    cursor.current = 0; setEvents([]); setDiff(null); setReadError('');
    return startPagePolling(async signal => {
      const request = new AbortController();
      const readSignal = AbortSignal.any([signal, request.signal]);
      try {
        const [detail, batch, mcpOps] = await Promise.all([
          api<Task>(`/tasks/${initial.id}`, { signal: readSignal }),
          api<{ events: RunEvent[]; cursor: number; hasMore?: boolean }>(`/tasks/${initial.id}/events?after=${cursor.current}&limit=200`, { signal: readSignal }),
          api<McpOperation[]>(`/tasks/${initial.id}/mcp-operations`, { signal: readSignal }),
        ]);
        signal.throwIfAborted();
        updateDetail(detail);
        setMcpOperations(mcpOps);
        if (batch.events?.length) {
          cursor.current = batch.cursor || batch.events[batch.events.length - 1].id;
          setEvents(old => [...old, ...batch.events.filter(e => !old.some(o => o.id === e.id))].slice(-500));
        }
        setReadError('');
        nextDelay = batch.hasMore ? 150 : 2500;
      } finally { request.abort(); }
    }, () => nextDelay, { onError: error => { nextDelay = 4000; setReadError((error as Error).message); } });
  }, [initial.id]);
  useEffect(() => {
    if (tab !== 'diff' || task.diffViewProtocolVersion === 1) return;
    let active = true; const controller = new AbortController(); setDiff(null); setDiffError('');
    api<{ diff: string; version?: string; workspace?: string }>(`/tasks/${task.id}/diff`, { signal: AbortSignal.any([controller.signal, AbortSignal.timeout(30000)]) }).then(value => {
      if (active) { if (!value || typeof value.diff !== 'string') throw new Error('代码差异响应格式无效'); setDiff(value); }
    }).catch(error => { if (active) setDiffError(error.message); });
    return () => { active = false; controller.abort(); };
  }, [tab, task.id, task.version, task.diffViewProtocolVersion]);

  const stages: Stage[] = Array.isArray(task.plan) ? task.plan : task.plan?.stages || [];
  const route = task.routeSnapshot || routes.find(r => r.id === task.routeId);
  const evidence = task.evidence || [];
  const used = task.budget?.usedCalls || 0, max = task.budget?.maxCalls || 0, reserve = task.budget?.reserveCalls || 0;
  async function action(name: string, body?: { expectedTaskExecutionId: string }) {
    if (name === 'cancel' && !window.confirm('取消后将停止根任务和全部子任务，并保留当前成果。是否继续？')) return;
    if (name === 'accept' && !window.confirm('确认已查看交付成果、验证和独立审查记录，并接受本次交付？这将记录人工验收，不直接改动原项目。')) return;
    setBusy(name); try { await onAction(task.id, name, body); updateDetail(await api<Task>(`/tasks/${task.id}`)); }
    catch (error) { onNotice((error as Error).message, true); } finally { setBusy(''); }
  }
  const finished = ['COMPLETED', 'CANCELLED', 'FAILED', 'CLOSED'].includes(task.state);
  const canPause = !task.integrationValidation && ['RUNNING', 'QUEUED', 'WAITING_RESOURCE'].includes(task.state);
  const canClose = !!task.updatedAt && !task.integrationValidation && (canResume || task.state === 'AWAITING_ACCEPTANCE');
  const canStop = task.blockedDeliveryProtocolVersion === 1 && !!task.updatedAt && !task.integrationValidation
    && (canPause || canClose || task.state === 'DRAFT');
  const pauseChanged = pausePrompt && (!canStop || !canPause || pausePrompt.executionId !== task.taskExecutionId
    || pausePrompt.connection !== currentConnection());
  const showRepair = task.pendingRepair != null && (canResume || ['QUEUED', 'RUNNING', 'WAITING_RESOURCE', 'UNKNOWN', 'PAUSING', 'CANCELLING'].includes(task.state));
  const repairReason = showRepair && pendingRepairReason(task);
  return <div className="task-detail">
    <button className="back-link" aria-label={backLabel} onClick={onBack}><ArrowLeft size={15} />{backLabel}<span>/</span>{project?.name || '项目'}</button>
    <div className="task-title"><div><div className="inline-meta"><span className="mono">TASK {task.id.slice(0, 8).toUpperCase()}</span><TaskBadge task={task} /></div><h1>{task.title}</h1><p>{task.goal}</p></div><div className="title-actions">
      <button className="button secondary" onClick={async () => { try { await downloadTask(task.id); onNotice('交付包已导出'); } catch (e) { onNotice((e as Error).message, true); } }}><Download size={16} />导出</button>
      {task.state === 'DRAFT' && <button className="button primary" disabled={!!busy} onClick={() => action('approve')}><Play size={16} />确认并执行</button>}
      {canPause && <button className="button secondary" disabled={!!busy} onClick={() => action('pause')}><Pause size={16} />暂停</button>}
      {canResume && <button className="button primary" disabled={!!busy} onClick={() => action('resume')}><Play size={16} />核验并继续</button>}
      {task.state === 'UNKNOWN' && <button className="button primary" disabled={!!busy} onClick={() => setReconcile(true)}><ClipboardCheck size={16} />核对未知操作</button>}
      {task.state === 'AWAITING_ACCEPTANCE' && <button className="button primary" disabled={!!busy} onClick={() => action('accept')}><CheckCheck size={17} />验收交付</button>}
      {task.state === 'AWAITING_ACCEPTANCE' && <button className="button secondary" disabled={!!busy} onClick={() => action('revalidate')}><ShieldCheck size={16} />重新验证</button>}
      {canClose && task.partialDeliveryProtocolVersion === 1 && <button className="button secondary" disabled={!connected || !!busy} onClick={() => setDelivery('PARTIAL')}><Flag size={16} />部分交付</button>}
      {canStop && <button className="button secondary" disabled={!connected || !!busy} onClick={() => {
        if (canPause) setPausePrompt({ executionId: task.taskExecutionId, connection: currentConnection() });
        else setDelivery('BLOCKED');
      }}>停止投入</button>}
      {!finished && task.state !== 'CANCELLING' && <button className="icon-button border" title="取消任务" aria-label="取消任务" disabled={!!busy} onClick={() => action('cancel')}><Square size={15} /></button>}
    </div></div>
    {readError && <div className="alert-banner" role="alert"><TriangleAlert size={19} /><div><b>任务详情暂未更新</b><p>{readError}</p></div></div>}
    {task.error && <div className="alert-banner"><TriangleAlert size={19} /><div><b>{task.state === 'CLOSED' ? '结束时的阻塞原因' : '当前需要处理'}</b><p>{task.error}</p></div></div>}
    {task.state === 'DRAFT' && <div className="info-banner"><ClipboardCheck size={18} /><span>
      请核对完成约定、协作步骤与预算。确认后将在隔离工作目录中开始执行。
      {task.mode === 'ROUNDTABLE' && typeof task.roundtableParagraphLimit === 'number' && task.roundtableParagraphLimit > 0 &&
        <>圆桌正文每段最多 {task.roundtableParagraphLimit} 字。各阶段超长时可用开发额度补答一次。</>}
    </span></div>}
    {task.dispatch?.state === 'PENDING' && <div className="info-banner"><Activity size={18} /><span>第 {task.taskExecution?.attempt} 次执行已排队，尚未领取。{task.dispatch.waitReason || '条件满足后开始执行，重开应用可保留这次排队。'}</span></div>}
    {task.integrationValidation && <div className="info-banner"><ShieldCheck size={18} /><span>组合验证 · 原任务 <code>{shortHash(task.integrationValidation.parentTaskId)}</code> · 选择摘要 <code>{shortHash(task.integrationValidation.selectionDigest)}</code>。请在仓库整合队列中确认采纳或重新选择文件。</span></div>}
    {!task.integrationValidation && tab === 'overview' && <DelegationContract task={task} />}
    {!task.integrationValidation && tab === 'overview' && <ExecutionContract task={task} onSaved={async () => { updateDetail(await api<Task>(`/tasks/${task.id}`)); onNotice('执行授权已更新，任务保持暂停并保留原证据'); }} />}
    <div className="task-summary-strip"><span><GitBranch size={15} />{task.workflow ? `${task.workflow.name} · v${task.workflow.version}` : modeLabel(task.mode)}</span><span><Fingerprint size={15} />基线 <code>{shortHash(task.baseline)}</code></span><span><Activity size={15} />{route?.name || '待选择路由'}</span><span><Circle size={12} />更新于 {formatTime(task.updatedAt)}</span></div>
    <nav className="tabs task-detail-tabs" aria-label="任务详情">{[{ id: 'overview', label: '协作计划', icon: GitBranch }, ...(task.workflowProtocolVersion === 1 ? [{ id: 'workflow', label: '流程协作', icon: GitBranch }] : []), { id: 'evidence', label: '验证与审查', icon: ShieldCheck, count: evidence.length }, { id: 'diff', label: '代码差异', icon: Code2 }, ...(task.integrationQueueProtocolVersion === 1 ? [{ id: 'integration', label: '仓库整合', icon: GitBranch }] : []), ...(task.checkpointProtocolVersion === 1 ? [{ id: 'checkpoints', label: '检查点与撤销', icon: RotateCcw }] : []), ...(!task.integrationValidation ? [{ id: 'terminal', label: '终端', icon: Terminal }] : []), { id: 'dispatch', label: '任务派发', icon: Activity }, { id: 'runs', label: 'Agent 运行', icon: Activity }, { id: 'requests', label: '模型请求', icon: Activity }, { id: 'retrieval', label: '检索诊断', icon: Search }, { id: 'files', label: '文件操作', icon: FileCode2 }, { id: 'team', label: '团队与副 Agent', icon: Activity }, { id: 'worker', label: 'Worker 执行', icon: Terminal }, { id: 'context', label: '执行上下文', icon: LayersIcon }, { id: 'events', label: '活动记录', icon: Activity }].map(item => <button key={item.id} className={tab === item.id ? 'active' : ''} onClick={() => setTab(item.id)}><item.icon size={16} />{item.label}{'count' in item && !!item.count && <span>{item.count}</span>}</button>)}</nav>
    {tab === 'workflow' && <TaskWorkflow key={task.id} task={task} project={project} routes={routes} onChanged={updateDetail} onSelectionSaved={() => setTab('overview')} onNotice={onNotice}
      onEvidence={id => { setEvidenceTarget(id); setTab('evidence'); }} onRequest={id => { setRequestFocus(id); setTab('requests'); }} />}
    {tab === 'overview' && <div className="detail-grid"><div className="detail-main">
      {task.state === 'CLOSED' && (task.outcome === 'PARTIAL' || task.outcome === 'BLOCKED') && <DeliveryRecord task={task} />}
      <RepairReplan task={task} onEvidence={id => { setEvidenceTarget(id); setTab('evidence'); }} />
      <section className="card"><SectionHeading title="协作流程" subtitle={task.modeReason || '各阶段按依赖推进，验证与审查结果单独保存。'} /><div className="pipeline">{stages.length ? stages.map((stage, i) => <div className={`pipeline-step ${stage.state?.toLowerCase() || 'pending'}`} key={stage.id}><div className="stage-rail"><span>{['COMPLETED', 'SUCCEEDED'].includes(stage.state || '') ? <Check size={15} /> : String(i + 1).padStart(2, '0')}</span>{i < stages.length - 1 && <i />}</div><div className="stage-content"><div><h3>{stage.title || stage.id}</h3><Badge state={stage.state || 'PENDING'} /></div><p>{stage.role || 'Agent'}{stage.dependencies?.length ? <><span className="dot-sep">·</span>依赖 {stage.dependencies.join('、')}</> : <><span className="dot-sep">·</span>可独立开始</>}</p></div></div>) : <Empty icon={<GitBranch size={25} />} title="计划准备中" description="核心生成的执行阶段将在这里显示。" />}</div></section>
      <section className="card"><SectionHeading title="完成约定" subtitle="验证和独立审查始终以这份约定为准。" />
        <div className="contract-content">
          <h4><Flag size={15} />验收条件</h4><Checklist items={task.contract?.acceptance || []} />
          {!!task.contract?.editSteps?.length && <><h4><ListChecks size={15} />实施与修复的文件步骤</h4><EditStepList steps={task.contract.editSteps} /></>}
          <h4><Terminal size={15} />必要验证</h4><div className="command-stack">{task.contract?.commands?.map((command, i) => <code key={i}><span>$</span> {command}</code>)}</div>
          {!!task.contract?.reviewFiles?.length && <><h4><FolderOpen size={15} />独立审查必读文件</h4><div className="chips">{task.contract.reviewFiles.map(file => <span className="chip mono" key={file}>{file}</span>)}</div></>}
          <h4><FolderOpen size={15} />修改范围</h4><div className="chips">{task.contract?.scope?.map(scope => <span className="chip mono" key={scope}>{scope}</span>)}</div>
        </div>
      </section>
      <TaskMcpAuthorization task={task} connected={connected} onSaved={saved => { updateDetail(saved); onNotice('MCP 授权已保存，已有预算消耗保留，验证与审查需要重新执行'); }} />
      {!!task.mcpAuthorization?.bindings?.length && <section className="card"><SectionHeading title="MCP 固定动作" subtitle="实现、修复及明确确认的职责候选试运行可用；每项参数均以当前授权快照为准。" /><div className="contract-content"><dl className="metadata"><dt>授权版本</dt><dd>{task.mcpAuthorization.version || 1}</dd><dt>工具预算</dt><dd>{mcpOperations.length ? `${task.mcpBudget?.usedCalls || 0} / ${task.mcpBudget?.maxCalls || 0} 次 · ${task.mcpBudget?.committedDurationMs || 0} / ${task.mcpBudget?.maxDurationMs || 0} 毫秒` : `最多 ${task.mcpBudget?.maxCalls || 0} 次 · ${task.mcpBudget?.maxDurationMs || 0} 毫秒`}</dd></dl>{task.mcpAuthorization.bindings.map(binding => { const operation = mcpOperations.find(item => item.actionKey === binding.actionKey); const businessError = operation?.state === 'ACKNOWLEDGED' && operation.result?.isError === true; const notSent = operation?.state === 'RECONCILED' && operation.dispatchState === 'NOT_SENT'; const serviceUnavailable = notSent && operation?.failureCode === 'SERVICE_UNAVAILABLE'; const badgeState = businessError ? 'MCP_BUSINESS_ERROR' : serviceUnavailable ? 'MCP_SERVICE_UNAVAILABLE' : notSent ? 'MCP_NOT_SENT' : operation?.state || 'PENDING'; return <article className="evidence-card" key={binding.actionKey}><div className="evidence-toggle"><div><h3>{binding.serverName || binding.serverId} / {binding.name}</h3><p>{businessError ? 'MCP 服务已返回业务失败；原回执保留，依赖节点等待处理。' : operation?.error || `状态：${operation?.state || '等待模型选择'} · 超时 ${binding.timeoutMs} 毫秒`}</p></div><Badge state={badgeState}>{operation?.state === 'RECONCILED' && !notSent ? '已人工核对' : undefined}</Badge></div><pre className="evidence-output">{JSON.stringify(binding.fixedArguments, null, 2)}</pre><McpSource operation={operation} /></article>; })}</div></section>}
    </div><aside className="detail-aside"><section className="card compact"><h3>根任务预算</h3><div className="budget-number">{used}<span>/ {max} 次</span></div><div className="budget-track"><div className="budget-used" style={{ width: `${Math.min(100, max ? used / max * 100 : 0)}%` }} /><div className="budget-reserve" style={{ width: `${Math.min(100, max ? reserve / max * 100 : 0)}%` }} /></div><div className="legend"><span><i className="emerald" />已调用 {used}</span><span><i className="hatch" />验证预留 {reserve}</span></div><p className="muted-text">调用计入根预算。CLI 会话的内部请求和实际费用以工具可观测能力为准。</p></section>
      {(canResume || showRepair) && <section className="card compact">
        <h3>{canResume || task.state === 'UNKNOWN' ? '恢复与继续' : '修复进度'}</h3>
        {showRepair ? <div className="pending-repair" role="status">
          {repairReason ? <><strong>第 {task.repairRounds} 轮修复待发</strong><p>{repairReason}，本轮已计入两轮上限。</p></>
            : <p>修复记录不完整或与当前任务不符，请核对任务记录。</p>}
          {task.state === 'UNKNOWN' && <p>请先在“核对未知操作”中确认执行结果，再决定是否继续。</p>}
          {canResume && repairReason && <p>调整预算会保留本轮。选择“核验并继续”，核验通过后发起本轮修复。</p>}
          {canResume && <p>授权变化后需重新验证。重新验证会清除待发安排并暂停任务，保留已用轮次。继续后执行验证和独立审查。</p>}
        </div> : <p className="muted-text">先处理当前阻塞。调整预算或重新验证不会抹去此前的执行记录。</p>}
        {canResume && <div className="recovery-actions">
          <button className="button secondary small" onClick={() => setEditBudget(true)}>调整任务预算</button>
          <button className="button secondary small" disabled={!!busy} onClick={() => action('revalidate')}>重新验证当前成果</button>
        </div>}
      </section>}
      <section className="card compact"><h3>执行边界</h3><dl className="metadata"><dt>首选运行器</dt><dd>{route?.name || '尚未配置'}</dd><dt>模型</dt><dd className="mono">{route?.model || '运行器默认'}</dd><dt>硬锁定</dt><dd>{Object.entries(task.locks || {}).length ? Object.entries(task.locks || {}).map(([k, v]) => <div key={k} className="lock-line"><LockKeyhole size={12} />{k}: {v}</div>) : '未设置'}</dd><dt>独立工作目录</dt><dd className="path-text">{task.workspace || '确认计划后创建'}</dd></dl>{task.workspace && window.workbench?.openPath && <button className="text-button" onClick={async () => { try { await window.workbench?.openPath?.(task.workspace!); } catch (e) { onNotice((e as Error).message, true); } }}>打开工作目录<ArrowRight size={14} /></button>}</section>
      <section className="card compact activity-preview"><h3>最近活动</h3>{events.length ? events.slice(-4).reverse().map(event => <div className="mini-event" key={event.id}><span /><div><p>{event.message?.slice(0, 180)}</p><small>{formatTime(event.createdAt)}</small></div></div>) : <p className="muted-text">尚无执行事件。确认计划后开始记录。</p>}<button className="text-button" onClick={() => setTab('events')}>查看完整记录<ArrowRight size={14} /></button></section>
    </aside></div>}
    {tab === 'evidence' && <div className="evidence-page"><div className="review-banner"><div className="review-icon"><ShieldCheck size={26} /></div><div><h2>独立审查</h2><p>通过独立会话和审查目录验证交付，保留原始证据。</p></div><Badge state={task.review?.status || 'PENDING'} /></div>
      <ChangedChecks task={task} />
      {task.review?.output && <pre className="review-output">{task.review.output}</pre>}
      {task.issues?.length ? <div className="card issue-list"><h3>需要关注的问题</h3>{task.issues.map((issue, i) => <p key={i}><TriangleAlert size={15} />{typeof issue === 'string' ? issue : issue.message || issue.title || JSON.stringify(issue)}</p>)}</div> : null}
      <SectionHeading title="验证证据" subtitle="失败、复现和后续成功分别保留，不覆盖历史结果。" />
      {evidence.length ? <div className="evidence-list">{evidence.map(item => <EvidenceCard key={item.id} item={item} task={task} target={item.id === evidenceTarget} />)}</div> : <section className="card"><Empty icon={<ListChecks size={28} />} title="尚未产生验证证据" description="基线检查、实现后验证与独立审查将在执行过程中逐条记录。" /></section>}</div>}
    {tab === 'diff' && (task.diffViewProtocolVersion === 1 ? <DiffView key={task.id} taskId={task.id} taskVersion={task.version} workspace={task.workspace} /> : <section className="card diff-card"><SectionHeading title="工作目录差异" subtitle={`内容版本 ${shortHash(diff?.version || task.version)} · ${diff?.workspace || task.workspace || '尚未创建工作目录'}`} />{diffError ? <div className="form-error">{diffError}</div> : !diff ? <div className="loading-content">正在读取代码差异…</div> : diff.diff ? <div className="diff-lines">{diff.diff.split('\n').map((line, i) => <div key={i} className={line.startsWith('+++') || line.startsWith('---') || line.startsWith('diff ') || line.startsWith('@@') ? 'diff-header' : line.startsWith('+') ? 'diff-add' : line.startsWith('-') ? 'diff-remove' : ''}><span className="diff-number">{i + 1}</span><code>{line || ' '}</code></div>)}</div> : <Empty icon={<FileCode2 size={27} />} title="当前没有代码差异" description="Agent 对任务工作目录的修改会出现在这里。" />}</section>)}
    {tab === 'runs' && <AgentRuns key={task.id} endpoint={`/tasks/${task.id}/agent-runs`} onEvidence={id => { setEvidenceTarget(id); setTab('evidence'); }} />}
    {tab === 'dispatch' && <TaskExecutions key={task.id} taskId={task.id} />}
    {tab === 'checkpoints' && <Checkpoints key={task.id} taskId={task.id} taskVersion={task.version} taskState={task.state} revision={task.updatedAt} onSaved={async () => { updateDetail(await api<Task>(`/tasks/${task.id}`)); }} onNotice={onNotice} />}
    {tab === 'integration' && task.integrationQueueProtocolVersion === 1 && <RepositoryIntegrationQueue key={task.id}
      taskId={task.id} bindingId={task.execution?.repositoryBindingId || ''} connected={connected} onNotice={onNotice} />}
    {tab === 'terminal' && <TaskTerminals key={task.id} task={task} onChanged={async () => {
      const id = task.id;
      const detail = await api<Task>(`/tasks/${id}`);
      if (detail.id !== id) throw new Error('任务刷新响应与原任务不一致');
      updateDetail(detail);
    }} />}
    {tab === 'requests' && <ModelRequests key={`${task.id}-${requestFocus}`} taskId={task.id} initialQuery={requestFocus}
      onDiagnostic={id => { setDiagnosticFocus(id); setTab('retrieval'); }} />}
    {tab === 'retrieval' && <RetrievalDiagnostics key={`${task.id}-${diagnosticFocus}`} taskId={task.id} projectId={task.projectId} initialDiagnosticId={diagnosticFocus}
      onRequest={id => { setRequestFocus(id); setTab('requests'); }} />}
    {tab === 'files' && <FileToolOperations key={task.id} taskId={task.id} onRequest={id => { setRequestFocus(id); setTab('requests'); }} />}
    {tab === 'worker' && <>{(task.workspaceWriteLeaseId || task.workspaceWriteHistoryPresent) && <WorkspaceWrites key={`writes-${task.id}`} taskId={task.id} />}<WorkerActivity key={task.id} taskId={task.id} onEvidence={id => { setEvidenceTarget(id); setTab('evidence'); }} /></>}
    {tab === 'team' && <TeamPanel key={task.id} taskId={task.id} onEvidence={id => { setEvidenceTarget(id); setTab('evidence'); }} />}
    {tab === 'context' && <section>{!!task.retrievalSelection?.length && <section aria-label="用户选定的检索资料" className="task-retrieval-selection"><SectionHeading title="用户选定的检索资料" subtitle={`已固定 ${task.retrievalSelection.length} 项。是否进入具体请求，以模型请求记录为准。`} action={<button className="text-button" onClick={() => setTab('requests')}>查看模型请求<ArrowRight size={14} /></button>} /><RetrievalSelectionList items={task.retrievalSelection} /><button type="button" className="text-button" onClick={() => { setDiagnosticFocus(`query:${task.retrievalSelection![0].queryId}`); setTab('retrieval'); }}>查看检索诊断<ArrowRight size={14} /></button></section>}<SectionHeading title="本次执行使用的上下文" subtitle="查看选入的资料、来源与固定版本；项目之间保持知识隔离。" />{task.context?.length ? <div className="context-list">{task.context.map((entry, i) => <article className="card context-card" key={entry.id || i}><div className="inline-meta"><span className="chip">{entry.kind || '上下文'}</span><code>{shortHash(entry.version)}</code></div><p>{entry.content}</p><small>来源 · {entry.source || '核心记录'}</small></article>)}</div> : <section className="card"><Empty icon={<LayersIcon size={27} />} title="上下文清单待生成" description="任务启动时会固定完成约定、代码基线和有效记忆。" /></section>}</section>}
    {tab === 'events' && <section className="card events-card"><SectionHeading title="执行活动" subtitle="展示最近 500 条事件，完整历史保存在核心与交付包中。" action={<input className="small-search" value={eventFilter} onChange={e => setEventFilter(e.target.value)} placeholder="筛选记录…" />} />{events.length ? <div className="event-list">{events.filter(e => `${e.message} ${e.type}`.toLowerCase().includes(eventFilter.toLowerCase())).map(event => <div className="event-row" key={event.id}><time>{formatTime(event.createdAt)}</time><span className="event-type">{event.type}</span><pre>{event.message}</pre><small>#{event.id}</small></div>)}</div> : <Empty icon={<Activity size={28} />} title="等待第一条活动记录" description="所有执行状态变化和工具活动会按顺序保存在这里。" />}</section>}
    {editBudget && canResume && <BudgetDialog task={task} onClose={() => setEditBudget(false)} onSaved={async () => { updateDetail(await api<Task>(`/tasks/${task.id}`)); onNotice('预算已更新，根任务累计用量保留'); }} />}
    {pausePrompt && <Modal title="先暂停当前执行" description="需求或前提变化时，建议先暂停。确认任务已暂停后，再选择「停止投入」记录原因和恢复条件。" onClose={() => setPausePrompt(null)}>
      {pauseChanged && <p className="form-error" role="alert">执行已变化，请返回任务核对当前进度。</p>}
      <footer>
        <button className="button secondary" onClick={() => setPausePrompt(null)}>返回任务</button>
        <button className="button primary" disabled={!!pauseChanged || !connected || !!busy}
          onClick={() => {
            if (pausePrompt.connection !== currentConnection()) return;
            setPausePrompt(null);
            void action('pause', { expectedTaskExecutionId: pausePrompt.executionId ?? '' });
          }}>暂停任务</button>
      </footer>
    </Modal>}
    {delivery && <DeliveryDialog task={task} outcome={delivery} connected={connected} onClose={() => setDelivery(null)} onSaved={saved => {
      updateDetail(saved);
      setDelivery(null);
      setTab('overview');
      onNotice(saved.outcome === 'BLOCKED' ? '已记录停止原因和恢复条件，可导出当前成果' : '已保存部分交付记录，可导出当前成果');
    }} />}
    {reconcile && <TaskReconciliationDialog task={task} connected={connected} onClose={() => setReconcile(false)} onSaved={async signal => {
      const connection = currentConnection(), id = task.id;
      try {
        const detail = await api<Task>(`/tasks/${encodeURIComponent(id)}`, { signal });
        if (signal.aborted || connection !== currentConnection()) return;
        if (detail.id !== id) throw new Error('任务刷新响应与原任务不一致');
        updateDetail(detail); onNotice('人工核对已记录，请检查状态后继续任务');
      } catch {
        if (!signal.aborted && connection === currentConnection()) onNotice('人工核对已提交，但任务状态刷新失败。核对记录仍保留，请刷新任务状态后继续。', true);
      }
    }} />}
  </div>;
}

function LayersIcon(props: { size?: number }) { return <ClipboardCheck {...props} />; }
function McpSource({ operation }: { operation?: McpOperation }) {
  return operation?.agentRunId ? <p className="mcp-source">实际执行运行 <code>{operation.agentRunId}</code><br />原模型请求 <code>{operation.modelRequestId}</code><br />原工具调用 <code>{operation.toolCallId}</code>{operation.workspaceWriteLeaseId && <><br />现场写入保护 <code>{operation.workspaceWriteLeaseId}</code></>}</p> : null;
}
function EvidenceCard({ item, task, target = false }: { item: Evidence; task: Task; target?: boolean }) {
  const invalidated = task.invalidatedEvidence?.includes(item.id);
  const record = item.roundtable?.schemaVersion === 1 ? item.roundtable : undefined;
  const writer = writerTitle(item);
  const title = record ? roundtableTitle(record, item.role) : writer || item.command || kindLabel(item.kind || item.stage || '执行记录');
  const [open, setOpen] = useState(target);
  const reference = useRef<HTMLElement>(null);
  useEffect(() => {
    if (target) { setOpen(true); reference.current?.scrollIntoView({ block: 'center' }); reference.current?.focus({ preventScroll: true }); }
  }, [target]);
  return <article ref={reference} tabIndex={-1} className={`evidence-card ${open ? 'expanded' : ''}`}>
    <button onClick={() => setOpen(!open)} className="evidence-toggle" aria-expanded={open}>
      <div className={`evidence-symbol ${item.exitCode === 0 ? 'good' : item.exitCode !== undefined ? 'bad' : ''}`}>{item.exitCode === 0 ? <Check size={18} /> : <Terminal size={18} />}</div>
      <div><h3>{title}</h3><p>{kindLabel(item.kind || item.stage || '验证')}<span>·</span>版本 {shortHash(item.version)}<span>·</span>{formatTime(item.createdAt)}</p></div>
      {(item.kind === 'AGENT' || item.kind === 'REVIEW') && item.status === 'PASSED' && item.exitCode === 0
        ? <Badge state="RECORDED">已答复</Badge>
        : <Badge state={item.status || (item.exitCode === 0 ? 'PASSED' : item.exitCode !== undefined ? 'FAILED' : 'PENDING')} />}
      <ChevronDown size={16} className={open ? 'rotated' : ''} />
    </button>
    {invalidated && <p className="evidence-invalidated muted-text">此成果已随撤销失效，原结果保留供历史核对。当前现场需要重新验证。</p>}
    {open && record && <RoundtableEvidence task={task} record={record} item={item} />}
    {open && writer && !invalidated && <VerificationTimeline task={task} writer={item} />}
    {open && item.kind === 'REPRODUCTION' && <ReproductionDetails item={item} />}
    {open && ['VERIFICATION', 'REPRODUCTION'].includes(item.kind || '') && <BaselineComparison task={task} check={item} />}
    {open && writer && !!task.contract?.editSteps?.length && <EditReceipts steps={task.contract.editSteps} receipts={item.editStepReceipts} />}
    {open && <pre className="evidence-output">{item.output || '该记录未提供文本输出。'}</pre>}
  </article>;
}

function BudgetDialog({ task, onClose, onSaved }: { task: Task; onClose: () => void; onSaved: () => Promise<void> }) {
  const [max, setMax] = useState(task.budget?.maxCalls || 128);
  const [reserve, setReserve] = useState(task.budget?.reserveCalls || 6);
  const [error, setError] = useState(''); const [saving, setSaving] = useState(false);
  return <Modal title="调整根任务预算" description={`此前已使用 ${task.budget?.usedCalls || 0} 次调用，累计计数不会重置。`} onClose={onClose}><form onSubmit={async e => { e.preventDefault(); setSaving(true); setError(''); try { if (reserve >= max) throw new Error('验证预留必须小于总预算'); await api(`/tasks/${task.id}/budget`, { method: 'POST', body: JSON.stringify({ maxCalls: max, reserveCalls: reserve }) }); await onSaved(); onClose(); } catch (e) { setError((e as Error).message); } finally { setSaving(false); } }}><div className="form-body"><Field label="总调用预算"><input type="number" min={Math.max(2, task.budget?.usedCalls || 0)} max={1000} value={max} onChange={e => setMax(Number(e.target.value))} /></Field><Field label="验证与审查预留"><input type="number" min={1} max={999} value={reserve} onChange={e => setReserve(Number(e.target.value))} /></Field>{error && <div className="form-error" role="alert">{error}</div>}</div><footer><button className="button secondary" type="button" onClick={onClose}>取消</button><SaveButton busy={saving}>更新预算</SaveButton></footer></form></Modal>;
}
