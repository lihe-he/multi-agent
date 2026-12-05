import { useEffect, useRef, useState } from 'react';
import type { FormEvent } from 'react';
import { Copy, Plus, RefreshCw } from 'lucide-react';
import { ApiError, currentConnection } from './api';
import type { Connection, Project } from './types';
import { Badge, Field, formatTime } from './ui';
import { createStageResource, readStageResources, sameStageResourceCreate, setStageResourceEnabled, stageResourceExplanation, stageResourceLifetimeExplanation } from './stage-resources';
import type { StageResourceCreate, StageResourceDefinition } from './stage-resources';
import './stage-resources.css';

type Creation = { source: string; request: StageResourceCreate };
const unresolvedCreations = new Map<string, StageResourceCreate>();

export function StageResourceRegistry({ connected, projects }: { connected: boolean; projects: Project[] }) {
  const connection = currentConnection();
  const source = JSON.stringify([connection.baseUrl, connection.token]);
  const [definitions, setDefinitions] = useState<StageResourceDefinition[] | null>(null);
  const [loadedConnection, setLoadedConnection] = useState<Connection | null>(null);
  const [name, setName] = useState(''), [description, setDescription] = useState(''), [capacity, setCapacity] = useState(1);
  const [projectIds, setProjectIds] = useState<string[]>([]);
  const [creation, setCreation] = useState<Creation | null>(() => {
    const request = unresolvedCreations.get(source); return request ? { source, request } : null;
  });
  const [busy, setBusy] = useState(''), [error, setError] = useState(''), [notice, setNotice] = useState('');
  const [revision, setRevision] = useState(0), [paused, setPaused] = useState(false);
  const epoch = useRef(0), controller = useRef<AbortController | null>(null), mounted = useRef(false);
  const projectsKey = JSON.stringify(projects.map(project => project.id).sort());
  const available = definitions && loadedConnection === connection && connected && !paused ? definitions : null;
  const pending = creation?.source === source ? creation.request : null;

  useEffect(() => {
    const generation = ++epoch.current, read = new AbortController(); controller.current = read; mounted.current = true;
    setDefinitions(null); setLoadedConnection(null); setError(''); setNotice(''); setPaused(false);
    const request = unresolvedCreations.get(source); setCreation(request ? { source, request } : null);
    setName(''); setDescription(''); setCapacity(1); setProjectIds([]);
    const current = () => mounted.current && generation === epoch.current && !read.signal.aborted && connection === currentConnection();
    const hide = () => { ++epoch.current; controller.current?.abort(); setDefinitions(null); setLoadedConnection(null); setBusy(''); setPaused(true); setError(''); setNotice(''); };
    window.addEventListener('pagehide', hide);
    if (connected) {
      setBusy('read');
      queueMicrotask(() => {
        if (!current()) return;
        void readStageResources(read.signal).then(result => {
          if (current()) { setDefinitions(result.definitions); setLoadedConnection(connection); }
        }).catch(failure => { if (current()) setError(failure instanceof Error ? failure.message : '无法读取阶段资源。'); })
          .finally(() => { if (current()) setBusy(''); });
      });
    } else setBusy('');
    return () => { mounted.current = false; ++epoch.current; controller.current?.abort(); window.removeEventListener('pagehide', hide); };
  }, [connected, connection, revision, projectsKey]);

  function begin(action: string) {
    if (!connected || paused || connection !== currentConnection() || busy) return null;
    controller.current?.abort(); const actionController = new AbortController(); controller.current = actionController;
    const generation = ++epoch.current;
    setBusy(action); setError(''); setNotice('');
    return { signal: actionController.signal, current: () => mounted.current && generation === epoch.current && !actionController.signal.aborted && connection === currentConnection() };
  }

  function finishCreation(result: StageResourceDefinition, request: StageResourceCreate) {
    if (!sameStageResourceCreate(result, request)) throw new Error('原编号已存在，但内容与提交时不一致。请保留编号核对，勿再次创建。');
    unresolvedCreations.delete(source); setCreation(null);
    setDefinitions(items => [...(items || []).filter(item => item.id !== result.id), result]); setLoadedConnection(connection);
    setName(''); setDescription(''); setCapacity(1); setProjectIds([]); setNotice(`已登记 ${result.name}，稳定编号 ${result.id}。`);
  }

  async function create(event: FormEvent) {
    event.preventDefault();
    if (!available || pending || !name.trim() || !projectIds.length || !Number.isInteger(capacity) || capacity < 1 || capacity > 64 || available.length >= 64) return;
    if (projectIds.some(id => !projects.some(project => project.id === id))) { setError('允许项目已变化，请重新读取后选择。'); return; }
    if (available.some(item => item.name === name.trim())) { setError('已有同名阶段资源，请使用清晰且不重复的名称。'); return; }
    const action = begin('create'); if (!action) return;
    try {
      const request: StageResourceCreate = { id: crypto.randomUUID(), name: name.trim(), description: description.trim(), capacity, projectIds: [...projectIds].sort() };
      unresolvedCreations.set(source, request); setCreation({ source, request });
      const result = await createStageResource(request, action.signal);
      if (action.current()) finishCreation(result, request);
    } catch (failure) {
      if (!action.current()) return;
      if (failure instanceof ApiError && failure.status >= 400 && failure.status < 500 && failure.status !== 409) {
        unresolvedCreations.delete(source); setCreation(null);
      }
      setError(failure instanceof Error ? failure.message : '创建回执未确认，请按原编号查询。');
    } finally { if (action.current()) setBusy(''); }
  }

  async function findOriginal() {
    if (!pending) return;
    const action = begin('recover'); if (!action) return;
    try {
      const result = await readStageResources(action.signal); if (!action.current()) return;
      setDefinitions(result.definitions); setLoadedConnection(connection);
      const original = result.definitions.find(item => item.id === pending.id);
      if (original) finishCreation(original, pending);
      else setNotice(`本次清单尚未查到原编号 ${pending.id}。未重发创建；请稍后继续按原编号核对。`);
    } catch (failure) { if (action.current()) setError(failure instanceof Error ? failure.message : '无法查询原编号。'); }
    finally { if (action.current()) setBusy(''); }
  }

  async function toggle(value: StageResourceDefinition) {
    const action = begin(value.id); if (!action) return;
    try {
      const result = await setStageResourceEnabled(value, !value.enabled, action.signal);
      if (action.current()) { setDefinitions(items => items?.map(item => item.id === result.id ? result : item) || null); setNotice(`${result.name}已${result.enabled ? '启用' : '停用'}，当前 v${result.version}。`); }
    } catch (failure) {
      if (action.current()) { setDefinitions(null); setLoadedConnection(null); setError(`${failure instanceof Error ? failure.message : '启停回执未确认。'} 请刷新清单核对当前版本；未自动重试。`); }
    } finally { if (action.current()) setBusy(''); }
  }

  async function copy(id: string) {
    const generation = epoch.current;
    const current = () => mounted.current && generation === epoch.current && connection === currentConnection();
    try { await navigator.clipboard.writeText(id); if (current()) setNotice('稳定编号已复制。'); }
    catch { if (current()) setError('无法自动复制，请选择完整稳定编号手动复制。'); }
  }

  return <section className="card full-width stage-resource-panel" aria-label="Workflow 阶段资源登记">
    <header className="stage-resource-heading"><h3>Workflow 阶段资源登记</h3><button className="button secondary small" type="button" disabled={!connected || !!busy} onClick={() => setRevision(value => value + 1)}><RefreshCw size={14} />刷新资源清单</button></header>
    <p className="stage-resource-scope">{stageResourceExplanation}</p>
    <p className="stage-resource-scope">{stageResourceLifetimeExplanation} 名称、说明、容量和允许项目在创建后固定；启停使用当前版本核对。有待申请、已持有或未知预约时不能停用。</p>
    {!connected && <p role="status" className="stage-resource-message">核心连接未确认，资源清单已清除。</p>}
    {paused && connected && <p role="status" className="stage-resource-message">页面已暂停，资源清单已清除。请刷新读取。</p>}
    {busy === 'read' && <p role="status" className="stage-resource-message">正在读取本核心资源清单…</p>}
    {error && <p className="form-error" role="alert">{error}</p>}
    {notice && <p className="stage-resource-message" role="status">{notice}</p>}
    {pending && <div className="stage-resource-card" aria-label="原创建回执核对"><h4>原创建回执待核对</h4><code>{pending.id}</code><p>{pending.name} · 容量 {pending.capacity}。保留原内容，仅按原编号查询；未自动重发或生成另一编号。</p>
      <button type="button" className="button secondary small" disabled={!connected || !!busy || paused} onClick={() => void findOriginal()}>按原编号查询创建结果</button></div>}
    {available && <>
      <div className="stage-resource-list" aria-label="已登记阶段资源">{available.map(resource => <article className="stage-resource-card" key={resource.id} aria-label={resource.name}>
        <div className="stage-resource-heading"><h4>{resource.name}</h4><Badge state={resource.enabled ? 'ACTIVE' : 'DISABLED'}>{resource.enabled ? '已启用' : '已停用'}</Badge></div>
        <p>{resource.description || '未填写说明'}</p><p>容量 {resource.capacity} · {resource.capacity === 1 ? '排他预约' : '每个节点占用一份'} · v{resource.version}</p>
        <code>{resource.id}</code><p>允许项目：{resource.projectIds.map(id => projects.find(project => project.id === id)?.name || `未在本次项目清单中（${id}）`).join('、')}</p>
        <p>更新时间：{formatTime(resource.updatedAt)}</p><div className="stage-resource-actions"><button type="button" className="text-button" onClick={() => void copy(resource.id)}><Copy size={13} />复制稳定编号</button>
          <button type="button" className="button secondary small" disabled={!!busy || !connected} onClick={() => void toggle(resource)}>{busy === resource.id ? '正在核对…' : resource.enabled ? '停用资源' : '启用资源'}</button></div>
      </article>)}</div>
      {!available.length && <p className="form-note">尚未登记阶段资源。登记后可将稳定编号填入 Workflow 节点的 resources 清单。</p>}
      {available.length >= 64 ? <p className="form-note">已达到 64 项登记上限。</p> : <form className="stage-resource-form" onSubmit={event => void create(event)} aria-label="登记阶段资源">
        <h4>登记阶段资源</h4><div className="form-grid"><Field label="资源名称"><input maxLength={120} required value={name} disabled={!!busy || !!pending} onChange={event => setName(event.target.value)} /></Field>
          <Field label="预约容量" hint="1 为排他，最多 64；每个声明节点占用一份。"><input type="number" min={1} max={64} step={1} required value={capacity} disabled={!!busy || !!pending} onChange={event => setCapacity(Number(event.target.value))} /></Field></div>
        <Field label="资源说明"><textarea maxLength={2000} rows={2} value={description} disabled={!!busy || !!pending} onChange={event => setDescription(event.target.value)} /></Field>
        <fieldset className="stage-resource-projects" disabled={!!busy || !!pending}><legend>允许使用的项目</legend>{projects.map(project => <label key={project.id}><input type="checkbox" checked={projectIds.includes(project.id)} onChange={event => {
          const selected = event.target.checked; setProjectIds(ids => selected ? [...ids, project.id] : ids.filter(id => id !== project.id));
        }} />{project.name}</label>)}{!projects.length && <p className="form-note">请先导入项目，再登记其可用资源。</p>}</fieldset>
        <div className="stage-resource-actions"><button type="submit" className="button primary small" disabled={!!busy || !!pending || !name.trim() || !projectIds.length || !Number.isInteger(capacity) || capacity < 1 || capacity > 64}><Plus size={14} />创建固定资源</button><span className="stage-resource-scope">提交时生成稳定 UUID；创建后可复制到节点声明。</span></div>
      </form>}
    </>}
  </section>;
}
