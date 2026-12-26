import { useEffect, useRef, useState } from 'react';
import { Plus, RefreshCw, ShieldCheck, TriangleAlert } from 'lucide-react';
import { ApiError, api, currentConnection } from './api';
import { readBrowserValue, writeBrowserValue } from './browser-storage';
import type { Connection, Task } from './types';
import { Field, Modal, SaveButton, SectionHeading } from './ui';

type McpTool = {
  serverId: string; serverName: string; identity: string; name: string; configVersion: number;
  definitionVersion: string; inputSchema: Record<string, unknown>; available: boolean; disabledReason?: string; description?: string;
};
type McpActionDraft = McpTool & { rowId: number; argumentsText: string; timeoutMs: number };
type McpBindingInput = {
  serverId: string; name: string; configVersion: number; definitionVersion: string;
  fixedArguments: Record<string, unknown>; timeoutMs: number;
};
type McpAuthorizationInput = { expectedVersion: number; mcpBindings: McpBindingInput[]; mcpBudget: { maxCalls: number; maxDurationMs: number } };
type TaskFacts = { task: Task; version: number; bindings: McpActionDraft[]; maxCalls: number; maxDurationMs: number; usedCalls: number; committedDurationMs: number };
type PendingAuthorization = {
  input: McpAuthorizationInput; actions: McpActionDraft[];
  before: { state: string; modelBudget: Task['budget']; usedCalls: number; committedDurationMs: number };
};
type PendingRecord = PendingAuthorization | { invalid: true };
type McpOperationFact = {
  id: string; taskId: string; projectId: string; serverId: string; serverName?: string; identity: string; tool: string;
  actionKey?: string; authorizationVersion?: number; state: string; dispatchState: string; stopState: string;
  agentRunId?: string; modelRequestId?: string; toolCallId?: string; taskExecutionId?: string; dispatchActionId?: string;
  workspaceWriteLeaseId?: string; error?: string; result?: { isError?: boolean };
};

const editableStates = new Set(['DRAFT', 'PAUSED', 'WAITING_INPUT', 'FAILED', 'AWAITING_ACCEPTANCE']);
const pendingAuthorizations = new WeakMap<Connection, Map<string, PendingRecord>>();
const object = (value: unknown): value is Record<string, unknown> => !!value && typeof value === 'object' && !Array.isArray(value);
const integer = (value: unknown, minimum: number, maximum = Number.MAX_SAFE_INTEGER): value is number => Number.isSafeInteger(value) && Number(value) >= minimum && Number(value) <= maximum;
const text = (value: unknown): value is string => typeof value === 'string' && !!value.trim();
const toolKey = (tool: { serverId: string; name: string }) => JSON.stringify([tool.serverId, tool.name]);
const sameTool = (left: McpTool, right: McpTool) => toolKey(left) === toolKey(right) && left.identity === right.identity && left.configVersion === right.configVersion && left.definitionVersion === right.definitionVersion;
const rootOf = (taskId: string) => `/tasks/${encodeURIComponent(taskId)}`;

function pendingKey(connection: Connection, task: Task) {
  return `workbench-pending-mcp-authorization:${JSON.stringify([connection.baseUrl, task.projectId, task.id])}`;
}

function readPending(connection: Connection, task: Task): PendingRecord | undefined {
  const remembered = pendingAuthorizations.get(connection)?.get(task.id);
  if (remembered) return remembered;
  const stored = readBrowserValue('sessionStorage', pendingKey(connection, task));
  if (!stored || stored === 'null') return undefined;
  try {
    const value: unknown = JSON.parse(stored);
    if (!object(value) || !object(value.input) || !object(value.before) || !Array.isArray(value.actions)
      || !integer(value.input.expectedVersion, 1) || !Array.isArray(value.input.mcpBindings) || value.input.mcpBindings.length > 16
      || value.actions.length !== value.input.mcpBindings.length || !object(value.input.mcpBudget)
      || !integer(value.input.mcpBudget.maxCalls, 1, 64) || !integer(value.input.mcpBudget.maxDurationMs, 1000, 3600000)
      || !text(value.before.state) || !integer(value.before.usedCalls, 0) || !integer(value.before.committedDurationMs, 0)
      || (value.before.modelBudget !== undefined && !object(value.before.modelBudget))) return { invalid: true };
    for (const item of value.input.mcpBindings) {
      if (!object(item) || !text(item.serverId) || !text(item.name) || !integer(item.configVersion, 1) || !text(item.definitionVersion)
        || !object(item.fixedArguments) || !integer(item.timeoutMs, 1000, 60000)) return { invalid: true };
    }
    for (const item of value.actions) {
      if (!object(item) || !text(item.serverId) || !text(item.name) || !text(item.identity) || !integer(item.configVersion, 1) || !text(item.definitionVersion)) return { invalid: true };
    }
    return value as unknown as PendingAuthorization;
  } catch { return { invalid: true }; }
}

function rememberPending(connection: Connection, task: Task, pending?: PendingAuthorization) {
  const records = pendingAuthorizations.get(connection) || new Map<string, PendingRecord>();
  if (pending) records.set(task.id, pending); else records.delete(task.id);
  pendingAuthorizations.set(connection, records);
  return writeBrowserValue('sessionStorage', pendingKey(connection, task), JSON.stringify(pending ?? null));
}

function canonical(value: unknown): string {
  if (Array.isArray(value)) return `[${value.map(canonical).join(',')}]`;
  if (object(value)) return `{${Object.keys(value).sort().map(key => `${JSON.stringify(key)}:${canonical(value[key])}`).join(',')}}`;
  if (typeof value === 'number' && !Number.isFinite(value)) throw new Error('固定参数必须使用有限数值。');
  return JSON.stringify(value) ?? 'null';
}

function requireTools(value: unknown): McpTool[] {
  if (!object(value) || !Array.isArray(value.tools)) throw new Error('MCP 工具清单格式无效，请重新读取。');
  const seen = new Set<string>();
  return value.tools.map(item => {
    if (!object(item) || !text(item.serverId) || !text(item.serverName) || !text(item.identity) || !text(item.name)
      || !integer(item.configVersion, 1) || typeof item.definitionVersion !== 'string' || !object(item.inputSchema) || typeof item.available !== 'boolean'
      || (item.available && !text(item.definitionVersion))) throw new Error('MCP 工具缺少真实服务身份、配置版本或参数定义，请重新探测。');
    const tool = item as McpTool, key = toolKey(tool);
    if (seen.has(key)) throw new Error('MCP 工具清单存在重复服务与工具，不能确认授权。');
    seen.add(key); return tool;
  });
}

function requireOperations(value: unknown, task: Task): McpOperationFact[] {
  if (!Array.isArray(value)) throw new Error('原 MCP 操作清单格式无效，不能省略历史事实。');
  const seen = new Set<string>();
  return value.map(item => {
    if (!object(item) || !text(item.id) || seen.has(item.id) || item.taskId !== task.id || item.projectId !== task.projectId
      || !text(item.serverId) || !text(item.identity) || !text(item.tool) || !text(item.state) || !text(item.dispatchState) || !text(item.stopState)
      || (item.actionKey !== undefined && !text(item.actionKey)) || (item.authorizationVersion !== undefined && !integer(item.authorizationVersion, 1))
      || (item.serverName !== undefined && typeof item.serverName !== 'string') || (item.error !== undefined && typeof item.error !== 'string')
      || (item.result !== undefined && (!object(item.result) || (item.result.isError !== undefined && typeof item.result.isError !== 'boolean')))
      || ['agentRunId', 'modelRequestId', 'toolCallId', 'taskExecutionId', 'dispatchActionId', 'workspaceWriteLeaseId'].some(key => item[key] !== undefined && typeof item[key] !== 'string')) throw new Error('原 MCP 操作身份、来源或状态无效，不能部分读取。');
    seen.add(item.id); return item as McpOperationFact;
  });
}

function requireTaskFacts(value: unknown, task: Task): TaskFacts {
  if (!object(value) || value.id !== task.id || value.projectId !== task.projectId || !text(value.state)
    || !text(value.title) || typeof value.goal !== 'string' || !text(value.mode)) throw new Error('任务详情格式或任务身份不一致，请重新读取。');
  if (!object(value.routeSnapshot) || value.routeSnapshot.engine !== 'API') throw new Error('当前任务需要 API 运行路由才能重新授权 MCP 固定动作。');
  if (value.mcpAuthorization !== undefined && !object(value.mcpAuthorization)) throw new Error('原 MCP 授权格式无效。');
  const authorization = object(value.mcpAuthorization) ? value.mcpAuthorization : {};
  const version = authorization.version ?? 1;
  if (!integer(version, 1) || (authorization.projectId !== undefined && authorization.projectId !== task.projectId)
    || (authorization.mode !== undefined && authorization.mode !== 'FIXED_ARGUMENTS')
    || (authorization.bindings !== undefined && !Array.isArray(authorization.bindings))) throw new Error('原 MCP 授权版本、项目或动作清单无效。');
  const bindings = (authorization.bindings ?? []) as unknown[];
  if (bindings.length > 16) throw new Error('原 MCP 固定动作清单超过 16 项，不能部分加载。');
  const keys = new Set<string>();
  const actions = bindings.map((item, index) => {
    if (!object(item) || !text(item.serverId) || !text(item.serverName) || !text(item.identity) || !text(item.name)
      || !integer(item.configVersion, 1) || !text(item.definitionVersion) || !object(item.fixedArguments)
      || !object(item.inputSchema) || !integer(item.timeoutMs, 1000, 60000) || !text(item.actionKey) || keys.has(item.actionKey)) throw new Error('原 MCP 动作缺少完整快照或动作身份，不能部分加载。');
    keys.add(item.actionKey);
    return { ...item, available: true, rowId: index + 1, argumentsText: JSON.stringify(item.fixedArguments, null, 2) } as McpActionDraft;
  });
  if (value.mcpBudget !== undefined && !object(value.mcpBudget)) throw new Error('原 MCP 工具预算格式无效。');
  const budget = object(value.mcpBudget) ? value.mcpBudget : {};
  const maxCalls = budget.maxCalls ?? 8, maxDurationMs = budget.maxDurationMs ?? 240000, usedCalls = budget.usedCalls ?? 0, committedDurationMs = budget.committedDurationMs ?? 0;
  if (!integer(maxCalls, 1, 64) || !integer(maxDurationMs, 1000, 3600000) || !integer(usedCalls, 0, maxCalls) || !integer(committedDurationMs, 0, maxDurationMs)) throw new Error('原 MCP 工具预算或累计消耗无效。');
  return { task: value as unknown as Task, version, bindings: actions, maxCalls, maxDurationMs, usedCalls, committedDurationMs };
}

function requireArguments(source: string): Record<string, unknown> {
  let value: unknown;
  try { value = JSON.parse(source); } catch { throw new Error('固定参数必须是完整有效的 JSON 对象。'); }
  if (!object(value)) throw new Error('固定参数必须是 JSON 对象，不能使用数组或空值。');
  const inspect = (item: unknown, depth: number) => {
    if (depth > 16) throw new Error('固定参数嵌套超过 16 层。');
    if (object(item)) for (const [key, child] of Object.entries(item)) {
      if (/api.?key|token|password|secret|authorization|credential/i.test(key)) throw new Error('固定参数不能保存凭据，请使用服务独立会话凭据。');
      inspect(child, depth + 1);
    }
    else if (Array.isArray(item)) item.forEach(child => inspect(child, depth + 1));
  };
  inspect(value, 0);
  if (new TextEncoder().encode(canonical(value)).length > 16384) throw new Error('单个固定动作的 JSON 参数不能超过 16 KiB。');
  return value;
}

function confirmedSave(value: unknown, pending: PendingRecord, task: Task): Task {
  if ('invalid' in pending) throw new Error('本机待核对授权记录不完整，无法确认原提交结果。');
  if (!object(value) || !object(value.mcpAuthorization) || value.mcpAuthorization.mode !== 'FIXED_ARGUMENTS'
    || value.mcpAuthorization.projectId !== task.projectId || !text(value.mcpAuthorization.createdAt)
    || !integer(value.mcpAuthorization.version, 1) || !Array.isArray(value.mcpAuthorization.bindings)
    || !object(value.mcpBudget) || !integer(value.mcpBudget.maxCalls, 1, 64) || !integer(value.mcpBudget.maxDurationMs, 1000, 3600000)
    || !integer(value.mcpBudget.usedCalls, 0) || !integer(value.mcpBudget.committedDurationMs, 0)) throw new Error('任务没有返回完整的授权保存事实。');
  const facts = requireTaskFacts(value, task), { input, before, actions } = pending;
  const bindings = facts.bindings.map(item => ({ serverId: item.serverId, name: item.name, configVersion: item.configVersion,
    definitionVersion: item.definitionVersion, fixedArguments: requireArguments(item.argumentsText), timeoutMs: item.timeoutMs }));
  if (facts.version !== input.expectedVersion + 1 || canonical(bindings) !== canonical(input.mcpBindings)
    || facts.bindings.some((item, index) => !sameTool(item, actions[index]))
    || facts.maxCalls !== input.mcpBudget.maxCalls || facts.maxDurationMs !== input.mcpBudget.maxDurationMs
    || facts.usedCalls !== before.usedCalls || facts.committedDurationMs !== before.committedDurationMs
    || canonical(facts.task.budget) !== canonical(before.modelBudget)
    || facts.task.state !== (before.state === 'DRAFT' ? 'DRAFT' : 'PAUSED')
    || facts.task.verification?.status !== 'NOT_RUN' || facts.task.review?.status !== 'NOT_RUN') throw new Error('当前任务事实尚不能确认这次授权已完整保存。');
  return facts.task;
}

export function TaskMcpAuthorization({ task, connected, onSaved }: { task: Task; connected: boolean; onSaved: (task: Task) => void }) {
  const [open, setOpen] = useState(false);
  const allowed = editableStates.has(task.state), apiRoute = task.routeSnapshot?.engine === 'API';
  if (task.contract?.editSteps?.length) return <p className="form-note">实施和修复已限定为完成约定中的文件步骤，MCP 固定动作不可用。</p>;
  return <section className="card" aria-label="根任务 MCP 授权">
    <SectionHeading title="MCP 动作授权" subtitle="可为没有绑定的任务添加固定动作，也可重新确认现有动作与工具预算。" />
    <div className="contract-content"><p className="form-note">当前 {task.mcpAuthorization?.bindings?.length || 0} 项固定动作 · 授权版本 {task.mcpAuthorization?.version ?? 1}。保存后需重新验证与审查。</p>
      {!apiRoute && <p className="form-note">当前路由不支持 MCP 固定动作，请使用 API 运行路由。</p>}
      {!allowed && <p className="form-note">任务处于待确认计划、已暂停、需要处理、执行失败或待验收状态时可修改授权；旧执行与未决动作必须先停止并核对。</p>}
      <button type="button" className="button secondary small" disabled={!connected || !apiRoute || !allowed} onClick={() => setOpen(true)}><ShieldCheck size={15} />重新授权 MCP 动作</button>
    </div>
    {open && <TaskMcpAuthorizationDialog task={task} connected={connected} onClose={() => setOpen(false)} onSaved={onSaved} />}
  </section>;
}

function TaskMcpAuthorizationDialog({ task, connected, onClose, onSaved }: { task: Task; connected: boolean; onClose: () => void; onSaved: (task: Task) => void }) {
  const [source] = useState(currentConnection), connection = currentConnection();
  const [facts, setFacts] = useState<TaskFacts | null>(null), [tools, setTools] = useState<McpTool[]>([]), [actions, setActions] = useState<McpActionDraft[]>([]);
  const [maxCalls, setMaxCalls] = useState(8), [maxDurationMs, setMaxDurationMs] = useState(240000), [selection, setSelection] = useState('');
  const [consent, setConsent] = useState(false), [loading, setLoading] = useState(true), [saving, setSaving] = useState(false), [error, setError] = useState('');
  const [operations, setOperations] = useState<McpOperationFact[] | null>(null), [operationLimit, setOperationLimit] = useState(100), [storageAvailable, setStorageAvailable] = useState(true);
  const [needsRefresh, setNeedsRefresh] = useState(false), [uncertain, setUncertain] = useState(false), [refresh, setRefresh] = useState(0);
  const epoch = useRef(0), readController = useRef<AbortController | null>(null), submission = useRef<AbortController | null>(null);
  const draftInitialized = useRef(false), nextRow = useRef(1), manualRequired = useRef(!connected), alive = useRef(false);
  const sourcePending = () => readPending(source, task);
  const [hasPendingAtOpen] = useState(() => !!sourcePending());
  const pending = useRef<PendingRecord | undefined>(sourcePending());
  const sourceValid = connected && connection === source;

  function finish(saved: Task) {
    rememberPending(source, task); pending.current = undefined; setUncertain(false); setSaving(false);
    onSaved(saved); onClose();
  }

  useEffect(() => {
    alive.current = true;
    const controller = new AbortController(), requestEpoch = ++epoch.current;
    readController.current = controller;
    const current = () => alive.current && !controller.signal.aborted && epoch.current === requestEpoch && source === currentConnection();
    const invalidate = () => {
      ++epoch.current; controller.abort(); submission.current?.abort(); manualRequired.current = true;
      setFacts(null); setOperations(null); setConsent(false); setLoading(false); setSaving(false); setNeedsRefresh(true);
      if (pending.current) setUncertain(true);
    };
    const visibility = () => { if (document.visibilityState === 'hidden') invalidate(); };
    window.addEventListener('pagehide', invalidate); window.addEventListener('offline', invalidate); document.addEventListener('visibilitychange', visibility);
    setConsent(false); setFacts(null); setOperations(null); setLoading(false);
    if (!connected || source !== connection) { manualRequired.current = true; setNeedsRefresh(true); }
    if (pending.current) setUncertain(true);
    if (sourceValid && !manualRequired.current) {
      setLoading(true); setError('');
      queueMicrotask(() => {
        if (!current()) return;
        void (async () => {
          try {
            if (pending.current) {
              const value = await api<unknown>(rootOf(task.id), { signal: controller.signal, cache: 'no-store' });
              if (!current()) return;
              const saved = confirmedSave(value, pending.current, task); finish(saved); return;
            }
            const [detail, available, history] = await Promise.all([
              api<unknown>(rootOf(task.id), { signal: controller.signal, cache: 'no-store' }),
              api<unknown>(`/mcp/task-tools?projectId=${encodeURIComponent(task.projectId)}`, { signal: controller.signal, cache: 'no-store' }),
              api<unknown>(`${rootOf(task.id)}/mcp-operations`, { signal: controller.signal, cache: 'no-store' }),
            ]);
            if (!current()) return;
            const next = requireTaskFacts(detail, task), candidates = requireTools(available), originalOperations = requireOperations(history, task);
            if (!editableStates.has(next.task.state)) throw new Error('任务状态已变化，请等待执行停止后重新读取。');
            setFacts(next); setTools(candidates); setOperations(originalOperations); setOperationLimit(100); setNeedsRefresh(false);
            if (!draftInitialized.current) {
              draftInitialized.current = true; nextRow.current = next.bindings.length + 1;
              setActions(next.bindings); setMaxCalls(next.maxCalls); setMaxDurationMs(next.maxDurationMs);
            }
          } catch (failure) {
            if (current()) {
              setFacts(null); setNeedsRefresh(true);
              setError(pending.current ? `${failure instanceof Error ? failure.message : '无法读取任务事实'} 仅能再次读取任务核对结果，不能重发授权。` : failure instanceof Error ? failure.message : '无法读取 MCP 授权。');
            }
          } finally { if (current()) setLoading(false); }
        })();
      });
    }
    return () => {
      alive.current = false; ++epoch.current; controller.abort(); submission.current?.abort();
      window.removeEventListener('pagehide', invalidate); window.removeEventListener('offline', invalidate); document.removeEventListener('visibilitychange', visibility);
    };
  }, [connected, connection, task.id, refresh]);

  function readAgain() {
    if (!sourceValid || submission.current) return;
    ++epoch.current; readController.current?.abort(); setConsent(false); setFacts(null); setOperations(null); setNeedsRefresh(true);
    manualRequired.current = false; setRefresh(value => value + 1);
  }
  function changeAction(rowId: number, change: Partial<McpActionDraft>) {
    setConsent(false); setActions(current => current.map(item => item.rowId === rowId ? { ...item, ...change } : item));
  }
  function input(): McpAuthorizationInput {
    if (!facts || !editableStates.has(facts.task.state)) throw new Error('请重新读取当前任务与授权版本。');
    if (actions.length > 16) throw new Error('固定动作最多 16 项。');
    if (!integer(maxCalls, Math.max(1, facts.usedCalls), 64) || !integer(maxDurationMs, Math.max(1000, facts.committedDurationMs), 3600000)) throw new Error('工具预算超出范围，或低于已有调用和时长承诺。');
    const seen = new Set<string>();
    const mcpBindings = actions.map((action, index) => {
      const candidate = tools.find(tool => toolKey(tool) === toolKey(action));
      if (!candidate?.available || !sameTool(candidate, action)) throw new Error(`动作 ${index + 1} 的服务或工具定义已变化，请明确采用当前定义或移除动作。`);
      if (!integer(action.timeoutMs, 1000, 60000)) throw new Error(`动作 ${index + 1} 的超时必须为 1000 至 60000 毫秒的整数。`);
      const fixedArguments = requireArguments(action.argumentsText), key = canonical({ serverId: action.serverId, name: action.name, fixedArguments });
      if (seen.has(key)) throw new Error('相同服务、工具与固定参数不能重复授权。');
      seen.add(key);
      return { serverId: action.serverId, name: action.name, configVersion: action.configVersion, definitionVersion: action.definitionVersion, fixedArguments, timeoutMs: action.timeoutMs };
    });
    return { expectedVersion: facts.version, mcpBindings, mcpBudget: { maxCalls, maxDurationMs } };
  }
  let draftError = '';
  try { if (facts) input(); } catch (failure) { draftError = failure instanceof Error ? failure.message : '授权内容无效。'; }
  const ready = sourceValid && !!facts && !needsRefresh && !loading && !saving && !uncertain && !pending.current;
  const locked = !sourceValid || loading || saving || uncertain;
  function close() { if (!submission.current && !saving) onClose(); }

  return <Modal title="重新授权 MCP 固定动作" description="请核对完整动作清单、参数与工具预算，再确认保存新的授权版本。" wide scrollable onClose={close}>
    <form onSubmit={async event => {
      event.preventDefault();
      if (submission.current || pending.current) return;
      if (!ready || !consent || source !== currentConnection() || readController.current?.signal.aborted) {
        setConsent(false); setError('请重新读取当前任务并确认完整动作清单。'); return;
      }
      let body: McpAuthorizationInput;
      try { body = input(); } catch (failure) { setConsent(false); setError((failure as Error).message); return; }
      const attempt: PendingAuthorization = { input: body, actions: structuredClone(actions), before: {
        state: facts!.task.state, modelBudget: facts!.task.budget, usedCalls: facts!.usedCalls, committedDurationMs: facts!.committedDurationMs,
      } };
      setStorageAvailable(rememberPending(source, task, attempt)); pending.current = attempt;
      const controller = new AbortController(), requestEpoch = epoch.current; submission.current = controller;
      const current = () => alive.current && !controller.signal.aborted && epoch.current === requestEpoch && source === currentConnection();
      setSaving(true); setConsent(false); setError('');
      try {
        const result = await api<unknown>(`${rootOf(task.id)}/mcp-authorization`, { method: 'POST', signal: controller.signal, body: JSON.stringify(body) });
        if (!current()) return;
        const saved = confirmedSave(result, attempt, task); finish(saved);
      } catch (failure) {
        if (current()) {
          setFacts(null); setNeedsRefresh(true);
          if (failure instanceof ApiError && [400, 401, 403, 404, 409, 422].includes(failure.status)) {
            rememberPending(source, task); pending.current = undefined;
            setError(`${failure.message}。草稿已保留，请重新读取当前版本并再次确认完整动作清单。`);
          } else {
            setUncertain(true);
            setError('授权响应丢失或格式无效，保存结果尚未确认。请读取任务事实核对结果；不会自动重发授权。');
          }
        }
      } finally {
        if (submission.current === controller) submission.current = null;
        if (current()) setSaving(false);
      }
    }}><div className="form-body">
      <div className="info-box"><TriangleAlert size={19} /><div><b>固定动作可能产生外部副作用</b><p>实现、修复及明确确认的职责候选试运行可选择这些完整固定参数。保存授权不会调用模型或 MCP 工具；非草稿任务将保持暂停，验证与审查重置为尚未执行。已有模型调用、MCP 调用和时长承诺继续保留。</p></div></div>
      <button type="button" className="button secondary small" disabled={!sourceValid || loading || saving} onClick={readAgain}><RefreshCw size={14} />{uncertain || hasPendingAtOpen ? '读取任务核对授权结果' : '重新读取当前授权'}</button>
      {loading && <p className="form-note" role="status">{pending.current ? '正在读取任务事实核对已提交的授权…' : '正在读取当前任务与 MCP 工具定义…'}</p>}
      {source !== connection && <p className="form-error" role="alert">核心连接身份已变化，旧授权不能提交。请关闭弹窗并从当前核心重新打开。</p>}
      {source === connection && !connected && <p className="form-note" role="status">核心连接未确认；恢复后需手动重新读取，原确认已清除。</p>}
      {sourceValid && needsRefresh && !loading && !uncertain && <p className="form-note" role="status">任务事实已失效或页面已暂停，草稿保留；请重新读取当前版本后确认。</p>}
      {uncertain && <p className="form-note" role="status">存在已提交且结果未确认的授权。关闭后重新打开仍只读取任务事实，不能再次提交。</p>}
      {!storageAvailable && <p className="form-note" role="status">浏览器未能保存本次待核对记录，此页面仍会阻止重发。请在当前页面读取任务核对结果；刷新后不能依靠本机记录恢复原提交内容。</p>}
      {facts && <p className="form-note">当前授权版本 {facts.version} · 已登记 MCP 调用 {facts.usedCalls} 次 · 已承诺超时 {facts.committedDurationMs} 毫秒。</p>}
      {operations && <section aria-label="原 MCP 操作历史" style={{ minWidth: 0 }}><div className="form-divider"><ShieldCheck size={16} /><span>原 MCP 操作历史 · {operations.length} 条</span></div>
        <p className="form-note" style={{ marginTop: 10 }}>原操作按各自身份与来源保留。历史回执不能证明新授权动作已经执行；UNKNOWN、已发送和停止未确认的事实仍需核对，保存由核心再次检查。</p>
        {!operations.length && <p className="form-note">本次完整读取没有原 MCP 操作。</p>}
        <div className="form-stack">{operations.slice(0, operationLimit).map(operation => <article className="checkbox-card" key={operation.id} style={{ display: 'block', minWidth: 0, overflowWrap: 'anywhere' }}>
          <b>{operation.serverName || operation.serverId} / {operation.tool}</b>
          <dl className="metadata"><dt>原操作</dt><dd>{operation.id}</dd><dt>原固定动作</dt><dd>{operation.actionKey || '原记录没有固定动作键'}</dd>
            <dt>原授权版本</dt><dd>{operation.authorizationVersion ?? '原记录未提供'}</dd><dt>原服务身份</dt><dd>{operation.identity}</dd>
            <dt>原状态</dt><dd>{operation.state}{operation.state === 'ACKNOWLEDGED' && operation.result?.isError === true ? ' · 服务业务失败' : ''}</dd>
            <dt>原派发状态</dt><dd>{operation.dispatchState}</dd><dt>原停止状态</dt><dd>{operation.stopState}</dd>
            <dt>原 Agent 运行</dt><dd>{operation.agentRunId || '原记录未提供'}</dd><dt>原模型请求</dt><dd>{operation.modelRequestId || '原记录未提供'}</dd>
            <dt>原工具调用</dt><dd>{operation.toolCallId || '原记录未提供'}</dd><dt>原任务执行</dt><dd>{operation.taskExecutionId || '原记录未提供'}</dd>
            <dt>原派发记录</dt><dd>{operation.dispatchActionId || '原记录未提供'}</dd><dt>原现场写入保护</dt><dd>{operation.workspaceWriteLeaseId || '原记录未提供'}</dd></dl>
          {operation.error && <p className="form-note">{operation.error}</p>}
        </article>)}</div>
        {operations.length > operationLimit && <button type="button" className="button secondary small" onClick={() => setOperationLimit(value => value + 100)}>继续显示原操作（已显示 {operationLimit} / {operations.length}）</button>}
      </section>}
      {!uncertain && <>
        <div className="form-divider"><ShieldCheck size={16} /><span>新的完整固定动作清单（{actions.length} / 16）</span></div>
        {!actions.length && <p className="form-note">当前清单为空。可添加固定动作；保存空清单将撤回后续 MCP 动作授权。</p>}
        {actions.map((action, index) => {
          const candidate = tools.find(tool => toolKey(tool) === toolKey(action)), current = candidate?.available && sameTool(candidate, action);
          return <section key={action.rowId} className="checkbox-card" style={{ display: 'block', minWidth: 0 }} aria-label={`固定动作 ${index + 1}`}>
            <b style={{ overflowWrap: 'anywhere' }}>动作 {index + 1} · {action.serverName} / {action.name}</b>
            <small style={{ overflowWrap: 'anywhere' }}>服务 {action.serverId} · 身份 {action.identity} · 配置 v{action.configVersion} · 定义 {action.definitionVersion}</small>
            {action.description && <p className="form-note" style={{ marginTop: 8 }}>{action.description}</p>}
            {!current && <p className="form-error">{candidate?.available ? '服务身份、配置版本或工具定义已变化，需明确采用当前定义。' : candidate?.disabledReason || '当前工具已不可用，请移除或重新探测服务后读取。'}</p>}
            {candidate?.available && !current && <button type="button" className="button secondary small" disabled={locked} onClick={() => changeAction(action.rowId, candidate)}>采用当前工具定义 · 动作 {index + 1}</button>}
            <div className="form-stack" style={{ marginTop: 12 }}>
              <Field label={`固定 JSON 参数 · 动作 ${index + 1}`}><textarea className="mono" rows={5} disabled={locked} value={action.argumentsText} onChange={event => changeAction(action.rowId, { argumentsText: event.target.value })} /></Field>
              <Field label={`单次超时（毫秒）· 动作 ${index + 1}`}><input type="number" min={1000} max={60000} step={1} disabled={locked} value={action.timeoutMs} onChange={event => changeAction(action.rowId, { timeoutMs: Number(event.target.value) })} /></Field>
              <details><summary className="form-note">完整工具参数定义 · 动作 {index + 1}</summary><pre className="evidence-output">{JSON.stringify(action.inputSchema, null, 2)}</pre></details>
              <button type="button" className="button secondary small" disabled={locked} onClick={() => { setConsent(false); setActions(current => current.filter(item => item.rowId !== action.rowId)); }}>移除动作 {index + 1}</button>
            </div>
          </section>;
        })}
        <Field label="添加固定动作"><select value={selection} disabled={locked || !facts || actions.length >= 16} onChange={event => setSelection(event.target.value)}><option value="">请选择服务与工具</option>{tools.map(tool => <option key={toolKey(tool)} value={toolKey(tool)} disabled={!tool.available}>{tool.serverName} / {tool.name}{tool.available ? '' : ` · ${tool.disabledReason || '不可用'}`}</option>)}</select></Field>
        <button type="button" className="button secondary small" disabled={locked || !facts || !selection || actions.length >= 16} onClick={() => {
          const tool = tools.find(item => toolKey(item) === selection); if (!tool?.available) return;
          setConsent(false); setActions(current => [...current, { ...tool, rowId: nextRow.current++, argumentsText: '{}', timeoutMs: 30000 }]); setSelection('');
        }}><Plus size={14} />添加到授权清单</button>
        {!!facts && !tools.length && <p className="form-note">当前项目没有已探测的工具，可在 MCP 设置中授权并探测服务后重新读取。</p>}
        <div className="form-grid"><Field label="MCP 最大调用数" hint={`范围 1 至 64，不能少于已登记的 ${facts?.usedCalls ?? 0} 次调用。`}><input type="number" min={Math.max(1, facts?.usedCalls ?? 0)} max={64} step={1} disabled={locked} value={maxCalls} onChange={event => { setConsent(false); setMaxCalls(Number(event.target.value)); }} /></Field>
          <Field label="MCP 总超时承诺（毫秒）" hint={`范围 1000 至 3600000，不能低于已承诺的 ${facts?.committedDurationMs ?? 0} 毫秒。`}><input type="number" min={Math.max(1000, facts?.committedDurationMs ?? 0)} max={3600000} step={1} disabled={locked} value={maxDurationMs} onChange={event => { setConsent(false); setMaxDurationMs(Number(event.target.value)); }} /></Field></div>
        {draftError && <p className="form-error" role="alert">{draftError}</p>}
        <label className="checkbox-card"><input type="checkbox" checked={consent} disabled={!ready || !!draftError} onChange={event => setConsent(event.target.checked)} /><span><b>我已核对并同意新的完整 MCP 动作清单、固定参数、超时和工具预算</b><small>本次保存替换全部动作授权，并要求重新验证和审查。后续执行仍需单独确认。</small></span></label>
      </>}
      {error && <div className="form-error" role="alert">{error}</div>}
    </div><footer><button type="button" className="button secondary" disabled={saving} onClick={close}>关闭</button><SaveButton busy={saving} disabled={!ready || !consent || !!draftError}>保存 MCP 授权</SaveButton></footer></form>
  </Modal>;
}
