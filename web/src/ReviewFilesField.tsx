import type { Route } from './types';
import { Field } from './ui';

const sensitiveNames = new Set(['.git', '.codex', '.claude', '.ssh', '.aws', '.env', 'credentials', 'auth.json', 'id_rsa', 'id_ed25519']);

function sensitiveSegment(segment: string) {
  const name = segment.toLowerCase();
  return sensitiveNames.has(name) || (name.startsWith('.env.') && !name.endsWith('example'))
    || name.endsWith('.pem') || name.endsWith('.key');
}

export function filePathError(path: string, label: string): string | undefined {
  if (!path) return '请填写项目内的相对文件路径。';
  if (path.length > 300) return '单个' + label + '路径不能超过 300 个字符。';
  if (/[\u0000-\u001f\u007f-\u009f]/.test(path)) return label + '路径不能包含控制字符。';
  if (path !== path.trim()) return label + '路径首尾不能有空白。';
  const segments = path.split('/');
  if (/[\\:*?]/.test(path) || segments.some(segment => !segment || segment === '.' || segment === '..')) {
    return '请填写项目内的相对文件路径，不支持绝对路径、目录跳转或通配符。';
  }
  if (segments.some(sensitiveSegment)) return label + '清单不能包含敏感文件或目录。';
}

export function parseReviewFiles(value: string, route?: Route): { paths: string[]; error?: string } {
  const paths = value.split(/\r?\n/).filter(Boolean);
  if (paths.length && route?.engine !== 'API') {
    return { paths, error: '只有 API 路由支持核验文件读取证据。已输入的路径会保留，请清空清单或切回 API 路由。' };
  }
  if (paths.length > 12) return { paths, error: '独立审查必读文件最多填写 12 项。' };

  const unique = new Set<string>();
  for (const path of paths) {
    const error = filePathError(path, '审查文件');
    if (error) return { paths, error };
    if (unique.has(path)) return { paths, error: `审查文件路径重复，请移除多余的 ${path}。` };
    unique.add(path);
  }

  return { paths };
}

export function ReviewFilesField({ value, onChange, error }: {
  value: string; onChange: (value: string) => void; error?: string;
}) {
  return <>
    <Field label="独立审查必读文件" hint="可选，仅适用于 API 路由。每行一个项目内相对文件路径，最多 12 项。">
      <textarea rows={3} className="mono" value={value} aria-invalid={!!error}
        onChange={event => onChange(event.target.value)} placeholder={'docs/requirements.md\nsrc/service.ts\nverify.mjs'} />
    </Field>
    {error && <p role="alert" className="form-error">{error}</p>}
  </>;
}
