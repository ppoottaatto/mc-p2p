// 在 CI runner 上用真实 Chrome 探测中转节点。
// 两个 job 并发跑 = 两个不同公网 IP，用来验证 relay 的多会话。
// 走 pages.dev（不带 Zone 的机器人验证），并把页面里指向 e-e.cv 的请求改写到 pages.dev。
import { spawn } from 'node:child_process';
import { existsSync } from 'node:fs';

const ORIGIN = process.env.PROBE_ORIGIN || 'https://e-e-cv.pages.dev';
const PAGE = process.env.PAGE_PATH || '/download/fcl-1.3.5.6-x86_64.html';
const CHROME_CANDIDATES = [
  '/usr/bin/google-chrome',
  '/usr/bin/google-chrome-stable',
  '/usr/bin/chromium',
  '/usr/bin/chromium-browser',
];

function findChrome() {
  for (const path of CHROME_CANDIDATES) if (existsSync(path)) return path;
  throw new Error('no chrome found on this runner');
}

async function publicIp() {
  try {
    return (await (await fetch('https://api.ipify.org')).text()).trim();
  } catch {
    return 'unknown';
  }
}

async function main() {
  const ip = await publicIp();
  console.log(`runner public ip: ${ip}`);
  console.log(`origin: ${ORIGIN}`);

  const port = 9333;
  const child = spawn(findChrome(), [
    '--headless=new', '--no-sandbox', '--disable-gpu', '--no-first-run',
    '--disk-cache-size=1048576', `--remote-debugging-port=${port}`,
    '--user-data-dir=/tmp/probe-profile', 'about:blank',
  ], { stdio: 'ignore', detached: true });
  child.unref();

  let target = null;
  for (let i = 0; i < 40 && !target; i++) {
    try {
      const list = await (await fetch(`http://127.0.0.1:${port}/json/list`)).json();
      target = list.find((t) => t.type === 'page') || null;
    } catch {
      /* not up yet */
    }
    if (!target) await new Promise((r) => setTimeout(r, 500));
  }
  if (!target) throw new Error('chrome did not start');

  const ws = new WebSocket(target.webSocketDebuggerUrl);
  let id = 0;
  const pending = new Map();
  ws.addEventListener('message', (event) => {
    const message = JSON.parse(event.data);
    if (message.id && pending.has(message.id)) {
      pending.get(message.id)(message.result);
      pending.delete(message.id);
      return;
    }
    if (message.method === 'Fetch.requestPaused') {
      const requestId = message.params.requestId;
      const url = message.params.request.url;
      const rewritten = url.replace('https://e-e.cv/', ORIGIN.replace(/\/$/, '') + '/');
      send('Fetch.continueRequest', { requestId, url: rewritten }).catch(() => {});
    }
  });
  const send = (method, params) => new Promise((resolve) => {
    const messageId = ++id;
    pending.set(messageId, resolve);
    ws.send(JSON.stringify({ id: messageId, method, params }));
  });
  await new Promise((resolve) => ws.addEventListener('open', resolve, { once: true }));

  await send('Runtime.enable', {});
  await send('Page.enable', {});
  await send('Fetch.enable', { patterns: [{ urlPattern: 'https://e-e.cv/*' }] });
  await send('Page.addScriptToEvaluateOnNewDocument', {
    source: "try { localStorage.setItem('dl-node','frp'); } catch (e) {}",
  });
  await send('Page.navigate', { url: ORIGIN + PAGE + '?cb=' + Date.now() });

  const evaluate = async (expression) => (await send('Runtime.evaluate', {
    expression, returnByValue: true, awaitPromise: true,
  }))?.result?.value;

  await new Promise((r) => setTimeout(r, 6000));
  console.log('title=' + JSON.stringify(await evaluate('document.title')));
  console.log('url=' + JSON.stringify(await evaluate('location.href')));
  console.log('bodyText=' + JSON.stringify(await evaluate('document.body ? document.body.innerText.slice(0, 120) : "no body"')));

  const seen = [];
  for (let i = 0; i < 12; i++) {
    await new Promise((r) => setTimeout(r, 3000));
    const state = await evaluate("(document.getElementById('frp-state')||{}).textContent");
    const picker = await evaluate("!!document.getElementById('node-picker')");
    seen.push(state);
    console.log(`+${(i + 1) * 3}s picker=${picker} state=${JSON.stringify(state)}`);
    if (state === '在线') break;
  }

  console.log(`RESULT ip=${ip} states=${JSON.stringify(seen)}`);
  process.exit(0);
}

main().catch((error) => {
  console.error('probe failed:', error.message);
  process.exit(1);
});
