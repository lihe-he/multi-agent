import { useEffect, useRef, useState } from 'react';
import { api, currentConnection } from './api';
import type { AgentDefinition, Project, Route } from './types';
import { Badge, Field, formatTime, Modal, SaveButton } from './ui';
import { CandidateCreationFeedback, useDefinitionCandidateCreation } from './DefinitionCandidateCreation';
import type { DefinitionCandidate } from './agent-definition-candidates';
import './agent-definition-versions.css';

type DefinitionRevision = {
  version: number; name: string; role: string; current: boolean;
  archivedAt?: string; source?: string; sourceVersion?: number;
};
type DefinitionVersionsPage = { definition: AgentDefinition; versions: DefinitionRevision[]; hasMore: boolean; next: number };

const capabilityNames: Record<string, string> = { read: '读取', search: '检索', write: '修改', verify: '验证命令', delegate: '继续委派', mcp: '已确认的 MCP' };

function isRecord(value: unknown): value is Record<string, unknown> {
  return !!value && typeof value === 'object' && !Array.isArray(value);
}

function isVersion(value: unknown): value is number {
  return typeof value === 'number' && Number.isSafeInteger(value) && value > 0;
}

function isTextList(value: unknown): value is string[] {
  return Array.isArray(value) && value.every(item => typeof item === 'string' && !!item.trim());
}

function requireDefinition(value: unknown): AgentDefinition {
  if (!isRecord(value) || typeof value.id !== 'string' || !value.id || !isVersion(value.version)
      || typeof value.name !== 'string' || !value.name.trim() || typeof value.role !== 'string' || !value.role.trim()
      || typeof value.instructions !== 'string' || !value.instructions.trim()
      || !isTextList(value.capabilities) || value.capabilities.some(capability => !Object.hasOwn(capabilityNames, capability))
      || !isTextList(value.scope) || !value.scope.length || !isVersion(value.maxCalls) || value.maxCalls > 1000
      || typeof value.enabled !== 'boolean' || typeof value.projectId !== 'string' || typeof value.routeId !== 'string') {
    throw new Error('职责快照回执不完整，请刷新重新核对。');
  }
  return value as unknown as AgentDefinition;
}

function requireVersionsPage(value: unknown, before: number): DefinitionVersionsPage {
  if (!isRecord(value) || !Array.isArray(value.versions) || value.versions.length > 15 || typeof value.hasMore !== 'boolean'
      || typeof value.next !== 'number' || !Number.isSafeInteger(value.next) || value.next < 0) {
    throw new Error('职责版本列表回执无效，请刷新重新核对。');
  }
  requireDefinition(value.definition);
  let previous = before || Number.MAX_SAFE_INTEGER;
  for (const revision of value.versions) {
    if (!isRecord(revision) || !isVersion(revision.version) || revision.version >= previous
        || typeof revision.name !== 'string' || !revision.name.trim() || typeof revision.role !== 'string' || !revision.role.trim()
        || typeof revision.current !== 'boolean' || (revision.archivedAt !== undefined && typeof revision.archivedAt !== 'string')
        || (revision.source !== undefined && typeof revision.source !== 'string') || (revision.sourceVersion !== undefined && !isVersion(revision.sourceVersion))) {
      throw new Error('职责版本摘要回执无效，请刷新重新核对。');
    }
    previous = revision.version;
  }
  if (value.hasMore ? !value.versions.length || value.next !== previous : value.next !== 0) {
    throw new Error('职责版本分页回执无效，请刷新重新核对。');
  }
  return value as unknown as DefinitionVersionsPage;
}

export function AgentDefinitionVersions({ definition, projects, routes, onClose, onCandidate }: {
  definition: AgentDefinition; projects: Project[]; routes: Route[]; onClose: () => void; onCandidate: (candidate: DefinitionCandidate) => void;
}) {
  const [current, setCurrent] = useState(definition);
  const [revisions, setRevisions] = useState<DefinitionRevision[]>([]);
  const [selected, setSelected] = useState(definition.version);
  const [detail, setDetail] = useState<AgentDefinition | null>(null);
  const [before, setBefore] = useState(0);
  const [next, setNext] = useState(0);
  const [refresh, setRefresh] = useState(0);
  const [loadingList, setLoadingList] = useState(true);
  const [loadingDetail, setLoadingDetail] = useState(true);
  const [listError, setListError] = useState('');
  const [detailError, setDetailError] = useState('');
  const [saveError, setSaveError] = useState('');
  const [notice, setNotice] = useState('');
  const [confirmed, setConfirmed] = useState('');
  const [needsRefresh, setNeedsRefresh] = useState(false);
  const [busy, setBusy] = useState(false);
  const creation = useDefinitionCandidateCreation(onCandidate);
  const active = useRef(true);
  const inFlight = useRef(false);
  const currentRef = useRef(current);
  currentRef.current = current;
  const listSequence = useRef(0);
  const detailSequence = useRef(0);
  const connection = useRef(currentConnection());
  const sameConnection = () => connection.current === currentConnection();
  const path = `/agent-definitions/${encodeURIComponent(definition.id)}`;
  const confirmationKey = detail ? `${current.id}:${current.version}:${detail.version}` : '';
  const parentAhead = definition.version > current.version;
  const canRollback = !!detail && detail.version !== current.version && !loadingList && !loadingDetail && !listError && !detailError && !needsRefresh && !parentAhead && sameConnection();

  function refreshHistory() {
    if (inFlight.current || !sameConnection()) return;
    setConfirmed(''); setDetail(null); setBefore(0); setNext(0);
    setRefresh(value => value + 1);
  }

  useEffect(() => {
    active.current = true;
    return () => { active.current = false; };
  }, []);

  useEffect(() => {
    if (definition.version <= currentRef.current.version) return;
    currentRef.current = definition;
    setCurrent(definition); setConfirmed(''); setDetail(null); setNeedsRefresh(true);
    setNotice('职责定义已有新版本，请重新核对历史内容和当前绑定。');
    setBefore(0); setNext(0); setRefresh(value => value + 1);
  }, [definition.id, definition.version]);

  useEffect(() => {
    const controller = new AbortController(), sequence = ++listSequence.current;
    setLoadingList(true); setListError(''); setConfirmed('');
    if (!sameConnection()) return () => controller.abort();
    api<unknown>(`${path}/versions?before=${before}&limit=15`, { signal: controller.signal }).then(response => {
      if (controller.signal.aborted || sequence !== listSequence.current || !sameConnection()) return;
      const page = requireVersionsPage(response, before);
      if (page.definition.id !== definition.id || page.definition.version < currentRef.current.version) throw new Error('当前职责版本已变化，请刷新版本重新核对。');
      currentRef.current = page.definition;
      setCurrent(page.definition);
      setRevisions(items => before ? [...new Map([...items, ...page.versions].map(item => [item.version, item])).values()] : page.versions);
      setNext(page.hasMore ? page.next : 0);
      setNeedsRefresh(false);
    }).catch(error => {
      if (!controller.signal.aborted && sequence === listSequence.current && sameConnection()) setListError((error as Error).message);
    }).finally(() => {
      if (!controller.signal.aborted && sequence === listSequence.current && sameConnection()) setLoadingList(false);
    });
    return () => controller.abort();
  }, [path, before, refresh]);

  useEffect(() => {
    const controller = new AbortController(), sequence = ++detailSequence.current;
    setDetail(null); setLoadingDetail(true); setDetailError(''); setConfirmed('');
    if (!sameConnection()) return () => controller.abort();
    api<unknown>(`${path}/versions/${selected}`, { signal: controller.signal }).then(response => {
      if (controller.signal.aborted || sequence !== detailSequence.current || !sameConnection()) return;
      const value = requireDefinition(response);
      if (value.id !== definition.id || value.version !== selected) throw new Error('职责详情不属于所选版本，请刷新重新核对。');
      setDetail(value);
    }).catch(error => {
      if (!controller.signal.aborted && sequence === detailSequence.current && sameConnection()) setDetailError((error as Error).message);
    }).finally(() => {
      if (!controller.signal.aborted && sequence === detailSequence.current && sameConnection()) setLoadingDetail(false);
    });
    return () => controller.abort();
  }, [path, selected, refresh]);

  async function rollback() {
    if (inFlight.current || creation.locked || !canRollback || !confirmationKey || confirmed !== confirmationKey || !detail || currentRef.current.version !== current.version) return;
    inFlight.current = true; setBusy(true); setSaveError(''); setNotice(''); setConfirmed('');
    try {
      const created = await creation.create({ definitionId: definition.id, expectedBaseVersion: current.version, source: 'ROLLBACK', sourceVersion: detail.version },
        { name: detail.name, role: detail.role, instructions: detail.instructions, capabilities: detail.capabilities, scope: detail.scope, maxCalls: detail.maxCalls,
          projectId: current.projectId || '', routeId: current.routeId || '', enabled: current.enabled });
      if (!created && active.current && sameConnection()) setNeedsRefresh(true);
    } catch (error) {
      if (!active.current || !sameConnection()) return;
      setConfirmed(''); setNeedsRefresh(true); setSaveError((error as Error).message);
    } finally {
      inFlight.current = false;
      if (active.current) setBusy(false);
    }
  }

  const selectedRevision = revisions.find(item => item.version === selected);
  const sourceLabel = selectedRevision?.source === 'ROLLBACK' ? '历史内容回退' : selectedRevision?.source === 'EDIT' ? '编辑保存' : '职责快照';
  const availableVersions = [...new Set([current.version, selected, ...revisions.map(item => item.version)])].sort((left, right) => right - left);
  const close = () => { if (!inFlight.current && !creation.busy) onClose(); };
  return <Modal wide title={`职责版本 · ${current.name}`} description="查看历史职责内容，并据此保存候选。候选经过真实试运行和单独批准后才产生新版本。" onClose={close}>
    <form onSubmit={event => { event.preventDefault(); void rollback(); }}><div className="form-body agent-definition-versions">
      <div className="definition-version-toolbar"><Field label="职责历史版本"><select disabled={busy || creation.locked || !sameConnection()} value={selected} onChange={event => {
        setSelected(Number(event.target.value)); setDetail(null); setConfirmed(''); setSaveError(''); setNotice('');
      }}>{availableVersions.map(number => <option key={number} value={number}>v{number}{number === current.version ? ' · 当前' : ''}{revisions.find(item => item.version === number)?.name ? ` · ${revisions.find(item => item.version === number)?.name}` : ''}</option>)}</select></Field>
        <button type="button" className="button secondary small" disabled={busy || creation.locked || loadingList || !sameConnection()} onClick={refreshHistory}>刷新版本</button>
        {next > 0 && <button type="button" className="text-button" disabled={busy || creation.locked || loadingList || !sameConnection()} onClick={() => { setConfirmed(''); setBefore(next); }}>读取更早版本</button>}
      </div>
      {loadingList && <p role="status" className="form-note">正在读取版本记录…</p>}
      <section className="definition-version-bindings" aria-label="当前定义与绑定">
        <div className="workflow-actions"><strong>当前 v{current.version}</strong><Badge state={current.enabled ? 'ACTIVE' : 'DISABLED'} /></div>
        <dl><dt>项目</dt><dd>{projects.find(project => project.id === current.projectId)?.name || current.projectId || '全局可选'}</dd><dt>路由</dt><dd>{routes.find(route => route.id === current.routeId)?.name || current.routeId || '继承根任务路由'}</dd></dl>
        <p>回退保留当前编号、项目、路由和启用状态，实际权限继续受任务授权约束。</p>
      </section>
      {loadingDetail && <p role="status" className="form-note">正在核对所选职责内容…</p>}
      {detail && <section className="definition-version-detail" aria-label={`职责 v${detail.version} 内容`}>
        <div className="workflow-actions"><h3>{detail.name}</h3><span className="chip">v{detail.version}</span></div>
        <p className="definition-revision-source">{sourceLabel}{selectedRevision?.source === 'ROLLBACK' && selectedRevision.sourceVersion ? ` · 来源 v${selectedRevision.sourceVersion}` : ''}{selectedRevision?.archivedAt && ` · 归档于 ${formatTime(selectedRevision.archivedAt)}`}</p>
        <dl><dt>角色</dt><dd>{detail.role}</dd><dt>能力需求</dt><dd>{detail.capabilities.map(value => capabilityNames[value] || value).join('、')}</dd><dt>文件范围</dt><dd><code>{detail.scope.join('，')}</code></dd><dt>调用上限</dt><dd>{detail.maxCalls} 次</dd></dl>
        <div><h4>职责与交付要求</h4><pre>{detail.instructions}</pre></div>
      </section>}
      {detail && canRollback && <label className="definition-version-confirm"><input type="checkbox" disabled={busy || creation.locked} checked={confirmed === confirmationKey} onChange={event => setConfirmed(event.target.checked ? confirmationKey : '')} />确认以 v{detail.version} 的职责内容建立未发布候选</label>}
      {(listError || detailError || saveError) && <p className="form-error" role="alert">{[listError, detailError, saveError].filter(Boolean).join('；')}</p>}
      {notice && <p className="definition-version-notice" role="status">{notice}</p>}
      <CandidateCreationFeedback creation={creation} />
      {!sameConnection() && <p className="form-error" role="alert">核心连接已变化，请关闭后重新打开职责版本。</p>}
    </div><footer><button type="button" className="button secondary" disabled={busy || creation.busy} onClick={close}>关闭</button><SaveButton busy={busy || creation.busy} disabled={creation.locked || !canRollback || confirmed !== confirmationKey}>用历史内容保存候选</SaveButton></footer></form>
  </Modal>;
}
