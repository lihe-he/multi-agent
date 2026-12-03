import type { RetrievalReference, RetrievalSelectionItem, RetrievalSourceKind } from './types';

export const selectionLimit = 8;
export const retrievalSourceLabels: Record<RetrievalSourceKind, string> = {
  PROJECT_FILES: '项目文件', PROJECT_MEMORY: '项目记忆', SESSION_MESSAGES: '会话记录',
};

export interface RetrievalTaskDraft {
  projectId: string;
  references: RetrievalReference[];
  signal: AbortSignal;
  reject: (message: string) => void;
}

export function retrievalLocator(kind: RetrievalSourceKind, loc: RetrievalSelectionItem['location']) {
  switch (kind) {
    case 'PROJECT_FILES': return `${loc.relativePath ?? '未提供路径'}${loc.line === undefined ? '' : ` · 第 ${loc.line} 行`}`;
    case 'PROJECT_MEMORY': return `${loc.memoryId ?? '未提供记忆编号'}${loc.memoryVersion === undefined ? '' : ` · v${loc.memoryVersion}`}`;
    case 'SESSION_MESSAGES': return `${loc.sessionId ?? '未提供会话编号'} · ${loc.sequence === undefined ? '消息' : `消息 #${loc.sequence}`} · ${loc.messageId ?? '未提供消息编号'}`;
  }
}

export function RetrievalSelectionList({ items }: { items: RetrievalSelectionItem[] }) {
  return <ol className="retrieval-reference-list">{items.map(item => <li key={JSON.stringify([item.queryId, item.candidateId])}>
    <strong>{retrievalSourceLabels[item.sourceKind]}</strong> · {retrievalLocator(item.sourceKind, item.location)}
    <details><summary>版本与摘要</summary><dl>
      {[['查询编号', item.queryId], ['候选编号', item.candidateId], ['快照编号', item.snapshotId], ['来源版本摘要', item.sourceView], ['内容版本', item.contentVersion], ['内容摘要', item.contentDigest], ['摘录摘要', item.excerptDigest]].map(([label, value]) =>
        <div key={label}><dt>{label}</dt><dd><code>{value}</code></dd></div>)}
    </dl></details>
  </li>)}</ol>;
}
