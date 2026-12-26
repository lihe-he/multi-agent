import { useEffect, useRef, useState } from 'react';
import { ArrowDownToLine, Bot, Plus, Upload } from 'lucide-react';
import { api, currentConnection, post } from './api';
import type { AgentDefinition, Project, Route } from './types';
import { Badge, Field, lines, Modal, SaveButton } from './ui';
import { AgentDefinitionVersions } from './AgentDefinitionVersions';
import { AgentDefinitionCandidateDialog } from './AgentDefinitionCandidateDialog';
import { AgentDefinitionCandidateList } from './AgentDefinitionCandidateList';
import { CandidateCreationFeedback, useDefinitionCandidateCreation } from './DefinitionCandidateCreation';
import { isRecord, isTextList, requirePublishedCandidate } from './agent-definition-candidates';
import type { DefinitionCandidate } from './agent-definition-candidates';

const capabilities = { read: '读取', search: '检索', write: '修改', verify: '验证命令', delegate: '继续委派', mcp: '已确认的 MCP' };
const maxMarkdownBytes = 65536;
type MarkdownExport = { fileName: string; markdown: string };
type MarkdownPreview = {
  valid: boolean;
  parsed: { id?: string; name: string; role: string; instructions: string; capabilities: string[]; scope: string[]; maxCalls: number; enabled: boolean };
  existing: { id: string; version: number; name: string } | null;
  permissionBoundaryNote: string;
};

function requireMarkdownPreview(value: unknown): MarkdownPreview {
  if (!isRecord(value) || value.valid !== true || !isRecord(value.parsed) || typeof value.parsed.name !== 'string' || typeof value.parsed.role !== 'string'
      || typeof value.parsed.instructions !== 'string' || !isTextList(value.parsed.capabilities) || !isTextList(value.parsed.scope)
      || typeof value.parsed.maxCalls !== 'number' || !Number.isSafeInteger(value.parsed.maxCalls) || value.parsed.maxCalls < 1 || value.parsed.maxCalls > 1000
      || typeof value.parsed.enabled !== 'boolean' || value.parsed.id !== undefined && typeof value.parsed.id !== 'string'
      || value.existing !== null && (!isRecord(value.existing) || typeof value.existing.id !== 'string' || !value.existing.id
        || value.existing.id !== value.parsed.id || typeof value.existing.name !== 'string'
        || typeof value.existing.version !== 'number' || !Number.isSafeInteger(value.existing.version) || value.existing.version < 1)
      || typeof value.permissionBoundaryNote !== 'string') throw new Error('模板预览回执不完整，请重新校验。');
  return value as unknown as MarkdownPreview;
}

export function AgentDefinitions({ definitions, projects, routes, connected, onRefresh }: { definitions: AgentDefinition[]; projects: Project[]; routes: Route[]; connected: boolean; onRefresh: () => Promise<void> }) {
  const [editing, setEditing] = useState<AgentDefinition | null | undefined>(undefined);
  const [importing, setImporting] = useState(false);
  const [exportError, setExportError] = useState('');
  const [historyId, setHistoryId] = useState('');
  const historyDefinition = definitions.find(definition => definition.id === historyId);
  const [candidateId, setCandidateId] = useState(''), [candidateRevision, setCandidateRevision] = useState(0);
  const [disabling, setDisabling] = useState('');
  const disableInFlight = useRef(false);

  function createdCandidate(candidate: DefinitionCandidate) {
    setEditing(undefined); setImporting(false); setHistoryId(''); setCandidateId(candidate.id); setCandidateRevision(value => value + 1);
  }

  async function disableDefinition(definition: AgentDefinition) {
    if (disableInFlight.current || !definition.enabled || !window.confirm(`立即停用“${definition.name}”并阻止其新增调用？职责内容和当前绑定保持原值。`)) return;
    disableInFlight.current = true; setDisabling(definition.id); setExportError('');
    const connection = currentConnection();
    try {
      const content = { name: definition.name, role: definition.role,
        instructions: definition.instructions, capabilities: definition.capabilities, scope: definition.scope, maxCalls: definition.maxCalls,
        projectId: definition.projectId || '', routeId: definition.routeId || '', enabled: false };
      const saved = await post<unknown>('/agent-definitions', { id: definition.id, expectedVersion: definition.version, ...content });
      requirePublishedCandidate(saved, { definitionId: definition.id, expectedBaseVersion: definition.version, definition: content });
      if (connection !== currentConnection()) return;
      await onRefresh();
    } catch (failure) { setExportError(`停用回执未确认：${(failure as Error).message}。请刷新正式职责后核对，不自动重发。`); }
    finally { disableInFlight.current = false; setDisabling(''); }
  }

  async function exportMarkdown(definitionId: string) {
    setExportError('');
    try {
      const exported = await api<MarkdownExport>(`/agent-definitions/${encodeURIComponent(definitionId)}/markdown`);
      const blob = new Blob([exported.markdown], { type: 'text/markdown;charset=utf-8' });
      const url = URL.createObjectURL(blob);
      const link = document.createElement('a');
      link.href = url;
      link.download = exported.fileName || `${definitionId}.md`;
      link.click();
      window.setTimeout(() => URL.revokeObjectURL(url), 1000);
    } catch (error) {
      setExportError((error as Error).message);
    }
  }

  return <section className="agent-definitions" aria-label="动态 Agent 定义">
    <div className="agent-run-heading"><div><h2>动态副 Agent 定义</h2><p className="form-note">在任务计划中选择允许的定义；进行中的任务使用固定版本，实际能力受根授权和委派范围约束。</p></div><div className="workflow-actions"><button className="button secondary small" onClick={() => setImporting(true)}><Upload size={15} />导入 Markdown 模板</button><button className="button primary small" onClick={() => setEditing(null)}><Plus size={15} />新建副 Agent</button></div></div>
    {exportError && <p role="alert" className="form-error">{exportError}</p>}
    <div className="definition-grid">{definitions.map(definition => <article className="card definition-card" key={definition.id}>
      <header><Bot size={20} /><div><h3>{definition.name}</h3><p>{definition.role} · v{definition.version}</p></div><Badge state={definition.enabled ? 'ACTIVE' : 'DISABLED'} /></header>
      <p className="definition-instructions">{definition.instructions}</p><div className="definition-capabilities">{definition.capabilities.map(capability => <span className="chip" key={capability}>{capabilities[capability as keyof typeof capabilities] || capability}</span>)}</div>
      <dl><dt>路由</dt><dd>{routes.find(route => route.id === definition.routeId)?.name || '继承根任务路由'}</dd><dt>项目</dt><dd>{projects.find(project => project.id === definition.projectId)?.name || '全局可选'}</dd><dt>范围</dt><dd><code>{definition.scope.join('，')}</code></dd><dt>调用上限</dt><dd>{definition.maxCalls} 次，仍计入根预算</dd></dl>
      <div className="workflow-actions"><button className="button secondary small" onClick={() => setEditing(definition)}>编辑定义与模型</button><button className="button secondary small" onClick={() => setHistoryId(definition.id)}>版本与回退</button><button className="button secondary small" onClick={() => exportMarkdown(definition.id)}><ArrowDownToLine size={14} />导出 .md</button>{definition.enabled && <button className="button secondary small" disabled={!!disabling} onClick={() => void disableDefinition(definition)}>{disabling === definition.id ? '正在停用…' : '立即停用'}</button>}</div>
    </article>)}</div>{!definitions.length && <p className="muted-text">尚未配置动态副 Agent 定义。</p>}
    <AgentDefinitionCandidateList revision={candidateRevision} onOpen={setCandidateId} />
    {editing !== undefined && <DefinitionDialog key={editing?.id || 'new'} definition={editing || undefined} currentVersion={definitions.find(item => item.id === editing?.id)?.version || 0} projects={projects} routes={routes} onClose={() => setEditing(undefined)} onCandidate={createdCandidate} />}
    {importing && <MarkdownImportDialog definitions={definitions} projects={projects} routes={routes} onClose={() => setImporting(false)} onCandidate={createdCandidate} />}
    {historyDefinition && <AgentDefinitionVersions key={historyDefinition.id} definition={historyDefinition} projects={projects} routes={routes} onClose={() => setHistoryId('')} onCandidate={createdCandidate} />}
    {candidateId && <AgentDefinitionCandidateDialog key={candidateId} candidateId={candidateId} definitions={definitions} projects={projects} routes={routes} connected={connected} onClose={() => { setCandidateId(''); setCandidateRevision(value => value + 1); }} onPublished={onRefresh} />}
  </section>;
}

function MarkdownImportDialog({ definitions, projects, routes, onClose, onCandidate }: { definitions: AgentDefinition[]; projects: Project[]; routes: Route[]; onClose: () => void; onCandidate: (candidate: DefinitionCandidate) => void }) {
  const [markdown, setMarkdown] = useState('');
  const [projectId, setProjectId] = useState('');
  const [routeId, setRouteId] = useState('');
  const [preview, setPreview] = useState<MarkdownPreview | null>(null);
  const [draftDefinitionId, setDraftDefinitionId] = useState(() => crypto.randomUUID());
  const [definitionIdForPreview, setDefinitionIdForPreview] = useState<string>();
  const [busy, setBusy] = useState(false);
  const creation = useDefinitionCandidateCreation(onCandidate);
  const [error, setError] = useState('');
  const active = useRef(true);
  const inFlight = useRef(false);
  const request = useRef<AbortController | null>(null);
  const connection = useRef(currentConnection());
  const definitionVersions = JSON.stringify(definitions.map(item => [item.id, item.version]));
  const routeVersions = JSON.stringify(routes.map(item => [item.id, item.version, item.enabled, item.model]));
  const baseline = useRef(''); baseline.current = `${definitionVersions}:${routeVersions}`;
  useEffect(() => {
    active.current = true;
    return () => { active.current = false; request.current?.abort(); };
  }, []);
  useEffect(() => { request.current?.abort(); setPreview(null); }, [routeVersions]);
  useEffect(() => {
    request.current?.abort();
    // 列表轮询可能晚于预览。目标职责和基准版本已与预览一致时，保留用户刚核对的内容。
    setPreview(current => {
      if (!current) return null;
      const target = definitions.find(item => item.id === current.parsed.id);
      return target?.version === current.existing?.version ? current : null;
    });
  }, [definitionVersions]);
  const sameConnection = () => connection.current === currentConnection();

  function changeMarkdown(value: string) {
    if (value !== markdown) {
      setDraftDefinitionId(crypto.randomUUID());
      setDefinitionIdForPreview(undefined);
    }
    setMarkdown(value);
    setPreview(null);
    setError(new TextEncoder().encode(value).length > maxMarkdownBytes ? 'Markdown 模板不能超过 64 KiB（UTF-8）。' : '');
  }

  async function readMarkdown(file?: File) {
    if (!file || inFlight.current || creation.locked || !sameConnection()) return;
    setPreview(null); setError('');
    if (file.size > maxMarkdownBytes) {
      setError('Markdown 模板不能超过 64 KiB（UTF-8）。');
      return;
    }
    inFlight.current = true; setBusy(true);
    try {
      const content = await file.text();
      if (active.current) changeMarkdown(content);
    } catch {
      if (active.current) setError('无法读取所选文件，请重新选择或粘贴模板内容。');
    } finally {
      inFlight.current = false;
      if (active.current) setBusy(false);
    }
  }

  async function checkPreview() {
    if (inFlight.current || creation.locked || !markdown.trim() || !sameConnection()) return;
    setPreview(null); setError('');
    if (new TextEncoder().encode(markdown).length > maxMarkdownBytes) {
      setError('Markdown 模板不能超过 64 KiB（UTF-8）。');
      return;
    }
    inFlight.current = true; setBusy(true);
    const controller = new AbortController(); request.current = controller;
    const originalBaseline = baseline.current;
    try {
      const checked = requireMarkdownPreview(await api<unknown>('/agent-definitions/markdown/preview', { method: 'POST', body: JSON.stringify({ markdown, projectId, ...(definitionIdForPreview ? { id: definitionIdForPreview } : {}) }), signal: controller.signal }));
      if (active.current && !controller.signal.aborted && sameConnection() && originalBaseline === baseline.current) {
        creation.clearError();
        setPreview(checked); setDefinitionIdForPreview(checked.parsed.id || draftDefinitionId);
      }
    } catch (failure) {
      if (active.current && !controller.signal.aborted) setError((failure as Error).message);
    } finally {
      inFlight.current = false;
      if (active.current) setBusy(false);
    }
  }

  return <Modal title="导入 Markdown 职责模板" description="先校验职责与基准，再保存未发布候选。候选仍需真实试运行和单独批准发布。" onClose={() => { if (!inFlight.current && !creation.busy) onClose(); }}><form onSubmit={async event => {
    event.preventDefault();
    if (inFlight.current || creation.locked || !preview?.valid || !sameConnection()) return;
    inFlight.current = true; setBusy(true); setError('');
    try {
      const created = await creation.create({ definitionId: preview.parsed.id || draftDefinitionId, expectedBaseVersion: preview.existing?.version || 0,
        source: 'MARKDOWN', markdown, projectId, routeId }, { ...preview.parsed, projectId, routeId });
      if (!created && active.current) setPreview(null);
    } catch (failure) {
      if (active.current) { setPreview(null); setError((failure as Error).message); }
    } finally {
      inFlight.current = false;
      if (active.current) setBusy(false);
    }
  }}><div className="form-body">
    <Field label="选择本地 .md 文件（可选）"><input type="file" disabled={busy || creation.locked} accept=".md,text/markdown,text/plain" onChange={event => { void readMarkdown(event.target.files?.[0]); event.target.value = ''; }} /></Field>
    <Field label="Markdown 模板内容" hint="需包含 --- 包裹的 YAML 元数据与职责说明正文，最多 64 KiB（UTF-8）。"><textarea required disabled={busy || creation.locked} rows={8} className="mono" value={markdown} onChange={event => changeMarkdown(event.target.value)} /></Field>
    <div className="form-grid"><Field label="绑定模型路由"><select disabled={busy || creation.locked} value={routeId} onChange={event => { setRouteId(event.target.value); setPreview(null); setError(''); }}><option value="">继承根任务路由</option>{routes.filter(route => route.engine === 'API').map(route => <option key={route.id} value={route.id}>{route.name} · {route.model}</option>)}</select></Field><Field label="绑定项目范围"><select disabled={busy || creation.locked} value={projectId} onChange={event => { setProjectId(event.target.value); setPreview(null); setError(''); }}><option value="">全局可选</option>{projects.map(project => <option key={project.id} value={project.id}>{project.name}</option>)}</select></Field></div>
    {preview && <div className="card workflow-card" role="region" aria-label="模板预览"><p><strong>预览通过：</strong>{preview.parsed.name}（{preview.parsed.role}） · 上限 {preview.parsed.maxCalls} 次</p><p className="form-note">能力：{preview.parsed.capabilities.join(', ')} · 范围：{preview.parsed.scope.join(', ')}</p>{preview.existing && <p className="form-note">目标职责 <code>{preview.existing.id}</code> · 候选基准 v{preview.existing.version}，保存候选后仍需试运行与批准发布</p>}<p className="form-note">{preview.permissionBoundaryNote}</p></div>}
    {error && <p role="alert" className="form-error">{error}</p>}<CandidateCreationFeedback creation={creation} />
  </div><footer><button type="button" className="button secondary" disabled={busy || creation.locked || !markdown.trim() || new TextEncoder().encode(markdown).length > maxMarkdownBytes} onClick={checkPreview}>校验预览</button><button type="button" className="button secondary" disabled={busy || creation.busy} onClick={onClose}>取消</button><SaveButton busy={busy || creation.busy} disabled={creation.locked || !preview?.valid}>保存 Markdown 候选</SaveButton></footer></form></Modal>;
}

function DefinitionDialog({ definition, currentVersion, projects, routes, onClose, onCandidate }: { definition?: AgentDefinition; currentVersion: number; projects: Project[]; routes: Route[]; onClose: () => void; onCandidate: (candidate: DefinitionCandidate) => void }) {
  const [name, setName] = useState(definition?.name || ''); const [role, setRole] = useState(definition?.role || 'researcher');
  const [instructions, setInstructions] = useState(definition?.instructions || ''); const [selected, setSelected] = useState(definition?.capabilities || ['read', 'search']);
  const [routeId, setRouteId] = useState(definition?.routeId || ''); const [projectId, setProjectId] = useState(definition?.projectId || '');
  const [scope, setScope] = useState(definition?.scope.join('\n') || '**'); const [maxCalls, setMaxCalls] = useState(definition?.maxCalls || 8); const [enabled, setEnabled] = useState(definition?.enabled ?? true);
  const [busy, setBusy] = useState(false); const [error, setError] = useState('');
  const [newDefinitionId] = useState(() => crypto.randomUUID());
  const creation = useDefinitionCandidateCreation(onCandidate);
  const baseChanged = currentVersion !== (definition?.version || 0);
  return <Modal title={definition ? '编辑副 Agent 定义' : '新建副 Agent 定义'} description="修改保存为未发布候选，真实试运行和单独批准后才更新正式职责。立即停用请使用职责卡片上的独立操作。" onClose={() => { if (!creation.busy) onClose(); }}><form onSubmit={async event => {
    event.preventDefault(); if (creation.locked || baseChanged) return; setBusy(true); setError('');
    try { await creation.create({ definitionId: definition?.id || newDefinitionId, expectedBaseVersion: definition?.version || 0, source: 'EDIT', definition: { name, role, instructions, capabilities: selected, scope: lines(scope), routeId, projectId, maxCalls, enabled } }); }
    catch (error) { setError((error as Error).message); } finally { setBusy(false); }
  }}><div className="form-body"><fieldset className="definition-candidate-fields" disabled={creation.locked || baseChanged}>
    <div className="form-grid"><Field label="Agent 名称"><input required maxLength={160} value={name} onChange={event => setName(event.target.value)} /></Field><Field label="角色标识"><input required maxLength={64} value={role} onChange={event => setRole(event.target.value)} /></Field></div>
    <Field label="职责与交付要求"><textarea required rows={5} maxLength={24000} value={instructions} onChange={event => setInstructions(event.target.value)} /></Field>
    <div className="field" role="group" aria-label="能力需求"><span>能力需求</span><div className="checkbox-row definition-permission-options">{Object.entries(capabilities).map(([capability, label]) => <label key={capability}><input type="checkbox" checked={selected.includes(capability)} onChange={event => setSelected(current => event.target.checked ? [...current, capability] : current.filter(value => value !== capability))} />{label}</label>)}</div><small>未被根任务或父阶段授权的能力会被移除。窄文件范围无法约束命令与外部 MCP 的访问，因此交回根授权阶段执行。</small></div>
    <div className="form-grid"><Field label="模型运行路由"><select value={routeId} onChange={event => setRouteId(event.target.value)}><option value="">继承根任务路由</option>{routes.filter(route => route.engine === 'API').map(route => <option key={route.id} value={route.id}>{route.name} · {route.model}</option>)}</select></Field><Field label="可选项目范围"><select value={projectId} onChange={event => setProjectId(event.target.value)}><option value="">全局可选</option>{projects.map(project => <option key={project.id} value={project.id}>{project.name}</option>)}</select></Field></div>
    <Field label="文件范围" hint="每行一项相对路径或 glob，与父执行和根授权逐层相交。"><textarea required rows={2} className="mono" value={scope} onChange={event => setScope(event.target.value)} /></Field>
    <Field label="单次调用上限"><input type="number" min={1} max={1000} value={maxCalls} onChange={event => setMaxCalls(Number(event.target.value))} /></Field>
    <label className="checkbox-row"><input type="checkbox" checked={enabled} onChange={event => setEnabled(event.target.checked)} />发布后启用此定义</label></fieldset>{baseChanged && <p role="alert" className="form-error">正式职责基准已变化，输入保留在此处。请复制所需内容，关闭后基于当前版本重新编辑。</p>}{error && <p role="alert" className="form-error">{error}</p>}<CandidateCreationFeedback creation={creation} />
  </div><footer><button type="button" className="button secondary" disabled={creation.busy} onClick={onClose}>取消</button><SaveButton busy={busy || creation.busy} disabled={creation.locked || baseChanged}>保存职责候选</SaveButton></footer></form></Modal>;
}
