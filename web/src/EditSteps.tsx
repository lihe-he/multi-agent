import { ArrowDown, ArrowUp, Plus, X } from 'lucide-react';
import type { EditStep, EditStepReceipt, Route } from './types';
import { filePathError } from './ReviewFilesField';
import './edit-steps.css';

const limit = 24;
const action = { read_file: '读取', write_file: '写入' };

export function editStepsError(steps: EditStep[], route: Route | undefined, workflow: boolean, mcp: boolean) {
  if (!steps.length) return;
  if (route?.engine !== 'API') return '固定文件步骤需要 API 路由。请切回 API 或移除步骤。';
  if (workflow || mcp) return '固定文件步骤不能与版本化流程或 MCP 固定动作同时使用。';
  if (steps.length > limit) return '最多添加 24 个文件步骤。';
  const reads = new Set<string>();
  const writes = new Set<string>();
  for (const [index, { path, tool }] of steps.entries()) {
    const prefix = '第 ' + (index + 1) + ' 步';
    const problem = filePathError(path, '文件');
    if (problem) return prefix + problem;
    if (tool === 'read_file') {
      if (reads.has(path)) return prefix + '重复读取同一文件。';
      reads.add(path);
    } else {
      if (tool !== 'write_file') return prefix + '需要选择读取或写入。';
      if (!reads.has(path)) return prefix + '需要先读取该文件。';
      if (writes.has(path)) return prefix + '重复写入同一文件。';
      writes.add(path);
    }
  }
  if (steps.at(-1)?.tool !== 'write_file') return '最后一步需要写入已有文件。';
}

export function EditStepsField({ steps, onChange, error, disabled }: {
  steps: EditStep[]; onChange: (steps: EditStep[]) => void; error?: string; disabled: boolean;
}) {
  function move(index: number, direction: number) {
    const reordered = [...steps];
    const [step] = reordered.splice(index, 1);
    reordered.splice(index + direction, 0, step);
    onChange(reordered);
  }
  function change(index: number, values: Partial<EditStep>) {
    onChange(steps.map((item, i) => i === index ? { ...item, ...values } : item));
  }
  function add(tool: EditStep['tool']) {
    const path = tool === 'write_file' ? [...steps].reverse().find(item => item.tool === 'read_file'
      && !steps.some(other => other.tool === 'write_file' && other.path === item.path))?.path : '';
    onChange([...steps, { tool, path: path || '' }]);
  }
  return <fieldset className="edit-steps" disabled={disabled}>
    <legend>实施与修复的文件步骤</legend>
    <p className="form-note">可选。每轮只按此顺序读写已有文件，完成后由平台验证。</p>
    {steps.map(({ tool, path }, index) => {
      const step = '第 ' + (index + 1) + ' 步';
      return <div className="edit-step-row" role="group" aria-label={step} key={index}>
        <span>{index + 1}</span>
        <select aria-label={step + '操作'} value={tool} onChange={event => change(index, { tool: event.target.value as EditStep['tool'] })}>
          <option value="read_file">读取</option><option value="write_file">写入</option>
        </select>
        <input className="mono" value={path} required aria-label={step + '文件路径'} placeholder="项目相对路径"
          onChange={event => change(index, { path: event.target.value })} />
        <div className="edit-step-actions">
          <button type="button" className="icon-button" aria-label={'上移' + step} disabled={!index} onClick={() => move(index, -1)}><ArrowUp size={15} /></button>
          <button type="button" className="icon-button" aria-label={'下移' + step} disabled={index === steps.length - 1} onClick={() => move(index, 1)}><ArrowDown size={15} /></button>
          <button type="button" className="icon-button" aria-label={'移除' + step} onClick={() => onChange(steps.filter((_, i) => i !== index))}><X size={15} /></button>
        </div>
      </div>;
    })}
    {steps.length < limit && <div className="edit-step-actions">
      <button type="button" className="button secondary small" onClick={() => add('read_file')}><Plus size={14} />添加读取</button>
      {steps.length > 0 && <button type="button" className="button secondary small" onClick={() => add('write_file')}><Plus size={14} />添加写入</button>}
    </div>}
    {error && <p role="alert" className="form-error">{error}</p>}
  </fieldset>;
}

export function EditStepList({ steps }: { steps: EditStep[] }) {
  return <ol className="edit-step-list">{steps.map(({ tool, path }, index) => <li key={index}>{action[tool]} <code>{path}</code></li>)}</ol>;
}

export function EditReceipts({ steps, receipts }: { steps: EditStep[]; receipts?: EditStepReceipt[] }) {
  if (!Array.isArray(receipts) || receipts.length !== steps.length || !steps.every((step, index) => {
    const entry = receipts[index];
    return entry?.step === index + 1 && step.tool === entry.tool && step.path === entry.path
      && entry.fileOperationId && entry.modelRequestId && entry.toolCallId && /^[a-f0-9]{64}$/.test(entry.receiptDigest);
  })) return <p role="alert" className="form-error">文件步骤回执缺失或与完成约定不一致，请核对文件操作记录。</p>;
  return <details className="edit-receipts"><summary>文件步骤回执 · {receipts.length} 项</summary>
    <ol className="edit-step-list">{receipts.map(entry => <li key={entry.step}>{action[entry.tool]} <code>{entry.path}</code>
      <div>请求 <code>{entry.modelRequestId}</code></div><div>工具调用 <code>{entry.toolCallId}</code></div>
      <div>文件操作 <code>{entry.fileOperationId}</code></div><div>日志 SHA-256 <code>{entry.receiptDigest}</code></div>
    </li>)}</ol>
  </details>;
}
