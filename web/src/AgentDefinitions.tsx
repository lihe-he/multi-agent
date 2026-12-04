import { useEffect, useRef, useState } from 'react';
import { ArrowDownToLine, Bot, Plus, Upload } from 'lucide-react';
import { api, post } from './api';
import type { AgentDefinition, Project, Route } from './types';
import { Badge, Field, lines, Modal, SaveButton } from './ui';
import { AgentDefinitionVersions } from './AgentDefinitionVersions';

const capabilities = { read: '读取', search: '检索', write: '修改', verify: '验证命令', delegate: '继续委派', mcp: '已确认的 MCP' };
const maxMarkdownBytes = 65536;
type MarkdownExport = { fileName: string; markdown: string };
type MarkdownPreview = {
  valid: boolean;
  parsed: { id?: string; name: string; role: string; instructions: string; capabilities: string[]; scope: string[]; maxCalls: number; enabled: boolean };
  existing: { id: string; version: number; name: string } | null;
  permissionBoundaryNote: string;
};

export function AgentDefinitions({ definitions, projects, routes, onRefresh }: { definitions: AgentDefinition[]; projects: Project[]; routes: Route[]; onRefresh: () => Promise<void> }) {
  const [editing, setEditing] = useState<AgentDefinition | null | undefined>(undefined);
  const [importing, setImporting] = useState(false);
  const [exportError, setExportError] = useState('');
  const [historyId, setHistoryId] = useState('');
  const historyDefinition = definitions.find(definition => definition.id === historyId);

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
      <div className="workflow-actions"><button className="button secondary small" onClick={() => setEditing(definition)}>编辑定义与模型</button><button className="button secondary small" onClick={() => setHistoryId(definition.id)}>版本与回退</button><button className="button secondary small" onClick={() => exportMarkdown(definition.id)}><ArrowDownToLine size={14} />导出 .md</button></div>
    </article>)}</div>{!definitions.length && <p className="muted-text">尚未配置动态副 Agent 定义。</p>}
    {editing !== undefined && <DefinitionDialog key={editing?.id || 'new'} definition={editing || undefined} projects={projects} routes={routes} onClose={() => setEditing(undefined)} onSaved={onRefresh} />}
    {importing && <MarkdownImportDialog projects={projects} routes={routes} onClose={() => setImporting(false)} onImported={onRefresh} />}
    {historyDefinition && <AgentDefinitionVersions key={historyDefinition.id} definition={historyDefinition} projects={projects} routes={routes} onClose={() => setHistoryId('')} onSaved={onRefresh} />}
  </section>;
}

function MarkdownImportDialog({ projects, routes, onClose, onImported }: { projects: Project[]; routes: Route[]; onClose: () => void; onImported: () => Promise<void> }) {
  const [markdown, setMarkdown] = useState('');
  const [projectId, setProjectId] = useState('');
  const [routeId, setRouteId] = useState('');
  const [preview, setPreview] = useState<MarkdownPreview | null>(null);
  const [draftDefinitionId, setDraftDefinitionId] = useState(() => crypto.randomUUID());
  const [definitionIdForPreview, setDefinitionIdForPreview] = useState<string>();
  const [busy, setBusy] = useState(false);
  const [imported, setImported] = useState(false);
  const [error, setError] = useState('');
  const active = useRef(true);
  const inFlight = useRef(false);
  const request = useRef<AbortController | null>(null);
  useEffect(() => {
    active.current = true;
    return () => { active.current = false; request.current?.abort(); };
  }, []);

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
    if (!file || inFlight.current) return;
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
    if (inFlight.current || !markdown.trim()) return;
    setPreview(null); setError('');
    if (new TextEncoder().encode(markdown).length > maxMarkdownBytes) {
      setError('Markdown 模板不能超过 64 KiB（UTF-8）。');
      return;
    }
    inFlight.current = true; setBusy(true);
    const controller = new AbortController(); request.current = controller;
    try {
      const checked = await api<MarkdownPreview>('/agent-definitions/markdown/preview', { method: 'POST', body: JSON.stringify({ markdown, projectId, ...(definitionIdForPreview ? { id: definitionIdForPreview } : {}) }), signal: controller.signal });
      if (active.current && !controller.signal.aborted) {
        setPreview(checked.valid ? checked : null);
        if (checked.valid) setDefinitionIdForPreview(checked.parsed.id || draftDefinitionId);
      }
    } catch (failure) {
      if (active.current && !controller.signal.aborted) setError((failure as Error).message);
    } finally {
      inFlight.current = false;
      if (active.current) setBusy(false);
    }
  }

  return <Modal title="导入 Markdown 职责模板" description="先校验职责与版本，再确认导入。模板中的宿主绑定字段与疑似凭据会被拒绝；实际权限受任务授权约束。" onClose={() => { if (!inFlight.current) onClose(); }}><form onSubmit={async event => {
    event.preventDefault();
    if (inFlight.current || (!imported && !preview?.valid)) return;
    inFlight.current = true; setBusy(true); setError('');
    let saved = imported;
    try {
      if (!imported && preview) {
        await post('/agent-definitions/markdown/import', {
          id: preview.parsed.id || draftDefinitionId,
          markdown,
          projectId,
          routeId,
          ...(preview.existing ? { expectedVersion: preview.existing.version } : {}),
        });
        saved = true;
        if (active.current) setImported(true);
      }
      await onImported();
      if (active.current) onClose();
    } catch (failure) {
      if (active.current) {
        setPreview(null);
        setError(saved ? `模板已导入，列表刷新失败：${(failure as Error).message}。请刷新职责列表。` : `${(failure as Error).message}。请重新校验并核对已有定义后再确认。`);
      }
    } finally {
      inFlight.current = false;
      if (active.current) setBusy(false);
    }
  }}><div className="form-body">
    <Field label="选择本地 .md 文件（可选）"><input type="file" disabled={busy || imported} accept=".md,text/markdown,text/plain" onChange={event => { void readMarkdown(event.target.files?.[0]); event.target.value = ''; }} /></Field>
    <Field label="Markdown 模板内容" hint="需包含 --- 包裹的 YAML 元数据与职责说明正文，最多 64 KiB（UTF-8）。"><textarea required disabled={busy || imported} rows={8} className="mono" value={markdown} onChange={event => changeMarkdown(event.target.value)} /></Field>
    <div className="form-grid"><Field label="绑定模型路由"><select disabled={busy || imported} value={routeId} onChange={event => setRouteId(event.target.value)}><option value="">继承根任务路由</option>{routes.filter(route => route.engine === 'API').map(route => <option key={route.id} value={route.id}>{route.name} · {route.model}</option>)}</select></Field><Field label="绑定项目范围"><select disabled={busy || imported} value={projectId} onChange={event => { setProjectId(event.target.value); setPreview(null); setError(''); }}><option value="">全局可选</option>{projects.map(project => <option key={project.id} value={project.id}>{project.name}</option>)}</select></Field></div>
    {preview && <div className="card workflow-card" role="region" aria-label="模板预览"><p><strong>预览通过：</strong>{preview.parsed.name}（{preview.parsed.role}） · 上限 {preview.parsed.maxCalls} 次</p><p className="form-note">能力：{preview.parsed.capabilities.join(', ')} · 范围：{preview.parsed.scope.join(', ')}</p>{preview.existing && <p className="form-note">将更新已有定义 <code>{preview.existing.id}</code>（当前 v{preview.existing.version} → v{preview.existing.version + 1}）</p>}<p className="form-note">{preview.permissionBoundaryNote}</p></div>}
    {error && <p role="alert" className="form-error">{error}</p>}
  </div><footer>{!imported && <button type="button" className="button secondary" disabled={busy || !markdown.trim() || new TextEncoder().encode(markdown).length > maxMarkdownBytes} onClick={checkPreview}>校验预览</button>}<button type="button" className="button secondary" disabled={busy} onClick={onClose}>{imported ? '关闭' : '取消'}</button><SaveButton busy={busy} disabled={!imported && !preview?.valid}>{imported ? '刷新职责列表' : '确认导入模板'}</SaveButton></footer></form></Modal>;
}

function DefinitionDialog({ definition, projects, routes, onClose, onSaved }: { definition?: AgentDefinition; projects: Project[]; routes: Route[]; onClose: () => void; onSaved: () => Promise<void> }) {
  const [name, setName] = useState(definition?.name || ''); const [role, setRole] = useState(definition?.role || 'researcher');
  const [instructions, setInstructions] = useState(definition?.instructions || ''); const [selected, setSelected] = useState(definition?.capabilities || ['read', 'search']);
  const [routeId, setRouteId] = useState(definition?.routeId || ''); const [projectId, setProjectId] = useState(definition?.projectId || '');
  const [scope, setScope] = useState(definition?.scope.join('\n') || '**'); const [maxCalls, setMaxCalls] = useState(definition?.maxCalls || 8); const [enabled, setEnabled] = useState(definition?.enabled ?? true);
  const [busy, setBusy] = useState(false); const [error, setError] = useState('');
  return <Modal title={definition ? '编辑副 Agent 定义' : '新建副 Agent 定义'} description="定义提供职责和能力需求，任务确认后固定版本。停用会阻止当前副 Agent 新增调用。" onClose={onClose}><form onSubmit={async event => {
    event.preventDefault(); setBusy(true); setError('');
    try { await post('/agent-definitions', { ...(definition ? { id: definition.id, expectedVersion: definition.version } : {}), name, role, instructions, capabilities: selected, scope: lines(scope), routeId, projectId, maxCalls, enabled }); await onSaved(); onClose(); }
    catch (error) { setError((error as Error).message); } finally { setBusy(false); }
  }}><div className="form-body">
    <div className="form-grid"><Field label="Agent 名称"><input required maxLength={160} value={name} onChange={event => setName(event.target.value)} /></Field><Field label="角色标识"><input required maxLength={64} value={role} onChange={event => setRole(event.target.value)} /></Field></div>
    <Field label="职责与交付要求"><textarea required rows={5} maxLength={24000} value={instructions} onChange={event => setInstructions(event.target.value)} /></Field>
    <div className="field" role="group" aria-label="能力需求"><span>能力需求</span><div className="checkbox-row definition-permission-options">{Object.entries(capabilities).map(([capability, label]) => <label key={capability}><input type="checkbox" checked={selected.includes(capability)} onChange={event => setSelected(current => event.target.checked ? [...current, capability] : current.filter(value => value !== capability))} />{label}</label>)}</div><small>未被根任务或父阶段授权的能力会被移除。窄文件范围无法约束命令与外部 MCP 的访问，因此交回根授权阶段执行。</small></div>
    <div className="form-grid"><Field label="模型运行路由"><select value={routeId} onChange={event => setRouteId(event.target.value)}><option value="">继承根任务路由</option>{routes.filter(route => route.engine === 'API').map(route => <option key={route.id} value={route.id}>{route.name} · {route.model}</option>)}</select></Field><Field label="可选项目范围"><select value={projectId} onChange={event => setProjectId(event.target.value)}><option value="">全局可选</option>{projects.map(project => <option key={project.id} value={project.id}>{project.name}</option>)}</select></Field></div>
    <Field label="文件范围" hint="每行一项相对路径或 glob，与父执行和根授权逐层相交。"><textarea required rows={2} className="mono" value={scope} onChange={event => setScope(event.target.value)} /></Field>
    <Field label="单次调用上限"><input type="number" min={1} max={1000} value={maxCalls} onChange={event => setMaxCalls(Number(event.target.value))} /></Field>
    <label className="checkbox-row"><input type="checkbox" checked={enabled} onChange={event => setEnabled(event.target.checked)} />启用此定义</label>{error && <p role="alert" className="form-error">{error}</p>}
  </div><footer><button type="button" className="button secondary" onClick={onClose}>取消</button><SaveButton busy={busy}>保存定义版本</SaveButton></footer></form></Modal>;
}
