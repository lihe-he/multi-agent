'use strict';

/*
 * Private, one-request TypeScript worker protocol; it does not publish an index.
 * The supervisor owns runtime/library provenance, OS isolation, permissions,
 * immutable capture, cancellation and the publication-time identity recheck.
 * A VM removes ambient Node facilities from a pinned, trusted compiler. It is
 * not a security boundary for evaluating arbitrary JavaScript. Project sources
 * are parsed/type-checked only; emit, project scripts and plugins are absent.
 * CLI: --typescript <trusted absolute asset> --sha256 <independent pin>
 *      --library-sha256 <independently trusted library manifest pin>.
 * Stdin v1: requestId/snapshotId/generationId, scope completeness assertions,
 * files[{sourceId,path,kind:SOURCE|LIB,version,sha256,content}], effective
 * options, libraryManifestSha256 and one query. Library manifests are sorted
 * by path and hash canonical [{path,sha256,byteLength}] records. Root supplies
 * already authorized captures; their self-consistency is not authorization.
 * Results preserve engine groups and 0-based, end-exclusive UTF-16 ranges.
 * Stdin v2 is explicit: UUID snapshotId, independently recomputed analysisViewId,
 * captureCoverage, and SOURCE/RESOLUTION_METADATA/LIB captures. Package metadata
 * is resolver input only. V1 keeps its original wire shape and semantics.
 */
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const { createHash } = require('node:crypto');
const { TextDecoder } = require('node:util');

const ROOT = '/__workbench__/';
const LIB_ROOT = '/__workbench_lib__/';
const HASH = /^[a-f0-9]{64}$/;
const UUID = /^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$/;
const ID = /^[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}$/;
const CAPS = Object.freeze({ stdin: 32 * 1024 * 1024, engine: 16 * 1024 * 1024,
  files: 10_000, file: 2 * 1024 * 1024, sourceBytes: 16 * 1024 * 1024,
  output: 1024 * 1024, results: 500, diagnostics: 256, timeoutMs: 30_000 });

class WorkerError extends Error {
  constructor(code, status = 'INVALID_REQUEST') { super(code); this.code = code; this.status = status; }
}
const fail = (code, status) => { throw new WorkerError(code, status); };
const digest = bytes => createHash('sha256').update(bytes).digest('hex');
const own = (object, key) => Object.prototype.hasOwnProperty.call(object, key);
function record(value, allowed, required = allowed) {
  if (!value || typeof value !== 'object' || Array.isArray(value)) fail('OBJECT_REQUIRED');
  if (Object.keys(value).some(key => !allowed.includes(key)) || required.some(key => !own(value, key))) fail('UNKNOWN_OR_MISSING_FIELD');
}
function integer(value, minimum, maximum) {
  if (!Number.isSafeInteger(value) || value < minimum || value > maximum) fail('INTEGER_OUT_OF_RANGE');
  return value;
}
function text(value, maximum, allowEmpty = false) {
  if (typeof value !== 'string' || value.length > maximum || (!allowEmpty && !value.length)) fail('INVALID_STRING');
  for (let i = 0; i < value.length; i++) {
    const unit = value.charCodeAt(i);
    if (unit >= 0xd800 && unit <= 0xdbff) {
      const next = value.charCodeAt(++i);
      if (!(next >= 0xdc00 && next <= 0xdfff)) fail('INVALID_UNICODE');
    } else if (unit >= 0xdc00 && unit <= 0xdfff) fail('INVALID_UNICODE');
  }
  return value;
}
function identifier(value) { if (typeof value !== 'string' || !ID.test(value)) fail('INVALID_ID'); return value; }
function hash(value) { if (typeof value !== 'string' || !HASH.test(value)) fail('INVALID_HASH'); return value; }
function relative(value, star = false) {
  text(value, 1024);
  if (value.includes('\\') || value.includes(':') || /[\u0000-\u001f\u007f]/.test(value) || value.startsWith('/') || value.endsWith('/') || value.includes('//')) fail('INVALID_PATH');
  if (value.split('/').some(part => part === '.' || part === '..' || !part)) fail('INVALID_PATH');
  if ((!star && value.includes('*')) || (star && value.split('*').length > 2) || /[?<>|"#]/.test(value)) fail('INVALID_PATH');
  return value;
}
function canonical(value) {
  if (Array.isArray(value)) return '[' + value.map(canonical).join(',') + ']';
  if (value && typeof value === 'object') return '{' + Object.keys(value).sort().map(key => JSON.stringify(key) + ':' + canonical(value[key])).join(',') + '}';
  return JSON.stringify(value);
}
function diagnosticText(value) {
  let result = '';
  for (let i = 0; i < value.length && result.length < 2048; i++) {
    const unit = value.charCodeAt(i);
    if (unit >= 0xd800 && unit <= 0xdbff) {
      const next = value.charCodeAt(i + 1);
      if (next >= 0xdc00 && next <= 0xdfff) { if (result.length > 2046) break; result += value[i] + value[++i]; }
      else result += '\ufffd';
    } else result += unit >= 0xdc00 && unit <= 0xdfff ? '\ufffd' : value[i];
  }
  return result;
}

// JSON.parse alone silently accepts duplicate decoded member names.
function parseJson(input) {
  let cursor = 0;
  const whitespace = () => { while (cursor < input.length && /[\x20\x09\x0a\x0d]/.test(input[cursor])) cursor++; };
  function string() {
    const start = cursor++;
    let escaped = false;
    while (cursor < input.length) {
      const unit = input.charCodeAt(cursor++);
      if (!escaped && unit === 34) {
        try { return text(JSON.parse(input.slice(start, cursor)), CAPS.stdin, true); }
        catch (error) { if (error instanceof WorkerError) throw error; fail('INVALID_JSON'); }
      }
      if (!escaped && unit < 32) fail('INVALID_JSON');
      if (!escaped && unit === 92) escaped = true; else escaped = false;
    }
    fail('INVALID_JSON');
  }
  function value(depth) {
    if (depth > 32) fail('JSON_DEPTH_EXCEEDED');
    whitespace();
    if (input[cursor] === '"') return string();
    if (input[cursor] === '{') {
      cursor++; whitespace();
      const result = Object.create(null);
      if (input[cursor] === '}') { cursor++; return result; }
      for (;;) {
        if (input[cursor] !== '"') fail('INVALID_JSON');
        const key = string();
        if (own(result, key)) fail('DUPLICATE_JSON_MEMBER');
        whitespace(); if (input[cursor++] !== ':') fail('INVALID_JSON');
        result[key] = value(depth + 1); whitespace();
        const separator = input[cursor++];
        if (separator === '}') return result;
        if (separator !== ',') fail('INVALID_JSON');
        whitespace();
      }
    }
    if (input[cursor] === '[') {
      cursor++; whitespace(); const result = [];
      if (input[cursor] === ']') { cursor++; return result; }
      for (;;) {
        result.push(value(depth + 1)); whitespace();
        const separator = input[cursor++];
        if (separator === ']') return result;
        if (separator !== ',') fail('INVALID_JSON');
      }
    }
    for (const [literal, result] of [['true', true], ['false', false], ['null', null]]) {
      if (input.startsWith(literal, cursor)) { cursor += literal.length; return result; }
    }
    const number = /^-?(?:0|[1-9][0-9]*)(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?/.exec(input.slice(cursor));
    if (number) {
      cursor += number[0].length;
      const result = Number(number[0]);
      if (!Number.isSafeInteger(result)) fail('UNSAFE_JSON_NUMBER');
      return result;
    }
    fail('INVALID_JSON');
  }
  const result = value(0); whitespace();
  if (cursor !== input.length) fail('TRAILING_JSON_CONTENT');
  return result;
}

function validate(input) {
  if (input?.schemaVersion !== 1 && input?.schemaVersion !== 2) fail('UNSUPPORTED_PROTOCOL');
  const v2 = input.schemaVersion === 2;
  const fields = ['schemaVersion', 'requestId', 'snapshotId', 'generationId', 'libraryManifestSha256', 'files', 'options', 'query'];
  fields.push(...(v2 ? ['analysisViewId', 'captureCoverage'] : ['scope']));
  record(input, [...fields, 'timeoutMs'], fields);
  identifier(input.requestId); identifier(input.generationId);
  if (typeof input.snapshotId !== 'string' || !(v2 ? UUID : /^sha256:[a-f0-9]{64}$/).test(input.snapshotId)) fail('INVALID_SNAPSHOT_ID');
  if (v2 && (typeof input.analysisViewId !== 'string' || !/^sha256:[a-f0-9]{64}$/.test(input.analysisViewId))) fail('INVALID_ANALYSIS_VIEW_ID');
  hash(input.libraryManifestSha256);
  if (!v2) {
    record(input.scope, ['sourceSetDeclaredComplete', 'dependencyClosureComplete']);
    if (Object.values(input.scope).some(value => typeof value !== 'boolean')) fail('INVALID_SCOPE_COMPLETENESS');
  }
  if (!Array.isArray(input.files)) fail('FILES_ARRAY_REQUIRED');
  if (input.files.length > CAPS.files) fail('FILE_COUNT_LIMIT', 'LIMIT_REACHED');
  const ids = new Set(), paths = new Set(), foldedPaths = new Set(), files = new Map();
  let totalBytes = 0;
  for (const file of input.files) {
    record(file, ['sourceId', 'path', 'kind', 'version', 'sha256', 'content', ...(v2 ? ['namespace'] : [])]);
    identifier(file.sourceId); identifier(file.version); hash(file.sha256); relative(file.path);
    if (v2 && file.version !== 'sha256:' + file.sha256) fail('CONTENT_VERSION_MISMATCH');
    if (v2 && !((file.namespace === 'PROJECT' && ['SOURCE', 'RESOLUTION_METADATA'].includes(file.kind))
      || (file.namespace === 'LIB' && file.kind === 'LIB'))) fail('INVALID_NAMESPACE_ROLE');
    if (v2 && file.path.split('/').some(component => component.toLowerCase() === '.git' || !component.trim())) fail('INVALID_PATH');
    if (!(v2 ? ['SOURCE', 'RESOLUTION_METADATA', 'LIB'] : ['SOURCE', 'LIB']).includes(file.kind)) fail('INVALID_FILE_KIND');
    if (file.kind === 'LIB' ? !/^lib\.[a-z0-9.]+\.d\.ts$/.test(file.path)
      : file.kind === 'RESOLUTION_METADATA' ? path.posix.basename(file.path) !== 'package.json' : !/\.(?:ts|tsx)$/.test(file.path)) fail('UNSUPPORTED_SOURCE_PATH');
    text(file.content, CAPS.stdin, true);
    const bytes = Buffer.byteLength(file.content, 'utf8');
    if (bytes > CAPS.file || (totalBytes += bytes) > CAPS.sourceBytes) fail('SOURCE_BYTE_LIMIT', 'LIMIT_REACHED');
    if (digest(Buffer.from(file.content, 'utf8')) !== file.sha256) fail('SOURCE_HASH_MISMATCH');
    if (file.kind === 'RESOLUTION_METADATA') {
      const metadata = parseJson(file.content);
      if (!metadata || typeof metadata !== 'object' || Array.isArray(metadata)) fail('INVALID_RESOLUTION_METADATA');
    }
    const virtual = (file.kind === 'LIB' ? LIB_ROOT : ROOT) + file.path;
    if (ids.has(file.sourceId) || paths.has(virtual) || foldedPaths.has(virtual.toLowerCase())) fail('DUPLICATE_SOURCE_OR_PATH');
    ids.add(file.sourceId); paths.add(virtual); foldedPaths.add(virtual.toLowerCase());
    const starts = [0], ends = [];
    for (let i = 0; i < file.content.length; i++) {
      const unit = file.content.charCodeAt(i);
      if (unit === 13 || unit === 10 || unit === 0x2028 || unit === 0x2029) {
        ends.push(i);
        if (unit === 13 && file.content.charCodeAt(i + 1) === 10) i++;
        starts.push(i + 1);
      }
    }
    ends.push(file.content.length);
    files.set(virtual, { ...file, virtual, bytes, starts, ends });
  }
  const libraries = [...files.values()].filter(file => file.kind === 'LIB').sort((a, b) => a.path < b.path ? -1 : a.path > b.path ? 1 : 0)
    .map(file => ({ path: file.path, sha256: file.sha256, byteLength: file.bytes }));
  if (digest(Buffer.from(canonical(libraries))) !== input.libraryManifestSha256) fail('LIBRARY_MANIFEST_MISMATCH');
  validateOptions(input.options);
  if (v2) {
    validateCaptureCoverage(input.captureCoverage, files.size);
    const view = { schemaVersion: 2, snapshotId: input.snapshotId, libraryManifestSha256: input.libraryManifestSha256,
      files: [...files.values()].map(file => ({ sourceId: file.sourceId, namespace: file.namespace, path: file.path, role: file.kind, contentVersion: file.version,
        sha256: file.sha256, byteLength: file.bytes })).sort((a, b) => a.namespace < b.namespace ? -1 : a.namespace > b.namespace ? 1 : a.path < b.path ? -1 : a.path > b.path ? 1 : 0),
      options: input.options, captureCoverage: input.captureCoverage };
    if ('sha256:' + digest(Buffer.from(canonical(view))) !== input.analysisViewId) fail('ANALYSIS_VIEW_ID_MISMATCH');
  }
  record(input.query, ['operation', 'name', 'path', 'position', 'includeDeclaration', 'limit'], ['operation', 'limit']);
  if (!['symbols', 'definition', 'references'].includes(input.query.operation)) fail('UNSUPPORTED_OPERATION');
  integer(input.query.limit, 1, CAPS.results);
  if (input.query.operation === 'symbols') {
    text(input.query.name, 256);
    if (own(input.query, 'path') || own(input.query, 'position') || own(input.query, 'includeDeclaration')) fail('INVALID_SYMBOL_QUERY');
  } else {
    if (own(input.query, 'name')) fail('INVALID_POSITION_QUERY');
    relative(input.query.path);
    record(input.query.position, ['line', 'character']);
    const file = files.get(ROOT + input.query.path);
    if (!file || file.kind !== 'SOURCE') fail('POSITION_SOURCE_NOT_CAPTURED');
    positionOffset(file, input.query.position);
    if (input.query.operation === 'references') {
      if (typeof input.query.includeDeclaration !== 'boolean') fail('INCLUDE_DECLARATION_REQUIRED');
    } else if (own(input.query, 'includeDeclaration')) fail('INVALID_DEFINITION_QUERY');
  }
  const timeoutMs = own(input, 'timeoutMs') ? integer(input.timeoutMs, 1, CAPS.timeoutMs) : 15_000;
  const scope = v2 ? { sourceSetDeclaredComplete: input.captureCoverage.enumerationComplete && input.captureCoverage.sourceSetComplete,
    dependencyClosureComplete: input.captureCoverage.enumerationComplete && input.captureCoverage.dependencyClosureComplete } : input.scope;
  return { input, files, timeoutMs, libraries, v2, scope };
}

// The DB manifest validator remains responsible for omitted-record/lookup binding.
// Here we bind the exact supplied capture summary to the view and never upgrade it.
function validateCaptureCoverage(value, capturedCount) {
  record(value, ['schemaVersion', 'status', 'universe', 'scopeDigest', 'candidateCount', 'capturedCount', 'omissionCount',
    'enumerationComplete', 'sourceSetComplete', 'dependencyClosureComplete', 'gaps']);
  if (value.schemaVersion !== 1 || !['COMPLETE', 'PARTIAL'].includes(value.status) || value.universe !== 'EFFECTIVE_AUTHORIZED_SCOPE') fail('INVALID_CAPTURE_COVERAGE');
  hash(value.scopeDigest);
  for (const name of ['enumerationComplete', 'sourceSetComplete', 'dependencyClosureComplete']) if (typeof value[name] !== 'boolean') fail('INVALID_CAPTURE_COVERAGE');
  integer(value.candidateCount, 0, CAPS.files); integer(value.capturedCount, 0, CAPS.files); integer(value.omissionCount, 0, 2 * CAPS.files);
  if (value.capturedCount !== capturedCount || value.candidateCount < capturedCount || !Array.isArray(value.gaps) || value.gaps.length > CAPS.files) fail('INVALID_CAPTURE_COVERAGE');
  const omitted = value.candidateCount - capturedCount;
  if (value.omissionCount !== omitted + value.gaps.length) fail('INVALID_CAPTURE_COVERAGE');
  let sourceGap = false, closureGap = false;
  const seen = new Set();
  for (const gap of value.gaps) {
    record(gap, ['path', 'reason', 'impact']); relative(gap.path);
    if (gap.path.split('/').some(component => component.toLowerCase() === '.git' || !component.trim())) fail('INVALID_PATH');
    if (!['DIRECTORY_UNREADABLE', 'ENUMERATION_FAILED', 'FILE_LIMIT', 'BYTE_LIMIT', 'UNSUPPORTED_FILE_TYPE', 'EXCLUDED_SENSITIVE',
      'CHANGED_DURING_CAPTURE', 'SYMLINK_OR_REPARSE', 'SPECIAL_FILE', 'UNSUPPORTED_ENCODING', 'UNREADABLE', 'PATH_COLLISION', 'DEPENDENCY_CLOSURE_UNPROVEN'].includes(gap.reason)
      || !['SOURCE_SET', 'DEPENDENCY_CLOSURE', 'BOTH'].includes(gap.impact)) fail('INVALID_CAPTURE_COVERAGE');
    if (gap.reason === 'DEPENDENCY_CLOSURE_UNPROVEN' && (gap.path !== 'capture-policy' || gap.impact !== 'DEPENDENCY_CLOSURE')) fail('INVALID_CAPTURE_COVERAGE');
    const key = canonical([gap.path.toLowerCase(), gap.reason, gap.impact]);
    if (seen.has(key)) fail('INVALID_CAPTURE_COVERAGE'); seen.add(key);
    sourceGap ||= gap.impact !== 'DEPENDENCY_CLOSURE'; closureGap ||= gap.impact !== 'SOURCE_SET';
  }
  if ((!value.enumerationComplete && (value.sourceSetComplete || value.dependencyClosureComplete))
    || (sourceGap && value.sourceSetComplete) || ((closureGap || omitted) && value.dependencyClosureComplete)) fail('INVALID_CAPTURE_COVERAGE');
  const complete = value.enumerationComplete && value.sourceSetComplete && value.dependencyClosureComplete && !omitted && !value.gaps.length;
  if ((value.status === 'COMPLETE') !== complete) fail('INVALID_CAPTURE_COVERAGE');
}

function validateOptions(options) {
  record(options, ['target', 'module', 'moduleResolution', 'jsx', 'strict', 'esModuleInterop', 'allowSyntheticDefaultImports', 'baseUrl', 'paths', 'lib', 'jsxImportSource'],
    ['target', 'module', 'moduleResolution', 'jsx', 'strict']);
  for (const [key, values] of Object.entries({ target: ['ES2020', 'ES2022', 'ESNext'], module: ['ESNext', 'CommonJS', 'NodeNext'],
    moduleResolution: ['Bundler', 'Node10', 'NodeNext'], jsx: ['Preserve', 'React', 'ReactJSX', 'ReactJSXDev', 'ReactNative'] })) {
    if (!values.includes(options[key])) fail('UNSUPPORTED_COMPILER_OPTION');
  }
  for (const key of ['strict', 'esModuleInterop', 'allowSyntheticDefaultImports']) {
    if (own(options, key) && typeof options[key] !== 'boolean') fail('INVALID_COMPILER_OPTION');
  }
  if (own(options, 'baseUrl') && options.baseUrl !== '.') relative(options.baseUrl);
  if (own(options, 'jsxImportSource')) relative(options.jsxImportSource);
  if (own(options, 'paths')) {
    if (!options.paths || typeof options.paths !== 'object' || Array.isArray(options.paths)) fail('INVALID_PATH_MAPPINGS');
    if (!own(options, 'baseUrl') || Object.keys(options.paths).length > 100) fail('INVALID_PATH_MAPPINGS');
    for (const [key, targets] of Object.entries(options.paths)) {
      relative(key, true);
      if (!Array.isArray(targets) || !targets.length || targets.length > 10) fail('INVALID_PATH_MAPPINGS');
      for (const target of targets) relative(target, true);
    }
  }
  if (own(options, 'lib') && (!Array.isArray(options.lib) || options.lib.length > 128 || options.lib.some(name => typeof name !== 'string' || !/^lib\.[a-z0-9.]+\.d\.ts$/.test(name)))) fail('INVALID_LIBRARY_OPTIONS');
}

function splitSurrogate(content, offset) {
  const before = content.charCodeAt(offset - 1), after = content.charCodeAt(offset);
  return before >= 0xd800 && before <= 0xdbff && after >= 0xdc00 && after <= 0xdfff;
}
function positionOffset(file, position) {
  const line = integer(position.line, 0, file.starts.length - 1);
  const character = integer(position.character, 0, file.ends[line] - file.starts[line]);
  const offset = file.starts[line] + character;
  if (splitSurrogate(file.content, offset)) fail('POSITION_SPLITS_SURROGATE');
  return offset;
}
function offsetPosition(file, offset) {
  if (!Number.isSafeInteger(offset) || offset < 0 || offset > file.content.length || splitSurrogate(file.content, offset)) fail('INVALID_ENGINE_SPAN', 'FAILED');
  let low = 0, high = file.starts.length;
  while (low + 1 < high) { const middle = (low + high) >>> 1; if (file.starts[middle] <= offset) low = middle; else high = middle; }
  if (offset > file.ends[low]) fail('ENGINE_SPAN_SPLITS_LINE_ENDING', 'FAILED');
  return { line: low, character: offset - file.starts[low] };
}

function loadCompiler(argv, libraryManifestSha256) {
  if (argv.length !== 6 || argv[0] !== '--typescript' || argv[2] !== '--sha256' || argv[4] !== '--library-sha256'
    || !path.isAbsolute(argv[1]) || !HASH.test(argv[3]) || !HASH.test(argv[5])) fail('INVALID_ENGINE_ARGUMENTS', 'UNAVAILABLE');
  if (argv[5] !== libraryManifestSha256) fail('LIBRARY_DISTRIBUTION_MISMATCH', 'UNAVAILABLE');
  const absolute = path.resolve(argv[1]);
  let cursor = absolute;
  for (;;) {
    const stat = fs.lstatSync(cursor);
    if (stat.isSymbolicLink()) fail('ENGINE_LINK_NOT_ALLOWED', 'UNAVAILABLE');
    const parent = path.dirname(cursor);
    if (parent === cursor) break;
    cursor = parent;
  }
  const descriptor = fs.openSync(absolute, 'r');
  let bytes;
  try {
    const before = fs.fstatSync(descriptor);
    if (!before.isFile() || before.size > CAPS.engine) fail('INVALID_ENGINE_FILE', 'UNAVAILABLE');
    bytes = fs.readFileSync(descriptor);
    const after = fs.fstatSync(descriptor);
    if (before.dev !== after.dev || before.ino !== after.ino || before.size !== after.size || before.mtimeMs !== after.mtimeMs || bytes.length !== before.size) fail('ENGINE_CHANGED_DURING_CAPTURE', 'UNAVAILABLE');
  } finally { fs.closeSync(descriptor); }
  const sha256 = digest(bytes);
  if (sha256 !== argv[3]) fail('ENGINE_HASH_MISMATCH', 'UNAVAILABLE');
  const source = new TextDecoder('utf-8', { fatal: true }).decode(bytes);
  const context = vm.createContext(Object.create(null), { name: 'pinned-typescript', codeGeneration: { strings: false, wasm: false } });
  new vm.Script(source, { filename: 'trusted-typescript-5.7.2.js' }).runInContext(context, { timeout: CAPS.timeoutMs });
  const ts = context.ts;
  if (!ts || ts.version !== '5.7.2' || typeof ts.createLanguageService !== 'function' || typeof ts.ScriptSnapshot?.fromString !== 'function') fail('ENGINE_VERSION_MISMATCH', 'UNAVAILABLE');
  if (context.process !== undefined || context.require !== undefined) fail('ENGINE_AMBIENT_NODE_CAPABILITY', 'UNAVAILABLE');
  return { ts, context, sha256 };
}

function analyze(captured, engine) {
  const { input, files, timeoutMs, v2, scope } = captured, { ts } = engine;
  const deadline = Date.now() + timeoutMs;
  const cancellation = { isCancellationRequested: () => Date.now() >= deadline,
    throwIfCancellationRequested() { if (Date.now() >= deadline) fail('ANALYSIS_TIMEOUT', 'LIMIT_REACHED'); } };
  const check = () => cancellation.throwIfCancellationRequested();
  const settings = {
    target: ts.ScriptTarget[input.options.target], module: ts.ModuleKind[input.options.module], moduleResolution: ts.ModuleResolutionKind[input.options.moduleResolution],
    jsx: ts.JsxEmit[input.options.jsx], strict: input.options.strict, esModuleInterop: input.options.esModuleInterop ?? false,
    allowSyntheticDefaultImports: input.options.allowSyntheticDefaultImports ?? false,
    noEmit: true, allowJs: false, checkJs: false, skipLibCheck: false, types: [], typeRoots: [],
    disableSourceOfProjectReferenceRedirect: true, noErrorTruncation: false,
  };
  if (own(input.options, 'baseUrl')) settings.baseUrl = ROOT + (input.options.baseUrl === '.' ? '' : input.options.baseUrl);
  if (own(input.options, 'paths')) settings.paths = input.options.paths;
  if (own(input.options, 'lib')) settings.lib = input.options.lib.map(name => LIB_ROOT + name);
  if (own(input.options, 'jsxImportSource')) settings.jsxImportSource = input.options.jsxImportSource;
  const sourceFiles = [...files.values()].filter(file => file.kind === 'SOURCE');
  const snapshots = new Map([...files].filter(([, file]) => file.kind !== 'RESOLUTION_METADATA')
    .map(([name, file]) => [name, ts.ScriptSnapshot.fromString(file.content)]));
  const directories = new Set([ROOT.slice(0, -1), LIB_ROOT.slice(0, -1)]);
  for (const name of files.keys()) {
    let directory = path.posix.dirname(name);
    while (directory.startsWith(ROOT) || directory.startsWith(LIB_ROOT)) { directories.add(directory); directory = path.posix.dirname(directory); }
  }
  const host = {
    getCompilationSettings: () => settings,
    getScriptFileNames: () => sourceFiles.map(file => file.virtual),
    getScriptVersion: name => files.get(name)?.version ?? 'missing',
    getProjectVersion: () => v2 ? input.analysisViewId : input.snapshotId,
    getScriptSnapshot: name => snapshots.get(name),
    getScriptKind: name => name.endsWith('.tsx') ? ts.ScriptKind.TSX : ts.ScriptKind.TS,
    getCurrentDirectory: () => ROOT.slice(0, -1),
    getDefaultLibFileName: options => LIB_ROOT + ts.getDefaultLibFileName(options),
    getDefaultLibLocation: () => LIB_ROOT.slice(0, -1),
    useCaseSensitiveFileNames: () => true,
    getNewLine: () => '\n',
    fileExists: name => files.has(name),
    readFile: name => files.get(name)?.content,
    directoryExists: name => directories.has(name.replace(/\/$/, '')),
    getDirectories: name => [...directories].filter(candidate => path.posix.dirname(candidate) === name),
    readDirectory: (directory, extensions, excludes, includes, depth) => ts.matchFiles(directory, extensions, excludes, includes, true, ROOT, depth,
      current => ({ files: [...files.keys()].filter(name => path.posix.dirname(name) === current).map(name => path.posix.basename(name)),
        directories: [...directories].filter(name => path.posix.dirname(name) === current).map(name => path.posix.basename(name)) }), value => value),
    realpath: value => value,
    getCancellationToken: () => cancellation,
    // No require, custom transformers, package manager, watch hooks or plugins.
  };
  if (v2) {
    // All resolver callbacks are captured-memory-only. In particular, do not use
    // ts.sys or a CompilerHost default that could consult cwd or project config.
    const sourceName = name => typeof name === 'string' && name.startsWith(ROOT) && path.posix.normalize(name) === name;
    const resolutionHost = {
      fileExists: name => sourceName(name) && files.has(name) && files.get(name).kind !== 'LIB',
      readFile: name => sourceName(name) && files.get(name)?.kind !== 'LIB' ? files.get(name)?.content : undefined,
      directoryExists: name => (name === ROOT.slice(0, -1) || sourceName(name)) && directories.has(name.replace(/\/$/, '')),
      getCurrentDirectory: host.getCurrentDirectory, getDirectories: name => sourceName(name + '/') ? host.getDirectories(name) : [],
      realpath: value => value, useCaseSensitiveFileNames: true,
    };
    host.resolveModuleNameLiterals = (literals, containingFile, redirected, options, containingSourceFile) => literals.map(literal => {
      check();
      const resolved = ts.resolveModuleName(literal.text, containingFile, options, resolutionHost, undefined, redirected,
        ts.getModeForUsageLocation(containingSourceFile, literal, options));
      if (resolved.resolvedModule && files.get(resolved.resolvedModule.resolvedFileName)?.kind !== 'SOURCE') fail('RESOLVER_ROLE_MISMATCH', 'FAILED');
      return resolved;
    });
    host.resolveTypeReferenceDirectiveReferences = (references, containingFile, redirected, options, containingSourceFile) => references.map(reference => {
      check();
      const resolved = ts.resolveTypeReferenceDirective(typeof reference === 'string' ? reference : reference.fileName,
        containingFile, options, resolutionHost, redirected, undefined,
        typeof reference === 'string' ? containingSourceFile?.impliedNodeFormat : reference.resolutionMode ?? containingSourceFile?.impliedNodeFormat);
      if (resolved.resolvedTypeReferenceDirective && files.get(resolved.resolvedTypeReferenceDirective.resolvedFileName)?.kind !== 'SOURCE') fail('RESOLVER_ROLE_MISMATCH', 'FAILED');
      return resolved;
    });
    for (const file of sourceFiles) {
      for (const reference of ts.preProcessFile(file.content).referencedFiles) {
        const name = path.posix.resolve(path.posix.dirname(file.virtual), reference.fileName.replaceAll('\\', '/'));
        if (!sourceName(name)) fail('VIRTUAL_NAMESPACE_ESCAPE');
      }
    }
  }
  let service;
  try {
    check(); service = ts.createLanguageService(host);
    const program = service.getProgram();
    if (!program) fail('PROGRAM_UNAVAILABLE', 'FAILED');
    const diagnostics = [], diagnosticKeys = new Set(), failedFiles = new Set(), reasons = new Set();
    let globalErrors = false, diagnosticLimitReached = false;
    function diagnostic(item) {
      check();
      const file = item.file ? files.get(item.file.fileName) : null;
      if (item.category === ts.DiagnosticCategory.Error) { if (file) failedFiles.add(file.virtual); else globalErrors = true; }
      let range = null;
      if (file && Number.isSafeInteger(item.start) && Number.isSafeInteger(item.length)) {
        try { range = { start: offsetPosition(file, item.start), end: offsetPosition(file, item.start + item.length) }; } catch { /* A diagnostic without a legal source span still remains a failure. */ }
      }
      const message = diagnosticText(ts.flattenDiagnosticMessageText(item.messageText, '\n').split(ROOT).join('').split(LIB_ROOT).join('lib:'));
      const row = { code: item.code, category: ts.DiagnosticCategory[item.category], sourceId: file?.sourceId ?? null, path: file?.path ?? null,
        ...(v2 ? { kind: file?.kind ?? null, namespace: file?.namespace ?? null } : {}), range, message };
      const key = canonical(row);
      if (diagnosticKeys.has(key)) return;
      diagnosticKeys.add(key);
      if (diagnostics.length === CAPS.diagnostics) { diagnosticLimitReached = true; return; }
      diagnostics.push(row);
    }
    for (const item of service.getCompilerOptionsDiagnostics()) diagnostic(item);
    const analyzed = new Set();
    for (const syntax of program.getSourceFiles()) {
      check();
      if (!files.has(syntax.fileName)) fail('ENGINE_ACCESSED_UNCAPTURED_SOURCE', 'FAILED');
      if (files.get(syntax.fileName).kind === 'RESOLUTION_METADATA') fail('ENGINE_ACCESSED_NON_SOURCE_METADATA', 'FAILED');
      analyzed.add(syntax.fileName);
      for (const item of service.getSyntacticDiagnostics(syntax.fileName)) diagnostic(item);
      for (const item of service.getSemanticDiagnostics(syntax.fileName)) diagnostic(item);
    }
    if (globalErrors || failedFiles.size) reasons.add('COMPILER_DIAGNOSTICS');
    if (!scope.sourceSetDeclaredComplete) reasons.add('SOURCE_SET_INCOMPLETE');
    if (!scope.dependencyClosureComplete) reasons.add('DEPENDENCY_CLOSURE_INCOMPLETE');
    if (v2 && input.captureCoverage.status !== 'COMPLETE') reasons.add('CAPTURE_COVERAGE_PARTIAL');
    const coverageFiles = sourceFiles.map(file => {
      const complete = analyzed.has(file.virtual) && !globalErrors && !failedFiles.has(file.virtual);
      return { sourceId: file.sourceId, path: file.path, sha256: file.sha256, version: file.version, byteLength: file.bytes,
        ...(v2 ? { namespace: file.namespace } : {}),
        state: complete ? 'COMPLETE' : 'FAILED', reasons: complete ? [] : [analyzed.has(file.virtual) ? 'COMPILER_DIAGNOSTICS' : 'SOURCE_NOT_ANALYZED'] };
    });
    const eligible = name => analyzed.has(name) && !globalErrors && !failedFiles.has(name);
    const coverage = { sourceCount: sourceFiles.length, completeSourceCount: coverageFiles.filter(file => file.state === 'COMPLETE').length,
      files: coverageFiles, loadedLibraryCount: [...analyzed].filter(name => files.get(name).kind === 'LIB').length,
      capturedLibraryCount: captured.libraries.length, diagnosticLimitReached };
    const response = { schemaVersion: input.schemaVersion, requestId: input.requestId, snapshotId: input.snapshotId, generationId: input.generationId,
      ...(v2 ? { analysisViewId: input.analysisViewId } : {}),
      engine: { name: 'typescript', version: ts.version, sha256: engine.sha256, libraryManifestSha256: input.libraryManifestSha256,
        effectiveOptionsSha256: digest(Buffer.from(canonical(input.options))) }, operation: input.query.operation,
      status: reasons.size ? 'PARTIAL' : 'OK', semanticLevel: 'CONFIRMED_BINDING', emptyMeaning: null,
      reasons: [], coverage, diagnostics, resultCount: 0, groups: [] };
    if (v2) {
      response.captureCoverage = input.captureCoverage;
      response.analyzerCoverage = { ...coverage, capturedResolutionMetadataCount: [...files.values()].filter(file => file.kind === 'RESOLUTION_METADATA').length };
    }
    function navigationDefinition(item) {
      const file = files.get(item.fileName), syntax = program.getSourceFile(item.fileName), span = item.textSpan;
      if (!file || !syntax || !eligible(item.fileName)) { reasons.add('INCOMPLETE_BINDING_SOURCE'); return null; }
      if (syntax.text !== file.content || service.getProgram() !== program) fail('PROGRAM_SNAPSHOT_MISMATCH', 'FAILED');
      if (!span || !Number.isSafeInteger(span.start) || !Number.isSafeInteger(span.length) || span.length < 1
        || span.start < 0 || span.start + span.length > syntax.end) fail('INVALID_ENGINE_SPAN', 'FAILED');
      const checker = program.getTypeChecker(), candidates = [];
      const end = span.start + span.length;
      function visit(node) {
        check();
        if (node.pos > span.start || node.end < end) return;
        const start = node.getStart(syntax);
        if (start > span.start) return;
        if (start === span.start && node.end === end) {
          // NavigateToItem spans a whole declaration, not its name. Locate that
          // exact AST declaration first, then require its bound symbol to own
          // it. No source-string search or same-name occurrence is a fallback.
          const name = ts.isIdentifier(node) ? node : node.name;
          const declaration = ts.isIdentifier(node) && node.parent?.name === node ? node.parent : node;
          if (name && (ts.isIdentifier(name) || ts.isPrivateIdentifier(name) || ts.isStringLiteral(name) || ts.isNumericLiteral(name))) {
            const symbol = checker.getSymbolAtLocation(name);
            const declarations = symbol?.getDeclarations();
            const symbolName = symbol?.getName();
            const sameName = symbolName === item.name || (ts.isStringLiteral(name) && symbolName === JSON.stringify(item.name));
            if (sameName && declarations?.includes(declaration) && name.getSourceFile() === syntax
              && name.getStart(syntax) >= start && name.end <= node.end
              && !candidates.some(candidate => candidate.declaration === declaration && candidate.name === name)) {
              candidates.push({ declaration, name });
            }
          }
        }
        ts.forEachChild(node, visit);
      }
      visit(syntax);
      if (candidates.length !== 1) fail('NAVIGATION_DECLARATION_NAME_UNRESOLVED', 'FAILED');
      const name = candidates[0].name, start = name.getStart(syntax);
      return { ...item, textSpan: { start, length: name.end - start } };
    }
    function location(info) {
      const file = files.get(info.fileName), span = info.textSpan;
      if (!file || !span || !eligible(info.fileName)) { reasons.add('INCOMPLETE_BINDING_SOURCE'); return null; }
      if (!Number.isSafeInteger(span.start) || !Number.isSafeInteger(span.length) || span.length < 1) fail('INVALID_ENGINE_SPAN', 'FAILED');
      return { sourceId: file.sourceId, path: file.path, kind: file.kind, ...(v2 ? { namespace: file.namespace } : {}), sha256: file.sha256, version: file.version,
        range: { start: offsetPosition(file, span.start), end: offsetPosition(file, span.start + span.length) }, start: span.start, length: span.length };
    }
    const declarationNames = new Map();
    function declarationSymbols(fileName, span) {
      if (!declarationNames.has(fileName)) {
        const syntax = program.getSourceFile(fileName), file = files.get(fileName), names = new Map();
        if (!syntax || !file || syntax.text !== file.content || service.getProgram() !== program) fail('PROGRAM_SNAPSHOT_MISMATCH', 'FAILED');
        const checker = program.getTypeChecker();
        function add(start, end, symbol) {
          const key = `${start}:${end - start}`;
          if (!names.has(key)) names.set(key, new Set());
          names.get(key).add(symbol);
        }
        function visit(node) {
          check();
          const name = node.name;
          if (name && (ts.isIdentifier(name) || ts.isPrivateIdentifier(name) || ts.isStringLiteral(name) || ts.isNumericLiteral(name))) {
            const symbol = checker.getSymbolAtLocation(name);
            if (symbol?.getDeclarations()?.includes(node)) {
              const start = name.getStart(syntax);
              add(start, name.end, symbol);
              // Engine string-name reference spans exclude the quote tokens.
              if (ts.isStringLiteral(name)) add(start + 1, name.end - 1, symbol);
            }
          }
          ts.forEachChild(node, visit);
        }
        visit(syntax);
        declarationNames.set(fileName, names);
      }
      return declarationNames.get(fileName).get(`${span.start}:${span.length}`) ?? new Set();
    }
    let resultCount = 0;
    function group(info, references, ordinal, extra = {}) {
      check();
      if (info.unverified) { reasons.add('UNVERIFIED_BINDING_OMITTED'); return; }
      const declaration = location(info);
      if (!declaration) return;
      const definition = { name: info.name, kind: info.kind, containerName: info.containerName ?? '', containerKind: info.containerKind ?? '', location: declaration, ...extra };
      const identity = canonical({ generationId: input.generationId,
        ...(v2 ? { snapshotId: input.snapshotId, analysisViewId: input.analysisViewId } : {}),
        sourceId: declaration.sourceId, sha256: declaration.sha256, start: declaration.start, length: declaration.length,
        kind: info.kind, containerName: info.containerName ?? '' });
      const boundDefinitions = references.length ? declarationSymbols(info.fileName, info.textSpan) : new Set();
      if (references.some(reference => typeof reference.isDefinition !== 'boolean') && boundDefinitions.size !== 1) fail('REFERENCE_DECLARATION_IDENTITY_UNRESOLVED', 'FAILED');
      const rows = [], seen = new Set();
      for (const reference of references) {
        const at = location(reference);
        if (!at) continue;
        // At a use-site query the engine can omit isDefinition. Classify every
        // declaration by its exact AST name and the same Program's symbol,
        // including merged/overload declarations. A shorthand property name
        // must not hide a reference to a different lexical symbol.
        const names = declarationSymbols(reference.fileName, reference.textSpan);
        // A shorthand can be a definition of its property while remaining a
        // reference to this group's lexical value. Preserve the engine flag
        // below, but prefer the group's exact bound symbol for our role.
        const isDeclaration = boundDefinitions.size === 1
          ? [...boundDefinitions].some(symbol => names.has(symbol))
          : reference.isDefinition === true
            || (reference.fileName === info.fileName && reference.textSpan.start === info.textSpan.start && reference.textSpan.length === info.textSpan.length);
        if (!input.query.includeDeclaration && isDeclaration) continue;
        const role = isDeclaration ? 'DEFINITION' : 'REFERENCE';
        const key = canonical([at.sourceId, at.start, at.length, role]);
        if (seen.has(key)) continue;
        seen.add(key);
        rows.push({ location: at, role, isWriteAccess: !!reference.isWriteAccess, isInString: !!reference.isInString,
          engineIsDefinition: typeof reference.isDefinition === 'boolean' ? reference.isDefinition : null });
        if (++resultCount > input.query.limit) fail('RESULT_LIMIT_REACHED', 'LIMIT_REACHED');
      }
      if (input.query.operation !== 'references' && ++resultCount > input.query.limit) fail('RESULT_LIMIT_REACHED', 'LIMIT_REACHED');
      if (response.groups.length >= input.query.limit) fail('RESULT_LIMIT_REACHED', 'LIMIT_REACHED');
      response.groups.push({ groupId: 'tsg:' + digest(Buffer.from(identity + ':' + ordinal)), symbolId: 'ts:' + digest(Buffer.from(identity)), definition, references: rows });
    }
    if (diagnosticLimitReached) fail('DIAGNOSTIC_LIMIT_REACHED', 'LIMIT_REACHED');
    const query = input.query;
    if (query.operation === 'symbols') {
      // The engine's excludeLibFiles flag also excludes node_modules paths.
      // Our scope is the explicitly captured SOURCE role, including such paths;
      // apply that scope before the quota so LIB matches cannot hide sources.
      const items = service.getNavigateToItems(query.name, undefined, undefined, false, false)
        .filter(item => files.get(item.fileName)?.kind === 'SOURCE');
      if (items.length > query.limit) fail('RESULT_LIMIT_REACHED', 'LIMIT_REACHED');
      items.forEach((item, index) => {
        const definition = navigationDefinition(item);
        if (definition) group(definition, [], index, { matchKind: item.matchKind, isCaseSensitive: item.isCaseSensitive });
      });
    } else {
      const name = ROOT + query.path, position = positionOffset(files.get(name), query.position);
      if (!eligible(name)) reasons.add('QUERY_SOURCE_INCOMPLETE');
      else if (query.operation === 'definition') (service.getDefinitionAtPosition(name, position) ?? []).forEach((item, index) => group(item, [], index));
      else (service.findReferences(name, position) ?? []).forEach((item, index) => group(item.definition, item.references, index));
    }
    check();
    response.reasons = [...reasons].sort();
    response.status = reasons.size ? 'PARTIAL' : 'OK';
    if (v2) response.coverage = { status: response.status === 'OK' ? 'COMPLETE' : 'PARTIAL',
      sourceSetComplete: scope.sourceSetDeclaredComplete && coverage.completeSourceCount === coverage.sourceCount && !globalErrors,
      dependencyClosureComplete: scope.dependencyClosureComplete && !globalErrors && !failedFiles.size && !reasons.size,
      reasons: response.reasons };
    response.resultCount = resultCount;
    response.emptyMeaning = resultCount ? 'NOT_EMPTY' : response.status === 'OK' ? 'NO_MATCH_IN_COMPLETE_DECLARED_SCOPE' : 'UNKNOWN_COVERAGE';
    return response;
  } catch (error) {
    if (!(error instanceof WorkerError) && Date.now() >= deadline) fail('ANALYSIS_TIMEOUT', 'LIMIT_REACHED');
    throw error;
  } finally { if (service) service.dispose(); }
}

function errorResponse(error, input) {
  const known = error instanceof WorkerError;
  const timeout = error?.code === 'ERR_SCRIPT_EXECUTION_TIMEOUT';
  const v2 = input?.schemaVersion === 2;
  return { schemaVersion: v2 ? 2 : 1, requestId: typeof input?.requestId === 'string' && ID.test(input.requestId) ? input.requestId : null,
    snapshotId: typeof input?.snapshotId === 'string' && (v2 ? UUID : /^sha256:[a-f0-9]{64}$/).test(input.snapshotId) ? input.snapshotId : null,
    ...(v2 ? { analysisViewId: typeof input?.analysisViewId === 'string' && /^sha256:[a-f0-9]{64}$/.test(input.analysisViewId) ? input.analysisViewId : null } : {}),
    generationId: typeof input?.generationId === 'string' && ID.test(input.generationId) ? input.generationId : null,
    status: known ? error.status : timeout ? 'LIMIT_REACHED' : 'FAILED', semanticLevel: 'NONE', emptyMeaning: 'NOT_EVALUATED',
    reasons: [known ? error.code : timeout ? 'ANALYSIS_TIMEOUT' : 'WORKER_EXECUTION_FAILED'], resultCount: 0, groups: [] };
}

let replied = false, input = null;
function reply(response, exitCode) {
  if (replied) return;
  let serialized = JSON.stringify(response) + '\n';
  if (Buffer.byteLength(serialized) > CAPS.output) {
    response = errorResponse(new WorkerError('OUTPUT_BYTE_LIMIT', 'LIMIT_REACHED'), input);
    serialized = JSON.stringify(response) + '\n'; exitCode = 1;
  }
  replied = true; process.exitCode = exitCode;
  process.stdout.write(serialized);
}
let stdinBytes = 0;
const chunks = [];
process.stdin.on('data', chunk => {
  stdinBytes += chunk.length;
  if (stdinBytes > CAPS.stdin) {
    reply(errorResponse(new WorkerError('STDIN_BYTE_LIMIT', 'LIMIT_REACHED'), null), 1);
    chunks.length = 0; process.stdin.destroy();
  } else if (!replied) chunks.push(chunk);
});
process.stdin.once('error', () => reply(errorResponse(new WorkerError('STDIN_READ_FAILED', 'FAILED'), null), 1));
process.stdin.once('end', () => {
  if (replied) return;
  try {
    input = parseJson(new TextDecoder('utf-8', { fatal: true }).decode(Buffer.concat(chunks)));
    const captured = validate(input);
    let engine;
    try { engine = loadCompiler(process.argv.slice(2), captured.input.libraryManifestSha256); }
    catch (error) { if (error instanceof WorkerError) throw error; fail('ENGINE_LOAD_FAILED', 'UNAVAILABLE'); }
    engine.context.__runAnalysis = () => analyze(captured, engine);
    const response = new vm.Script('__runAnalysis()', { filename: 'captured-symbol-query.js' }).runInContext(engine.context, { timeout: captured.timeoutMs });
    delete engine.context.__runAnalysis;
    reply(response, 0);
  } catch (error) { reply(errorResponse(error, input), 1); }
});
