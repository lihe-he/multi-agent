import { useEffect, useRef, useState } from 'react';
import type { ReactNode } from 'react';
import { RefreshCw } from 'lucide-react';
import { api, currentConnection } from './api';
import type { ResourceCounts, ResourceDiagnosticSnapshot, ResourceLease, ResourceOwner } from './resource-diagnostics';
import { requireResourceDiagnostics, resourceDiagnosticLimit } from './resource-diagnostics';
import { ExternalWaitDiagnostics } from './ExternalWaitDiagnostics';
import type { ExternalWaitSnapshot } from './external-waits';
import { requireExternalWaits } from './external-waits';
import { ModelRequestLeaseDiagnostics } from './ModelRequestLeaseDiagnostics';
import type { ModelRequestLeaseSnapshot } from './model-request-leases';
import { requireModelRequestLeases } from './model-request-leases';
import { SharedModelCapacityDiagnostics } from './SharedModelCapacityDiagnostics';
import type { SharedModelCapacitySnapshot } from './shared-model-capacity';
import { requireSharedModelCapacity } from './shared-model-capacity';
import { formatTime } from './ui';
import './resource-diagnostics.css';

function ResourceAmounts({ values }: { values: ResourceCounts }) {
  const entries = Object.entries(values);
  return <><dl className="resource-amounts">{entries.slice(0, resourceDiagnosticLimit).map(([name, count]) => <div key={name}><dt>{name}</dt><dd>{count}</dd></div>)}</dl>
    {entries.length > resourceDiagnosticLimit && <p className="form-note">资源项显示 {resourceDiagnosticLimit} / {entries.length}。</p>}</>;
}

function ResourceSource({ owner }: { owner: ResourceOwner }) {
  return <div className="resource-source"><dl><dt>任务</dt><dd>{owner.taskId || '非任务来源'}</dd><dt>Agent 运行</dt><dd>{owner.agentRunId || '未关联 Agent 运行'}</dd></dl>
    <details><summary>执行来源</summary><dl><dt>主体</dt><dd>{owner.ownerId}</dd><dt>根尝试</dt><dd>{owner.taskExecutionId || '未记录'}</dd><dt>操作</dt><dd>{owner.operationId || '申请时尚未开始操作'}</dd></dl></details>
  </div>;
}

function ResourceSection({ title, total, count, empty, children }: { title: string; total: number; count: number; empty: string; children: ReactNode }) {
  return <section className="resource-diagnostic-group" aria-label={title}><header><h4>{title}</h4><span>显示 {count} / {total}</span></header>
    {total > count && <p className="form-note">本次最多读取 {resourceDiagnosticLimit} 条，仍有记录未显示。</p>}
    {count ? children : <p className="resource-empty">{empty}</p>}
  </section>;
}

function LeaseRecord({ lease }: { lease: ResourceLease }) {
  return <div className="resource-lease-record"><ResourceSource owner={lease.owner} /><ResourceAmounts values={lease.resources} />
    <details><summary>原租约与申请</summary><dl className="resource-identifiers"><dt>租约</dt><dd>{lease.leaseId}</dd><dt>申请</dt><dd>{lease.requestId}</dd><dt>授予时间</dt><dd>{formatTime(lease.grantedAt)}</dd></dl></details>
  </div>;
}

export function ResourceDiagnostics({ connected }: { connected: boolean }) {
  const connection = currentConnection();
  const [snapshot, setSnapshot] = useState<ResourceDiagnosticSnapshot | null>(null);
  const [external, setExternal] = useState<ExternalWaitSnapshot | null>(null);
  const [externalBusy, setExternalBusy] = useState(false), [externalError, setExternalError] = useState('');
  const [models, setModels] = useState<ModelRequestLeaseSnapshot | null>(null);
  const [modelsBusy, setModelsBusy] = useState(false), [modelsError, setModelsError] = useState('');
  const [sharedModels, setSharedModels] = useState<SharedModelCapacitySnapshot | null>(null);
  const [sharedModelsBusy, setSharedModelsBusy] = useState(false), [sharedModelsError, setSharedModelsError] = useState('');
  const [busy, setBusy] = useState(false), [error, setError] = useState(''), [refresh, setRefresh] = useState(0), [paused, setPaused] = useState(false);
  const epoch = useRef(0), captured = useRef({ connection, at: '', external: null as ExternalWaitSnapshot | null, models: null as ModelRequestLeaseSnapshot | null, sharedModels: null as SharedModelCapacitySnapshot | null });
  const manualRequired = useRef(!connected);
  useEffect(() => {
    const controller = new AbortController(), requestEpoch = ++epoch.current;
    if (captured.current.connection !== connection) { captured.current = { connection, at: '', external: null, models: null, sharedModels: null }; manualRequired.current = true; }
    const current = () => !controller.signal.aborted && requestEpoch === epoch.current && connection === currentConnection();
    const invalidate = () => {
      ++epoch.current; controller.abort(); manualRequired.current = true; setSnapshot(null); setExternal(null); setModels(null); setSharedModels(null);
      setBusy(false); setExternalBusy(false); setModelsBusy(false); setSharedModelsBusy(false); setPaused(true); setError(''); setExternalError(''); setModelsError(''); setSharedModelsError('');
    };
    window.addEventListener('pagehide', invalidate);
    setSnapshot(null); setExternal(null); setModels(null); setSharedModels(null); setError(''); setExternalError(''); setModelsError(''); setSharedModelsError('');
    if (!connected) manualRequired.current = true;
    if (connected && !manualRequired.current) {
      setBusy(true); setExternalBusy(true); setModelsBusy(true); setSharedModelsBusy(true); setPaused(false);
      queueMicrotask(() => {
        if (!current()) return;
        const resourceRead = api<unknown>(`/resources?limit=${resourceDiagnosticLimit}`, { signal: controller.signal, cache: 'no-store' }).then(value => {
          if (!current()) return;
          const next = requireResourceDiagnostics(value, captured.current.at);
          captured.current.at = next.capturedAt;
          setSnapshot(next);
        }).catch(failure => {
          if (current()) { setSnapshot(null); setError(failure instanceof Error ? failure.message : '无法读取资源诊断。'); }
        }).finally(() => { if (current()) setBusy(false); });
        const externalRead = api<unknown>(`/resources/external-waits?limit=${resourceDiagnosticLimit}`, { signal: controller.signal, cache: 'no-store' }).then(value => {
          if (!current()) return;
          const next = requireExternalWaits(value, captured.current.external);
          captured.current.external = next;
          setExternal(next);
        }).catch(failure => {
          if (current()) { setExternal(null); setExternalError(failure instanceof Error ? failure.message : '无法读取外部等待诊断。'); }
        }).finally(() => { if (current()) setExternalBusy(false); });
        const modelsRead = api<unknown>(`/resources/model-request-leases?limit=${resourceDiagnosticLimit}`, { signal: controller.signal, cache: 'no-store' }).then(value => {
          if (!current()) return;
          const next = requireModelRequestLeases(value, { previous: captured.current.models });
          captured.current.models = next;
          setModels(next);
        }).catch(failure => {
          if (current()) { setModels(null); setModelsError(failure instanceof Error ? failure.message : '无法读取未决模型调用。'); }
        }).finally(() => { if (current()) setModelsBusy(false); });
        const sharedModelsRead = api<unknown>(`/resources/shared-model-capacity?limit=${resourceDiagnosticLimit}`, { signal: controller.signal, cache: 'no-store' }).then(value => {
          if (!current()) return;
          const next = requireSharedModelCapacity(value, captured.current.sharedModels);
          captured.current.sharedModels = next;
          setSharedModels(next);
        }).catch(failure => {
          if (current()) { setSharedModels(null); setSharedModelsError(failure instanceof Error ? failure.message : '无法读取同机共享模型容量。'); }
        }).finally(() => { if (current()) setSharedModelsBusy(false); });
        void Promise.allSettled([resourceRead, externalRead, modelsRead, sharedModelsRead]);
      });
    } else { setBusy(false); setExternalBusy(false); setModelsBusy(false); setSharedModelsBusy(false); }
    return () => { ++epoch.current; controller.abort(); window.removeEventListener('pagehide', invalidate); };
  }, [connected, connection, refresh]);
  const valid = connected && !paused && captured.current.connection === connection ? snapshot : null;
  const validExternal = connected && !paused && captured.current.connection === connection ? external : null;
  const validModels = connected && !paused && captured.current.connection === connection ? models : null;
  const validSharedModels = connected && !paused && captured.current.connection === connection ? sharedModels : null;
  return <section className="card compact full-width resource-diagnostics" aria-label="资源持有与等待">
    <header className="resource-diagnostic-heading"><div><h3>资源持有与等待</h3><p>本机资源容量、团队等待与外部保护分别采样。未确认的停止和外部效果，请沿原执行记录核对。</p></div>
      <button type="button" className="button secondary small" disabled={!connected || busy || externalBusy || modelsBusy || sharedModelsBusy} onClick={() => { manualRequired.current = false; setRefresh(value => value + 1); }}><RefreshCw size={14} />刷新资源快照</button>
    </header>
    {!connected && <p role="status" className="resource-diagnostic-note">核心连接未确认，资源快照已清除。恢复后请刷新读取。</p>}
    {connected && paused && <p role="status" className="resource-diagnostic-note">页面已暂停，资源快照已清除。恢复后请刷新读取。</p>}
    {busy && <p role="status" className="resource-diagnostic-note">正在读取资源快照…</p>}
    {connected && !busy && !valid && !error && !paused && <p role="status" className="resource-diagnostic-note">请刷新读取本次资源快照。</p>}
    {error && <p role="alert" className="form-error">{error}</p>}
    {valid && <>
      <p className="resource-diagnostic-note">读取时快照 · {formatTime(valid.capturedAt)}。后续变化请手动刷新。</p>
      {valid.admission?.blocked && <p className="form-error" role="alert">新资源申请已阻塞：{valid.admission.reason}。本次列表不能证明原持有记录已清空，请核对原执行与恢复诊断。</p>}
      <section aria-label="登记资源容量" className="resource-capacities">{Object.entries(valid.capacities).slice(0, resourceDiagnosticLimit).map(([name, capacity]) => <div key={name}><span>{name}</span><strong>{valid.used[name] ?? 0} / {capacity}</strong><small>已登记占用 / 容量</small></div>)}</section>
      {Object.keys(valid.capacities).length > resourceDiagnosticLimit && <p className="form-note">容量项显示 {resourceDiagnosticLimit} / {Object.keys(valid.capacities).length}。</p>}
      <ResourceSection title="已持有租约" total={valid.holders.total} count={valid.holders.items.length} empty="本次快照没有已登记的持有租约。">
        <ul className="resource-records">{valid.holders.items.map(lease => <li key={lease.leaseId}><b>已持有</b><LeaseRecord lease={lease} /></li>)}</ul>
      </ResourceSection>
      <ResourceSection title="待申请动作" total={valid.waiters.total} count={valid.waiters.items.length} empty="本次快照没有待申请动作。">
        <ul className="resource-records">{valid.waiters.items.map(request => <li key={request.requestId}><b>待申请</b><ResourceSource owner={request.owner} /><ResourceAmounts values={request.resources} /><p className="resource-identifiers">申请 {request.requestId} · {formatTime(request.queuedAt)}</p></li>)}</ul>
      </ResourceSection>
      <ResourceSection title="团队依赖等待" total={valid.dependencyWaits.total} count={valid.dependencyWaits.items.length} empty="本次快照没有团队依赖等待。">
        <ul className="resource-records">{valid.dependencyWaits.items.map(wait => <li key={wait.waitId}><b>{wait.reason === 'wait_agent' ? '父任务等待副任务' : wait.reason === 'dependsOn' ? '副任务等待前置任务' : wait.reason || '依赖等待'}</b>
          <div className="resource-dependency"><div><h5>等待方</h5><ResourceSource owner={wait.owner} /></div><div><h5>等待目标</h5><ResourceSource owner={wait.target} /></div></div>
          <p className="resource-identifiers">等待 {wait.waitId} · {formatTime(wait.since)}</p></li>)}</ul>
      </ResourceSection>
      <ResourceSection title="资源不足原因" total={valid.blocked.total} count={valid.blocked.items.length} empty="本次快照没有已登记的资源不足。">
        <ul className="resource-records">{valid.blocked.items.map(request => <li key={request.requestId}><b>待申请资源不足</b><ResourceSource owner={request.owner} /><h5>缺少数量</h5><ResourceAmounts values={request.missing} />
          <p className="resource-identifiers">申请 {request.requestId}</p><details><summary>相关持有租约 · 显示 {request.holders.length} / {request.holderCount}</summary>{request.holders.map(lease => <LeaseRecord key={lease.leaseId} lease={lease} />)}</details></li>)}</ul>
      </ResourceSection>
      <ResourceSection title="最近循环拒绝" total={valid.rejectedCycles.total} count={valid.rejectedCycles.items.length} empty="本次快照没有保留的循环拒绝记录。">
        <ul className="resource-records">{valid.rejectedCycles.items.map(cycle => <li key={cycle.rejectedId}><b>{cycle.rejectedKind === 'RESOURCE' ? '新资源申请已拒绝' : '新依赖等待已拒绝'}</b><ResourceSource owner={cycle.owner} /><p>原有租约继续由原执行收尾，本记录不证明已释放。</p>
          <p className="resource-identifiers">拒绝 {cycle.rejectedId} · {formatTime(cycle.detectedAt)}</p><details><summary>循环关系 · 显示 {cycle.edges.length} / {cycle.edgeCount}</summary><ol className="resource-cycle-edges">{cycle.edges.map((edge, index) => <li key={index}><b>{edge.kind === 'RESOURCE' ? '等待资源' : '等待运行'}</b><ResourceSource owner={edge.owner} /><span>等待目标</span><ResourceSource owner={edge.target} />
            <p className="resource-identifiers">原等待 {edge.waitId}</p>{edge.resources.length > 0 && <p className="resource-identifiers">资源 {edge.resources.join('、')}</p>}{edge.leaseIds.length > 0 && <p className="resource-identifiers">原租约 {edge.leaseIds.join('、')}</p>}</li>)}</ol></details></li>)}</ul>
      </ResourceSection>
    </>}
    <ExternalWaitDiagnostics snapshot={validExternal} busy={externalBusy} error={externalError} connected={connected} paused={paused} />
    <ModelRequestLeaseDiagnostics snapshot={validModels} busy={modelsBusy} error={modelsError} connected={connected} paused={paused} />
    <SharedModelCapacityDiagnostics snapshot={validSharedModels} busy={sharedModelsBusy} error={sharedModelsError} connected={connected} paused={paused} />
  </section>;
}
