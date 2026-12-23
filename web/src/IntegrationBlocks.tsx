export type ChangedPath = {
  path: string; beforeExists: boolean; afterExists: boolean;
  beforeSha256?: string; afterSha256?: string; beforeExecutable?: boolean; afterExecutable?: boolean;
};
export type BlockChoice = { path: string; ids: string[] };
export type PartialFile = ChangedPath & { selectedBlockIds: string[]; completeAfterSha256: string; beforeBlob: string; afterBlob: string };
export type BlockSelection = { selectedBlocks?: BlockChoice[]; partialFiles?: PartialFile[] };
type CodeBlock = { id: string; oldStart: number; oldCount: number; newStart: number; newCount: number };
export type FileContent = { exists: boolean; sha256: string; bytes: number; format: 'UTF8_TEXT' | 'BINARY' | 'TOO_LARGE' | 'ABSENT'; text?: string };
export type FilePreview = { candidateId: string; path: string; before: FileContent; after: FileContent; blockStatus?: string; blocks?: CodeBlock[] };
export const blockProtocol = 'TEXT_BLOCKS_V1';
export function isDigest(value: unknown): value is string { return typeof value === 'string' && /^[0-9a-f]{64}$/.test(value); }

function sameIds(ids: string[], expected: string[]) {
  return Array.isArray(ids) && ids.length === expected.length && new Set(ids).size === ids.length
    && ids.every(id => isDigest(id) && expected.includes(id));
}

export function sameBlocks(actual: BlockChoice[] | undefined, expected: BlockChoice[]) {
  if (actual === undefined) return !expected.length;
  return Array.isArray(actual) && actual.length === expected.length && new Set(actual.map(choice => choice?.path)).size === actual.length
    && actual.every(choice => !!choice && expected.some(item => item.path === choice.path && sameIds(choice.ids, item.ids)));
}

export function validBlockSelection(value: BlockSelection, paths: string[], changes: ChangedPath[]) {
  const { selectedBlocks: blocks, partialFiles: files } = value;
  if (!Array.isArray(blocks) || !Array.isArray(files) || blocks.length !== files.length || blocks.length > paths.length
    || new Set(blocks.map(choice => choice?.path)).size !== blocks.length) return false;
  let count = 0;
  for (const choice of blocks) {
    if (!choice || !paths.includes(choice.path) || !Array.isArray(choice.ids) || !choice.ids.length || choice.ids.length >= 128) return false;
    count += choice.ids.length;
    const whole = changes.find(item => item.path === choice.path), partial = files.find(item => item?.path === choice.path);
    if (count > 256 || new Set(choice.ids).size !== choice.ids.length || !whole?.beforeExists || !whole.afterExists || !partial
      || !partial.beforeExists || !partial.afterExists || !sameIds(partial.selectedBlockIds, choice.ids)
      || !isDigest(partial.beforeSha256) || !isDigest(partial.afterSha256) || !isDigest(partial.completeAfterSha256)
      || partial.beforeSha256 !== whole.beforeSha256 || partial.completeAfterSha256 !== whole.afterSha256
      || partial.beforeBlob !== partial.beforeSha256 || partial.afterBlob !== partial.afterSha256
      || partial.afterSha256 === partial.beforeSha256 || partial.afterSha256 === partial.completeAfterSha256
      || whole.beforeExecutable !== whole.afterExecutable || partial.beforeExecutable !== whole.beforeExecutable
      || partial.afterExecutable !== whole.afterExecutable) return false;
  }
  return true;
}

function lines(text = '') { return text ? text.split(/(?<=\n)/).filter(line => line.length > 0) : []; }

async function sha256(text: string) {
  const bytes = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(text));
  return Array.from(new Uint8Array(bytes), value => value.toString(16).padStart(2, '0')).join('');
}

// 检查区间之间的原文、行尾和完整文件摘要，防止用户勾选与预览内容无关的编号。
export async function validFileBlocks(file: FilePreview, change: ChangedPath, selection?: BlockChoice) {
  const blocks = file.blocks;
  if (!Array.isArray(blocks) || file.before.sha256 !== change.beforeSha256 || file.after.sha256 !== change.afterSha256
    || file.before.exists !== change.beforeExists || file.after.exists !== change.afterExists) return false;
  if (file.blockStatus !== 'AVAILABLE') return !selection && blocks.length === 0
    && ['SINGLE_BLOCK', 'LIMIT', 'WHOLE_FILE_ONLY', 'UNSUPPORTED'].includes(file.blockStatus ?? '');
  if (file.before.format !== 'UTF8_TEXT' || file.after.format !== 'UTF8_TEXT' || change.beforeExecutable !== change.afterExecutable
    || blocks.length < 2 || blocks.length > 128 || new Set(blocks.map(block => block?.id)).size !== blocks.length
    || selection && (selection.ids.length >= blocks.length || !selection.ids.every(id => blocks.some(block => block?.id === id)))) return false;
  const before = lines(file.before.text), after = lines(file.after.text);
  const prefix = [blockProtocol, file.candidateId, file.path, file.before.sha256, file.after.sha256].join('\0');
  let oldCursor = 0, newCursor = 0;
  for (const block of blocks) {
    if (!block || !isDigest(block.id) || ![block.oldStart, block.oldCount, block.newStart, block.newCount].every(Number.isSafeInteger)) return false;
    const oldStart = block.oldStart - 1, newStart = block.newStart - 1;
    const oldEnd = oldStart + block.oldCount, newEnd = newStart + block.newCount;
    if (oldStart < oldCursor || newStart < newCursor || oldStart - oldCursor !== newStart - newCursor
      || block.oldCount < 0 || block.newCount < 0 || oldEnd > before.length || newEnd > after.length
      || before.slice(oldCursor, oldStart).join('') !== after.slice(newCursor, newStart).join('')
      || before.slice(oldStart, oldEnd).join('') === after.slice(newStart, newEnd).join('')) return false;
    oldCursor = oldEnd;
    newCursor = newEnd;
  }
  if (before.slice(oldCursor).join('') !== after.slice(newCursor).join('')) return false;
  const digests = await Promise.all([sha256(file.before.text!), sha256(file.after.text!), ...blocks.map(block =>
    sha256(prefix + '\0' + [block.oldStart, block.oldStart + block.oldCount, block.newStart, block.newStart + block.newCount].join(',')))]);
  return digests[0] === file.before.sha256 && digests[1] === file.after.sha256 && blocks.every((block, index) => digests[index + 2] === block.id);
}

export function IntegrationBlocks({ file, chosen, enabled, onChange }: {
  file: FilePreview; chosen?: string[]; enabled: boolean; onChange: (ids: string[]) => void;
}) {
  if (!file.blocks?.length) return file.blockStatus === 'LIMIT' || file.blockStatus === 'UNSUPPORTED'
    ? <p className="muted-text">无法完整拆分差异，可按整个文件采纳。</p> : null;
  const before = lines(file.before.text), after = lines(file.after.text);
  const all = file.blocks.map(block => block.id), selected = chosen ?? all;
  return <section className="integration-blocks" aria-label="选择代码块">
    <div className="integration-block-actions">
      <h5>已选 {selected.length} / {all.length} 个代码块</h5>
      <button className="text-button" disabled={!enabled || selected.length === all.length} onClick={() => onChange(all)}>全选</button>
      <button className="text-button" disabled={!enabled || !selected.length} onClick={() => onChange([])}>清空</button>
    </div>
    {file.blocks.map((block, index) => {
      const oldText = before.slice(block.oldStart - 1, block.oldStart - 1 + block.oldCount).join('');
      const newText = after.slice(block.newStart - 1, block.newStart - 1 + block.newCount).join('');
      const checked = selected.includes(block.id);
      return <div className="integration-block" key={block.id}>
        <label><input type="checkbox" disabled={!enabled} checked={checked} aria-label={`代码块 ${index + 1} · 原第 ${block.oldStart} 行`}
          onChange={() => onChange(checked ? selected.filter(id => id !== block.id) : [...selected, block.id])} />
          第 {block.oldStart} 行 <span>−{block.oldCount} / +{block.newCount}</span>
        </label>
        <div className="integration-block-diff" tabIndex={0} aria-label={`代码块 ${index + 1} 差异`}>
          {oldText && <BlockLines text={oldText} added={false} />}
          {newText && <BlockLines text={newText} added />}
        </div>
      </div>;
    })}
  </section>;
}

function BlockLines({ text, added }: { text: string; added: boolean }) {
  return <pre className={added ? 'diff-add' : 'diff-remove'}>{lines(text).map(line => (added ? '+ ' : '− ') + line).join('')}
    {!text.endsWith('\n') && <small> 末尾无换行</small>}</pre>;
}
