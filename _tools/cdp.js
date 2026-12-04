// 通用 CDP 探测器：node cdp.js <url> <probe.js> <out.json> [shot.png]
const { spawn } = require('child_process');
const fs = require('fs');
const http = require('http');

const CHROME = 'C:/Program Files/Google/Chrome/Application/chrome.exe';
const PORT = 9333;
const OUT = 'D:/Project/oldphone-moniter/_tools/';
const URL = process.argv[2], PROBE = process.argv[3], OUTJSON = process.argv[4], SHOT = process.argv[5];

const sleep = (ms) => new Promise(r => setTimeout(r, ms));
const get = (p) => new Promise((res, rej) => {
  http.get({ host: '127.0.0.1', port: PORT, path: p }, r => {
    let d = ''; r.on('data', c => d += c); r.on('end', () => res(d));
  }).on('error', rej);
});

(async () => {
  const proc = spawn(CHROME, [
    '--headless=new', '--remote-debugging-port=' + PORT,
    '--window-size=1920,1080', '--force-device-scale-factor=1',
    '--hide-scrollbars', '--no-first-run', '--allow-file-access-from-files',
    '--user-data-dir=' + OUT + 'chrome-prof2', 'about:blank'
  ], { stdio: 'ignore' });

  let list = null;
  for (let i = 0; i < 40; i++) {
    try { list = JSON.parse(await get('/json/list')); if (list.length) break; } catch (e) { }
    await sleep(250);
  }
  if (!list) { console.error('chrome 未起来'); process.exit(1); }
  const target = list.find(t => t.type === 'page');
  const ws = new WebSocket(target.webSocketDebuggerUrl);
  let id = 0; const pending = new Map();
  const send = (method, params) => new Promise((res, rej) => {
    const i = ++id; pending.set(i, { res, rej });
    ws.send(JSON.stringify({ id: i, method, params: params || {} }));
  });
  ws.onmessage = (e) => {
    const m = JSON.parse(e.data);
    if (m.id && pending.has(m.id)) { const p = pending.get(m.id); pending.delete(m.id); m.error ? p.rej(new Error(JSON.stringify(m.error))) : p.res(m.result); }
  };
  await new Promise(r => ws.onopen = r);

  await send('Page.enable');
  await send('Emulation.setDeviceMetricsOverride', { width: 1920, height: 1080, deviceScaleFactor: 1, mobile: false });
  await send('Page.navigate', { url: URL });
  await sleep(5000);

  const expr = fs.readFileSync(OUT + PROBE, 'utf8');
  const r = await send('Runtime.evaluate', { expression: expr, returnByValue: true, awaitPromise: true });
  if (r.exceptionDetails) { console.error(JSON.stringify(r.exceptionDetails).slice(0, 600)); process.exit(1); }
  fs.writeFileSync(OUT + OUTJSON, JSON.stringify(r.result.value, null, 1));
  console.log(OUTJSON + ' ok');

  if (SHOT) {
    const shot = await send('Page.captureScreenshot', { format: 'png' });
    fs.writeFileSync(OUT + SHOT, Buffer.from(shot.data, 'base64'));
    console.log(SHOT + ' ok');
  }
  ws.close(); proc.kill();
  process.exit(0);
})();
