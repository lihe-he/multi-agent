import { useEffect, useMemo, useRef, useState } from 'react';
import { api, currentConnection } from './api';
import type { Connection, Route } from './types';
import { Field } from './ui';
import type { WorkflowDefinition, WorkflowDsl, WorkflowNode, WorkflowPage, WorkflowReadiness, WorkflowReadinessNode, WorkflowRevision, WorkflowRouteIdentity, WorkflowSelection, WorkflowVersion, WorkflowVersionSelection } from './workflow-types';
import { StageResourceBindings } from './StageResourceDetails';
import { requireStageResourceBindings, stageResourceLifetime } from './stage-resources';
import './workflow.css';

export const workflowPath = (id: string) => `/workflows/${encodeURIComponent(id)}`;
export const workflowVersionPath = (id: string, version: number) => `${workflowPath(id)}/versions/${version}`;
const kinds: Record<string, string> = { INVESTIGATE: '调查', DESIGN: '方案', PROPOSAL: '独立提案', CRITIQUE: '交叉质疑', SYNTHESIS: '汇总', REFLECT: '证据核查', IMPLEMENT: '实现' };
const rootInputs: Record<string, string> = { goal: '任务目标', contract: '完成约定', context: '项目上下文', baseline: '基线版本' };
const pendingReadiness = new WeakMap<Connection, Map<symbol, Map<string, Promise<WorkflowReadiness>>>>();
const connectionIds = new WeakMap<Connection, number>();
let nextConnectionId = 0;

function connectionId() {
  const connection = currentConnection();
  let value = connectionIds.get(connection);
  if (value === undefined) { value = ++nextConnectionId; connectionIds.set(connection, value); }
  return value;
}

function requireReadinessResources(value: WorkflowReadiness, dsl: WorkflowDsl, projectId: string) {
  if (!Array.isArray(value.nodes) || value.nodes.length !== dsl.nodes.length || new Set(value.nodes.map(node => node.id)).size !== value.nodes.length) {
    throw new Error('流程检查回执与固定节点不一致，请重新读取。');
  }
  for (const node of value.nodes) {
    const declared = dsl.nodes.find(item => item.id === node.id);
    if (!declared || !Array.isArray(node.blockers) || node.blockers.some(reason => typeof reason !== 'string')
        || node.title !== declared.title || JSON.stringify(node.inputs) !== JSON.stringify(declared.inputs)
        || (node.nativeRouteNote !== undefined && typeof node.nativeRouteNote !== 'string')) {
      throw new Error('流程检查缺少原节点来源或声明输入，请刷新执行检查。');
    }
    const resources = declared.resources || [];
    if (resources.length) {
      if (node.resourceScope !== stageResourceLifetime || !Array.isArray(node.resources)) {
        throw new Error('流程检查缺少完整节点尝试的资源绑定，不能确认执行。');
      }
      if (!node.blockers.length || node.resources.length) requireStageResourceBindings(node.resources, resources, projectId);
    } else if (node.resources !== undefined) {
      requireStageResourceBindings(node.resources, [], projectId);
    }
    if (node.resourceScope !== undefined && node.resourceScope !== stageResourceLifetime) throw new Error('节点资源生命周期回执不受支持，不能确认执行。');
  }
}

function pinnedActor(workflow: WorkflowVersion, node: WorkflowNode) {
  return workflow.agentDefinitions.find(actor => actor.id === node.definitionId && actor.version === node.definitionVersion);
}

function allowsNativeRoute(workflow: WorkflowVersion, node: WorkflowNode) {
  const actor = pinnedActor(workflow, node);
  return node.kind === 'IMPLEMENT' && !!actor && !actor.routeId && ['read', 'search', 'write'].every(permission =>
    node.permissions.includes(permission) && actor.capabilities.includes(permission));
}

function enabledNativeRoute(route: Route) {
  return route.enabled === true && (route.engine === 'CODEX' || route.engine === 'CLAUDE');
}

function restrictedDraftScope({ taskId, scope }: WorkflowReadinessContext) {
  return !taskId && !!scope?.length && !scope.includes('.') && !scope.includes('**');
}

function sameRecipient(node: WorkflowRouteIdentity, recipient: WorkflowRouteIdentity) {
  return node.id === recipient.id && node.version === recipient.version && node.engine === recipient.engine && node.name === recipient.name
    && node.model === recipient.model && node.provider === recipient.provider && node.baseUrl === recipient.baseUrl
    && node.requireOsSandbox === recipient.requireOsSandbox && node.osSandboxNetwork === recipient.osSandboxNetwork;
}

function requireReadinessRoutes(value: WorkflowReadiness, workflow: WorkflowVersion, context: WorkflowReadinessContext, selection: WorkflowVersionSelection) {
  const { rootRoute, extraRoutes, nodes, blockers } = value;
  if (!Array.isArray(blockers) || blockers.some(reason => typeof reason !== 'string') || !Array.isArray(extraRoutes)
      || rootRoute?.id !== context.rootRoute.id || rootRoute.engine !== 'API') {
    throw new Error('流程检查缺少匹配的根任务路由或接收方，请刷新执行检查。');
  }
  const recipients = new Map<string, WorkflowRouteIdentity>();
  for (const route of [rootRoute, ...extraRoutes]) {
    if (typeof route?.id !== 'string' || !route.id.trim() || recipients.has(route.id) || !Number.isSafeInteger(route.version) || route.version < 1
        || typeof route.name !== 'string' || !route.name.trim() || !['API', 'CODEX', 'CLAUDE'].includes(route.engine)
        || [route.model, route.provider, route.baseUrl].some(field => typeof field !== 'string')) {
      throw new Error('流程检查中的接收路由重复或版本无效，请刷新执行检查。');
    }
    recipients.set(route.id, route);
  }
  if (blockers.length || nodes.some(node => node.blockers.length)) return;
  const selected = new Map(Object.entries(selection.nodeRouteIds || {}));
  if (selected.size && restrictedDraftScope(context)) throw new Error('原生 CLI 需要读写整个隔离工作区，请核对修改范围或恢复根任务路由。');
  if (selected.size && (typeof value.nodeRouteDigest !== 'string' || !/^[0-9a-f]{64}$/.test(value.nodeRouteDigest))) {
    throw new Error('节点路由确认摘要无效，请刷新执行检查。');
  }
  if (selected.size && rootRoute.version !== context.rootRoute.version) throw new Error('根任务路由版本已变化，请重新核对。');
  const usedExtraRoutes = new Set<string>();
  for (const node of nodes) {
    const declared = workflow.dsl.nodes.find(item => item.id === node.id)!;
    const actor = pinnedActor(workflow, declared);
    const routeId = selected.get(node.id);
    const recipient = recipients.get(routeId || actor?.routeId || rootRoute.id);
    if (!actor || !recipient || !node.route || !sameRecipient(node.route, recipient)) {
      throw new Error('节点与固定职责或接收路由不一致，请刷新执行检查。');
    }
    if (routeId) {
      const route = context.routes.find(item => item.id === routeId);
      if (node.nativeRouteSelectable !== true || !allowsNativeRoute(workflow, declared) || !route || !enabledNativeRoute(route)
          || route.engine !== recipient.engine || route.version !== recipient.version) {
        throw new Error('所选原生节点路由或版本已变化，请重新核对。');
      }
    } else if (recipient.engine !== 'API') throw new Error('节点缺少明确的原生路由选择，请刷新执行检查。');
    if (recipient.id !== rootRoute.id) usedExtraRoutes.add(recipient.id);
  }
  if (usedExtraRoutes.size !== extraRoutes.length) throw new Error('流程检查包含未绑定节点的额外路由，请刷新执行检查。');
}

function readWorkflowReadiness(connection: Connection, instance: symbol, path: string, body: string) {
  const key = `${path}\u0000${body}`;
  let instances = pendingReadiness.get(connection);
  if (!instances) { instances = new Map(); pendingReadiness.set(connection, instances); }
  let pending = instances.get(instance);
  if (!pending) { pending = new Map(); instances.set(instance, pending); }
  const existing = pending.get(key);
  if (existing) return existing;
  const operation = api<WorkflowReadiness>(path, { method: 'POST', body });
  pending.set(key, operation);
  operation.finally(() => {
    if (pending?.get(key) === operation) pending.delete(key);
    if (pending?.size === 0) instances?.delete(instance);
    if (instances?.size === 0) pendingReadiness.delete(connection);
  }).catch(() => {});
  return operation;
}

export interface WorkflowReadinessContext {
  projectId: string;
  rootRoute: Route;
  locks: Record<string, string>;
  routes: Route[];
  taskId?: string;
  scope?: string[];
}

export interface ReviewedWorkflowSelection {
  contextKey: string;
  selection: WorkflowSelection;
}

function contextKey({ projectId, rootRoute, locks, routes, taskId, scope }: WorkflowReadinessContext) {
  return JSON.stringify([connectionId(), projectId, taskId, rootRoute.id, rootRoute.engine, rootRoute.version, rootRoute.enabled, Object.entries(locks).sort(), scope,
    routes.map(route => [route.id, route.engine, route.version, route.enabled]).sort()]);
}

export function currentWorkflowSelection(context: WorkflowReadinessContext | null, reviewed: ReviewedWorkflowSelection | null) {
  return context && reviewed && reviewed.contextKey === contextKey(context) ? reviewed.selection : null;
}

export function WorkflowNodes({ dsl }: { dsl: WorkflowDsl }) {
  return <div className="workflow-node-list" aria-label="流程节点">{dsl.nodes.map(node => <div key={node.id} className="workflow-node-row">
    <div><b>{node.title}</b><span>{kinds[node.kind] || node.kind} · {node.role}</span></div>
    <div><code>{node.id}</code><span>{node.dependencies.length ? `依赖：${node.dependencies.join('、')}` : '起始节点'}</span></div>
    <div><span>{node.maxCalls} 次 · {node.timeoutSeconds} 秒</span><span>声明权限：{node.permissions.join('、')}</span></div>
    {!!node.resources?.length && <div className="stage-resource-declaration"><b>声明资源编号</b><span>{node.resources.join('、')}</span><span>每项一份 · 完整节点尝试预约；固定版本选择时核对名称、容量与项目范围。</span></div>}
  </div>)}</div>;
}

export function WorkflowPicker({ context, invalidation, disabled = false, onChange }: {
  context: WorkflowReadinessContext;
  invalidation: number;
  disabled?: boolean;
  onChange: (value: ReviewedWorkflowSelection | null) => void;
}) {
  const { projectId } = context;
  const connection = currentConnection();
  const [definitions, setDefinitions] = useState<WorkflowDefinition[] | null>(null);
  const [loadedConnection, setLoadedConnection] = useState<Connection | null>(null);
  const [definitionId, setDefinitionId] = useState('');
  const [refresh, setRefresh] = useState(0);
  const [error, setError] = useState('');
  useEffect(() => {
    const controller = new AbortController();
    setError(''); setDefinitions(null); setLoadedConnection(null);
    const hide = () => { controller.abort(); setDefinitions(null); setLoadedConnection(null); onChange(null); };
    window.addEventListener('pagehide', hide);
    api<WorkflowDefinition[]>(`/workflows?projectId=${encodeURIComponent(projectId)}`, { signal: controller.signal })
      .then(items => { if (!controller.signal.aborted && connection === currentConnection()) { setDefinitions(items.filter(item => item.enabled)); setLoadedConnection(connection); } })
      .catch(error => { if (!controller.signal.aborted && connection === currentConnection()) setError(String(error.message)); });
    return () => { controller.abort(); window.removeEventListener('pagehide', hide); };
  }, [projectId, refresh, connection]);
  const available = loadedConnection === connection ? definitions : null;
  const definition = available?.find(item => item.id === definitionId);
  return <div className="workflow-picker">
    <div className="workflow-inline"><Field label="流程定义"><select value={definition?.id || ''} disabled={disabled || !available?.length} onChange={event => { onChange(null); setDefinitionId(event.target.value); }}>
      <option value="">{available ? '选择已发布流程' : '正在读取流程…'}</option>
      {available?.map(item => <option key={item.id} value={item.id}>{item.name} · v{item.version}{item.projectId ? ' · 本项目' : ''}</option>)}
    </select></Field><button type="button" className="button secondary small" disabled={disabled} onClick={() => { onChange(null); setDefinitionId(''); setRefresh(value => value + 1); }}>刷新流程</button></div>
    {error && <p className="form-error" role="alert">{error}</p>}
    {available?.length === 0 && <p className="form-note">没有可用版本。可在「资源与设置 → 流程模板」发布流程。</p>}
    {definition && <WorkflowVersionPicker key={`${projectId}:${definition.id}`} definition={definition} context={context} invalidation={invalidation} disabled={disabled} onChange={onChange} />}
  </div>;
}

function WorkflowVersionPicker({ definition, context, invalidation, disabled, onChange }: {
  definition: WorkflowDefinition;
  context: WorkflowReadinessContext;
  invalidation: number;
  disabled: boolean;
  onChange: (value: ReviewedWorkflowSelection | null) => void;
}) {
  const [number, setNumber] = useState(definition.version);
  const [version, setVersion] = useState<WorkflowVersion | null>(null);
  const [before, setBefore] = useState(0);
  const [revisions, setRevisions] = useState<WorkflowRevision[]>([]);
  const [older, setOlder] = useState(0);
  const [reviewedInvalidation, setReviewedInvalidation] = useState(invalidation);
  const [readinessRefresh, setReadinessRefresh] = useState(0);
  const [routeNodes, setRouteNodes] = useState<WorkflowReadinessNode[]>([]);
  const [nodeRoutes, setNodeRoutes] = useState<Map<string, string>>(() => new Map());
  const [error, setError] = useState('');
  const [historyError, setHistoryError] = useState('');
  const connection = currentConnection();
  useEffect(() => {
    const controller = new AbortController(); setError(''); setVersion(null);
    api<WorkflowVersion>(workflowVersionPath(definition.id, number), { signal: controller.signal })
      .then(value => { if (!controller.signal.aborted && connection === currentConnection()) setVersion(value); })
      .catch(error => { if (!controller.signal.aborted && connection === currentConnection()) setError(String(error.message)); });
    return () => controller.abort();
  }, [definition.id, number, connection]);
  useEffect(() => {
    const controller = new AbortController(); setHistoryError('');
    api<WorkflowPage<'versions', WorkflowRevision>>(`${workflowPath(definition.id)}/versions?before=${before}`, { signal: controller.signal })
      .then(page => { if (!controller.signal.aborted && connection === currentConnection()) { setRevisions(items => before ? [...items, ...page.versions] : page.versions); setOlder(page.hasMore ? page.next : 0); } })
      .catch(error => { if (!controller.signal.aborted && connection === currentConnection()) setHistoryError(String(error.message)); });
    return () => controller.abort();
  }, [definition.id, before, connection]);
  const current = version?.definitionId === definition.id && version.version === number ? version : null;
  const selection = useMemo(() => current && { definitionId: current.definitionId, version: current.version, digest: current.digest,
    ...(nodeRoutes.size ? { nodeRouteIds: Object.fromEntries(nodeRoutes) } : {}) }, [current, nodeRoutes]);
  const nativeRoutes = context.routes.filter(enabledNativeRoute);
  const restricted = restrictedDraftScope(context);
  const source = contextKey(context);
  // 仅使用 API 的新建任务沿用旧版预检协议。范围变化仍须重新确认接收方。
  const readinessSource = context.taskId || nodeRoutes.size ? source : contextKey({ ...context, scope: undefined });
  function refreshReadiness() {
    onChange(null);
    setReviewedInvalidation(invalidation);
    setReadinessRefresh(value => value + 1);
  }
  function selectNodeRoute(nodeId: string, routeId: string) {
    onChange(null);
    setNodeRoutes(previous => {
      const next = new Map(previous);
      if (routeId) next.set(nodeId, routeId);
      else next.delete(nodeId);
      return next;
    });
  }
  return <>
    <div className="workflow-inline"><Field label="流程版本"><select value={number} disabled={disabled} onChange={event => {
      refreshReadiness(); setRouteNodes([]); setNodeRoutes(new Map()); setNumber(Number(event.target.value));
    }}>
      {[definition.version, ...revisions.filter(revision => revision.version !== definition.version).map(revision => revision.version)].map(value => <option key={value} value={value}>v{value}{value === definition.version ? ' · 当前' : ''}</option>)}
    </select></Field>{older > 0 && <button type="button" className="text-button" disabled={disabled || older === before} onClick={() => setBefore(older)}>读取更早版本</button>}</div>
    {(error || historyError) && <p className="form-error" role="alert">{error || historyError}</p>}
    {current && selection && <><WorkflowNodes dsl={current.dsl} />
      {restricted && !nodeRoutes.size && routeNodes.some(node => node.nativeRouteSelectable === true) &&
        <p className="form-note">当前修改范围仅适用 API 路由。原生 CLI 需要读写整个隔离工作区（. 或 **）。</p>}
      {routeNodes.map(node => {
        const declared = current.dsl.nodes.find(item => item.id === node.id);
        const selectable = !restricted && node.nativeRouteSelectable === true && declared && allowsNativeRoute(current, declared);
        const selectedId = nodeRoutes.get(node.id);
        if (!selectable && !selectedId) return null;
        const available = selectable ? nativeRoutes : [];
        return <Field key={node.id} label={`${node.title}（${node.id}）· 节点路由`} hint={node.nativeRouteNote}>
          <select disabled={disabled || (!selectedId && !available.length)} value={selectedId || ''} onChange={event => selectNodeRoute(node.id, event.target.value)}>
            <option value="">继承根任务路由 · {context.rootRoute.name}</option>
            {selectedId && !available.some(route => route.id === selectedId) && <option value={selectedId} disabled>当前选择不可用 · {selectedId}</option>}
            {available.map(route => <option key={route.id} value={route.id}>{route.name} · {route.engine} v{route.version}</option>)}
          </select>
        </Field>;
      })}
      {nodeRoutes.size > 0 && <p className="form-note">原生 CLI 按会话计入软预算，可读写整个隔离工作区。除命名输入外，还可访问祖先节点写入的文件。路由仅绑定本次任务，已发布的职责保持原样。</p>}
      <div className="workflow-actions"><b>执行前检查</b><button type="button" className="text-button" disabled={disabled} onClick={refreshReadiness}>刷新执行检查</button></div>
      {reviewedInvalidation !== invalidation ? <p className="form-note" role="status">刷新执行检查后再确认当前路由。</p> :
        <WorkflowReadinessReview key={JSON.stringify([readinessSource, selection, readinessRefresh])} context={context} selection={selection} workflow={current} source={source} disabled={disabled} onNodes={setRouteNodes} onChange={onChange} />}
    </>}
    {!current && !error && <p className="form-note" role="status">正在读取固定版本…</p>}
  </>;
}

function WorkflowReadinessReview({ context, selection, workflow, source, disabled, onNodes, onChange }: {
  context: WorkflowReadinessContext;
  selection: WorkflowVersionSelection;
  workflow: WorkflowVersion;
  source: string;
  disabled: boolean;
  onNodes: (nodes: WorkflowReadinessNode[]) => void;
  onChange: (value: ReviewedWorkflowSelection | null) => void;
}) {
  const [result, setResult] = useState<WorkflowReadiness | null>(null);
  const [error, setError] = useState('');
  const instance = useRef(Symbol());
  const connection = currentConnection();
  const { dsl } = workflow;
  const path = context.taskId ? `/tasks/${encodeURIComponent(context.taskId)}/workflow-readiness` : '/workflows/readiness';
  const { scope } = context;
  const sendScope = selection.nodeRouteIds && scope?.length && !(scope.length === 1 && scope[0] === '**');
  const body = JSON.stringify(context.taskId ? selection : {
    projectId: context.projectId, routeId: context.rootRoute.id, locks: context.locks, selection,
    ...(sendScope ? { scope } : {}),
  });

  useEffect(() => {
    let active = true; setResult(null); setError(''); onChange(null);
    function review() {
      readWorkflowReadiness(connection, instance.current, path, body).then(value => {
        if (!active || connection !== currentConnection()) return;
        requireReadinessResources(value, dsl, context.projectId);
        requireReadinessRoutes(value, workflow, context, selection);
        onNodes(value.nodes);
        setResult(value);
      }).catch(error => { if (active && connection === currentConnection()) setError((error as Error).message); });
    }
    const delay = !context.taskId && selection.nodeRouteIds && scope && !(scope.length === 1 && scope[0] === '.') ? 250 : 0;
    const timer = window.setTimeout(review, delay);
    const hide = () => { active = false; window.clearTimeout(timer); setResult(null); setError('检查已暂停，请刷新执行检查。'); onChange(null); };
    window.addEventListener('pagehide', hide);
    return () => { active = false; window.clearTimeout(timer); window.removeEventListener('pagehide', hide); };
  }, [connection, path, body]);

  if (error) return <p className="form-error" role="alert">{error}</p>;
  if (!result) return <p className="form-note" role="status">正在检查流程与路由…</p>;
  return <WorkflowConsent key={source} result={result} projectId={context.projectId} dsl={dsl} selection={selection} source={source} disabled={disabled} onChange={onChange} />;
}

function WorkflowConsent({ result, projectId, dsl, selection, source, disabled, onChange }: {
  result: WorkflowReadiness;
  projectId: string;
  dsl: WorkflowDsl;
  selection: WorkflowVersionSelection;
  source: string;
  disabled: boolean;
  onChange: (value: ReviewedWorkflowSelection | null) => void;
}) {
  const [confirmed, setConfirmed] = useState<Map<string, number>>(() => new Map());
  const blockers = [...new Set([...result.blockers, ...result.nodes.flatMap(node => node.blockers.map(reason => `${node.title}：${reason}`))])];
  const blocked = blockers.length > 0;
  useEffect(() => {
    if (blocked || !result.extraRoutes.every(route => confirmed.get(route.id) === route.version)) {
      onChange(null);
      return;
    }
    onChange({ contextKey: source, selection: { ...selection, rootRouteVersion: result.rootRoute.version,
      ...(selection.nodeRouteIds ? { nodeRouteDigest: result.nodeRouteDigest } : {}),
      allowedRouteVersions: Object.fromEntries(result.extraRoutes.map(route => [route.id, route.version])) } });
  }, [blocked, result, confirmed, onChange, source, selection]);

  return <div className="workflow-readiness">
    <div className="workflow-route-detail"><b>根任务路由 · {result.rootRoute.name} v{result.rootRoute.version}</b><WorkflowRouteDetail route={result.rootRoute} /></div>
    <p className="form-note">每个节点都会收到固定目标、职责说明和适用的项目规则；声明输入控制自动附加的根任务资料与祖先交接。</p>
    {result.nodes.filter(node => node.resources?.length).map(node => <div className="workflow-stack" key={node.id}><b>{node.title} · 执行资源</b><StageResourceBindings resources={node.resources} declared={dsl.nodes.find(item => item.id === node.id)?.resources || []} projectId={projectId} resourceScope={node.resourceScope} /></div>)}
    {blocked && <ul className="form-error workflow-blockers" aria-label="流程阻塞原因" role="alert">
      {blockers.map(reason => <li key={reason}>{reason}</li>)}
    </ul>}
    {result.extraRoutes.length > 0 && <fieldset className="workflow-consent"><legend>确认额外发送路由</legend>
      <p className="form-note">列出的路由会收到相应节点的目标、交接和授权范围内的资料。</p>
      {result.extraRoutes.map(route => <div className="workflow-route-detail" key={`${route.id}:${route.version}`}>
        <label><input type="checkbox" disabled={disabled || blocked} checked={confirmed.get(route.id) === route.version} onChange={event => {
          const checked = event.target.checked;
          onChange(null);
          setConfirmed(previous => {
            const next = new Map(previous);
            if (checked) next.set(route.id, route.version);
            else next.delete(route.id);
            return next;
          });
        }} />确认 {route.name} v{route.version}</label>
        <WorkflowRouteDetail route={route} />
        <ul className="workflow-route-inputs">
          {result.nodes.filter(node => node.route?.id === route.id && node.route.version === route.version).map(node => <li key={node.id}>
            <b>{node.title}</b> · 声明输入：{node.inputs.map(input => rootInputs[input] || input).join('、') || '无'}
          </li>)}
        </ul>
      </div>)}
    </fieldset>}
  </div>;
}

function WorkflowRouteDetail({ route }: { route: WorkflowRouteIdentity }) {
  return <div className="workflow-meta">
    <span>{route.engine} · 供应商：{route.provider || '未填写'} · 模型：{route.model || '由运行器选择'}</span>
    <span>端点：<code>{route.baseUrl || '由运行器配置'}</code></span>
    {route.engine !== 'API' && <span>操作系统沙箱：{route.requireOsSandbox ? `要求启用 · 网络${route.osSandboxNetwork === 'ALLOW' ? '允许' : '禁止'}` : '未要求'}</span>}
  </div>;
}
