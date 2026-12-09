import type { SharedModelCapacitySnapshot, SharedModelReservation } from './shared-model-capacity';
import { formatTime } from './ui';

function SharedReservationFacts({ item, localDataIdentity }: { item: SharedModelReservation; localDataIdentity: string }) {
  const local = item.dataIdentity === localDataIdentity;
  const status = item.state === 'PREPARED' ? 'PREPARED · 已预留，尚未绑定模型请求' : item.state === 'UNKNOWN' ? 'UNKNOWN · 远端结果未知，原容量保留' : 'HELD · 原请求持有容量';
  return <li><b>{status}</b><p>{local ? '本数据目录' : '其他数据目录'} · 记录版本 {item.version} · 本地事实版本 {item.localVersion}</p>
    <dl className="resource-identifiers"><dt>模型请求</dt><dd>{item.modelRequestId || '尚未绑定，不代表已经发送 HTTP'}</dd><dt>原远端租约</dt><dd>{item.leaseId}</dd>
      <dt>原申请</dt><dd>{item.requestId}</dd><dt>原路由</dt><dd>{item.routeId}</dd><dt>路由版本</dt><dd>{item.routeVersion}</dd>
      <dt>原核心会话</dt><dd>{item.ownerCoreSessionId}</dd><dt>数据目录摘要</dt><dd>{item.dataIdentity}</dd><dt>服务容量键</dt><dd>{item.capacityKey}</dd></dl>
    <details><summary>原执行与授予</summary><dl className="resource-identifiers"><dt>任务</dt><dd>{item.remoteLease.owner.taskId}</dd><dt>Agent 运行</dt><dd>{item.remoteLease.owner.agentRunId}</dd>
      <dt>根尝试</dt><dd>{item.remoteLease.owner.taskExecutionId}</dd><dt>授予时操作</dt><dd>{item.remoteLease.owner.operationId || '申请时尚未记录操作'}</dd>
      <dt>主体</dt><dd>{item.remoteLease.owner.ownerId}</dd><dt>原授予序号</dt><dd>{item.remoteLease.sequence}</dd><dt>授予时间</dt><dd>{formatTime(item.remoteLease.grantedAt)}</dd>
      <dt>创建时间</dt><dd>{formatTime(item.createdAt)}</dd><dt>更新时间</dt><dd>{formatTime(item.updatedAt)}</dd></dl></details>
    <p className="resource-diagnostic-note">{local ? '本目录的 UNKNOWN 请沿原任务逐项核对；本页只读，不释放预约。' : '请回到原数据目录，在原任务中核对未决请求；当前目录不能解除其他目录的容量。'}</p>
  </li>;
}

export function SharedModelCapacityDiagnostics({ snapshot, busy, error, connected, paused }: {
  snapshot: SharedModelCapacitySnapshot | null; busy: boolean; error: string; connected: boolean; paused: boolean;
}) {
  const valid = connected && !paused ? snapshot : null;
  return <section className="shared-model-capacity-diagnostics" aria-label="同机共享模型容量"><h3>同机共享模型容量</h3>
    <p className="resource-diagnostic-note">使用同一共享账本的数据目录共同遵守模型容量与服务桶上限。本地资源快照和共享账本各自约束准入，两处占用不相加。</p>
    {busy && <p role="status" className="resource-diagnostic-note">正在读取同机共享模型容量…</p>}
    {error && <p role="alert" className="form-error">{error}</p>}
    {!connected && <p role="status" className="resource-diagnostic-note">连接未确认，同机共享模型容量诊断已清除。</p>}
    {connected && paused && <p role="status" className="resource-diagnostic-note">页面已暂停，同机共享模型容量诊断已清除。</p>}
    {connected && !paused && !busy && !error && !valid && <p className="resource-diagnostic-note">请刷新读取本次共享容量；当前没有可用诊断。</p>}
    {valid && <>
      <p className="resource-diagnostic-note">共享账本采样 · {formatTime(valid.capturedAt)}。当前核心会话 {valid.coreSessionId}。</p>
      <section className="resource-capacities" aria-label="共享模型容量上限"><div><span>同机共享模型</span><strong>{valid.usedModel} / {valid.modelCapacity}</strong><small>已保留预约 / 容量</small></div>
        <div><span>每个服务桶</span><strong>{valid.serviceCapacity}</strong><small>同一 API 端点与模型的预约上限</small></div></section>
      <details><summary>共享账本与本目录身份</summary><dl className="resource-identifiers"><dt>账本</dt><dd>{valid.ledgerId}</dd><dt>本目录摘要</dt><dd>{valid.localDataIdentity}</dd></dl></details>
      <section className="resource-diagnostic-group" aria-label="共享未释放预约"><header><h4>共享未释放预约</h4><span>显示 {valid.returned} / {valid.total}</span></header>
        {valid.hasMore && <p className="form-note">仍有共享预约未返回，当前列表不能作为全部容量空闲的依据。</p>}
        {valid.returned ? <ul className="resource-records">{valid.items.map(item => <SharedReservationFacts key={item.leaseId} item={item} localDataIdentity={valid.localDataIdentity} />)}</ul>
          : <p className="resource-empty">本次共享账本未返回未释放预约；不证明供应商已停止执行或费用已结清。</p>}
      </section>
    </>}
  </section>;
}
