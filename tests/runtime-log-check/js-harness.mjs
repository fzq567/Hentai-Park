// Self-check for park-runtime JS diagnostics/trace/plugin-log forwarding (no external deps).
import fs from 'node:fs';
import vm from 'node:vm';
import { fileURLToPath } from 'node:url';
import path from 'node:path';
const here = path.dirname(fileURLToPath(import.meta.url));
const repo = path.resolve(here, '../..');
const hostJs = fs.readFileSync(path.join(repo, 'native/park-runtime/src/host.js'), 'utf8');
const runtimeJs = fs.readFileSync(path.join(repo, 'assets/runtime/park_runtime.js'), 'utf8');
const events = [];
let mode = 'fallback';
const ctx = {
  console, URL, URLSearchParams,
  parkHostCall(op, argsJson) {
    const args = JSON.parse(argsJson);
    if (op === 'log') { events.push(args); return JSON.stringify({ok: true, value: null}); }
    if (op === 'persist') return JSON.stringify({ok: true, value: null});
    if (op === 'request') {
      if (args.mode === 'native') {
        return JSON.stringify({ok: false, code: 'NETWORK', diagnostics: {reason: mode === 'fallback' ? 'CONNECTION' : 'DNS'}});
      }
      if (args.mode === 'browser') {
        return JSON.stringify({ok: true, value: {status: 200, headers: {'content-type': 'text/html'}, body: 'hello', url: args.url}});
      }
    }
    return JSON.stringify({ok: false, code: 'CONFIG'});
  },
  parkBase64Encode: text => Buffer.from(String(text), 'binary').toString('base64'),
  parkBase64Decode: text => { try { return Buffer.from(String(text), 'base64').toString('binary'); } catch (_) { return null; } },
  parkDecodeText: (label, b64) => Buffer.from(String(b64), 'base64').toString('utf8'),
  parkEncoding: label => ['utf-8', 'utf8'].includes(String(label).toLowerCase()) ? 'utf-8' : null,
  parkRandom: n => Buffer.from(Array.from({length: n}, () => Math.floor(Math.random() * 256))).toString('base64'),
  parkMonotonic: () => performance.now(),
};
vm.createContext(ctx);
vm.runInContext(hostJs, ctx);
vm.runInContext(runtimeJs, ctx);
const plugin = `
Park.register({
  key: 'test', name: 'Test', version: '1.0.0', minAppVersion: '0.17.0',
  type: 'article', category: 'feed', color: '#123456', language: 'zh',
  homepage: 'https://example.com', domains: ['example.com'], network: { mode: 'auto' },
  feeds: [{ key: 'f', label: 'F' }],
  async feed() {
    this.log({ code: 'NETWORK', status: 502, host: 'log.example', transport: 'native', reason: 'CONNECTION', action: 'feed', message: 'topsecret', url: 'https://evil.test/x' });
    this.log('free text should be dropped');
    const res = await this.http.get('https://example.com/page');
    return { items: [{ id: '1', title: 'x' }], body: res.body };
  },
  async search() {
    const res = await this.http.get('https://example.com/search');
    return { items: [], body: res.body };
  }
});`;
vm.runInContext(plugin, ctx);
let failures = 0;
function check(cond, name) { console.log((cond ? 'PASS ' : 'FAIL ') + name); if (!cond) failures++; }
const setup = await ctx.Park.setup('test', {settings: {}, data: {}}, {});
check(setup.key === 'test', 'Park.setup works');
const ok = await ctx.Park.invoke('test', 'feed', ['f', {}]);
check(ok.ok === true, 'feed invoke succeeds after browser fallback');
check(ok.diag && /^\d{1,12}$/.test(ok.diag.requestId), 'diag.requestId present');
check(ok.diag.method === 'GET', 'diag.method=GET');
check(ok.diag.host === 'example.com', 'diag.host=example.com');
check(ok.diag.transport === 'browser', 'diag.transport reflects browser fallback');
check(ok.diag.bytes === 5, 'diag.bytes counts response bytes');
check(ok.diag.cacheHit === 'miss', 'diag.cacheHit=miss');
check(ok.diag.attempt === 1 && ok.diag.retry === true, 'fallback retry counted');
const logOps = events.filter(e => typeof e === 'object' && e.source === 'test' && e.level === 'info');
check(logOps.length === 2, 'plugin log calls reach native bridge');
check(logOps[0].fields && logOps[0].fields.code === 'NETWORK' && logOps[0].fields.message === 'topsecret', 'object fields forwarded for host-side filtering');
check(logOps[1].fields === null, 'non-object plugin log does not forward free text');
mode = 'dns';
const failed = await ctx.Park.invoke('test', 'search', [{}]);
check(failed.ok === false && failed.error.code === 'NETWORK', 'failure result keeps error');
check(failed.error.diagnostics && failed.error.diagnostics.host === 'example.com' && failed.error.diagnostics.transport === 'native', 'error diagnostics carries host/transport');
check(failed.error.diagnostics.reason === 'DNS', 'error diagnostics carries reason');
check(failed.diag && failed.diag.method === 'GET' && failed.diag.requestId, 'failure result carries trace');
check(failed.diag.retry !== true, 'non-fallback failure is not marked retry');
check(!JSON.stringify(ok.diag).includes('topsecret') && !JSON.stringify(ok.diag).includes('evil'), 'trace diag excludes free text');
console.log('RESULT failures=' + failures);
process.exit(failures ? 1 : 0);
