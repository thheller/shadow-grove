#!/usr/bin/env node
// Runs a shadow-cljs :browser-test build in headless Chromium using the built-in
// `window.shadowTest` API (see shadow-cljs target-browser-test docs).
// Zero npm dependencies required: uses local chromium/google-chrome + Node 22+ native WebSocket CDP.
//
// Prints the text report (or --json) and exits:
//   0 = all tests passed
//   1 = one or more tests failed/errored
//   2 = runner error (missing build, load failure, timeout, or 0 tests ran)
//
// Usage:
//   node scripts/browser-test.mjs [out/browser-test | http://localhost:3010] [options]
//
// Options:
//   --test=a.ns,a.ns/some-test  only run these namespaces/tests
//   --filter=text               substring filter (comma-separated)
//   --json                      print JSON report instead of plain text
//   --console                   also echo page console output
//   --timeout=60000             timeout in ms (default 60000)

import http from "node:http";
import fs from "node:fs";
import path from "node:path";
import os from "node:os";
import { spawn } from "node:child_process";

const USAGE = "Usage: node scripts/browser-test.mjs [test-dir-or-url] [--test=...] [--filter=...] [--json] [--console] [--timeout=ms]";

class RunnerError extends Error {}

function fail(msg) {
  throw new RunnerError(msg);
}

function parseArgs(argv) {
  const opts = { target: "out/browser-test", test: null, filter: null, json: false, console: false, timeout: 60000 };
  for (const arg of argv) {
    if (arg === "--json") opts.json = true;
    else if (arg === "--console") opts.console = true;
    else if (arg.startsWith("--test=")) opts.test = arg.slice(7);
    else if (arg.startsWith("--filter=")) opts.filter = arg.slice(9);
    else if (arg.startsWith("--timeout=")) opts.timeout = parseInt(arg.slice(10), 10);
    else if (arg === "-h" || arg === "--help") { console.log(USAGE); process.exit(0); }
    else if (arg.startsWith("--")) fail(`Unknown option: ${arg}\n${USAGE}`);
    else opts.target = arg;
  }
  return opts;
}

const MIME_TYPES = {
  ".html": "text/html; charset=utf-8",
  ".js": "text/javascript; charset=utf-8",
  ".mjs": "text/javascript; charset=utf-8",
  ".css": "text/css; charset=utf-8",
  ".json": "application/json",
  ".map": "application/json",
  ".svg": "image/svg+xml",
  ".png": "image/png",
  ".wasm": "application/wasm",
};

function serveDir(dir) {
  const root = path.resolve(dir);
  if (!fs.existsSync(path.join(root, "index.html"))) {
    fail(`${root}/index.html not found. Compile the :test build first (e.g. npx shadow-cljs compile test).`);
  }
  const server = http.createServer((req, res) => {
    const urlPath = decodeURIComponent(new URL(req.url, "http://localhost").pathname);
    const file = path.join(root, urlPath.endsWith("/") ? urlPath + "index.html" : urlPath);
    if (!file.startsWith(root + path.sep)) {
      res.writeHead(403).end();
      return;
    }
    fs.readFile(file, (err, data) => {
      if (err) {
        res.writeHead(404).end();
      } else {
        res.writeHead(200, { "content-type": MIME_TYPES[path.extname(file)] || "application/octet-stream" });
        res.end(data);
      }
    });
  });
  return new Promise((resolve) => {
    server.listen(0, "127.0.0.1", () => {
      resolve({ server, url: `http://127.0.0.1:${server.address().port}/` });
    });
  });
}

function findChrome() {
  const candidates = [
    process.env.CHROME_BIN,
    "/usr/bin/chromium",
    "/usr/bin/chromium-browser",
    "/usr/bin/google-chrome",
    "/usr/bin/google-chrome-stable",
  ].filter(Boolean);
  for (const bin of candidates) {
    if (fs.existsSync(bin)) return bin;
  }
  fail("No Chromium/Chrome binary found. Set CHROME_BIN or install chromium.");
}

function launchChromium(chromeBin, userDataDir) {
  return new Promise((resolve, reject) => {
    const proc = spawn(
      chromeBin,
      [
        "--headless=new",
        "--no-sandbox",
        "--disable-gpu",
        "--disable-dev-shm-usage",
        "--remote-debugging-port=0",
        `--user-data-dir=${userDataDir}`,
        "about:blank",
      ],
      { stdio: ["ignore", "pipe", "pipe"] }
    );

    let stderr = "";
    const timer = setTimeout(() => {
      proc.kill("SIGKILL");
      reject(new RunnerError(`Timed out launching Chromium.\n${stderr}`));
    }, 15000);

    proc.on("error", (err) => {
      clearTimeout(timer);
      reject(new RunnerError(`Failed to launch Chromium: ${err.message}`));
    });

    proc.stderr.on("data", (chunk) => {
      stderr += chunk.toString();
      const m = stderr.match(/DevTools listening on (ws:\/\/[^\s]+)/);
      if (m) {
        clearTimeout(timer);
        const wsUrl = m[1];
        const port = new URL(wsUrl).port;
        resolve({ proc, port });
      }
    });

    proc.on("exit", (code) => {
      clearTimeout(timer);
      reject(new RunnerError(`Chromium exited prematurely with code ${code}.\n${stderr}`));
    });
  });
}

function connectCDP(wsUrl) {
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(wsUrl);
    let nextId = 1;
    const pending = new Map();
    const listeners = new Map();

    ws.addEventListener("open", () => {
      resolve({
        send(method, params = {}) {
          const id = nextId++;
          return new Promise((res, rej) => {
            pending.set(id, { res, rej });
            ws.send(JSON.stringify({ id, method, params }));
          });
        },
        on(method, fn) {
          if (!listeners.has(method)) listeners.set(method, []);
          listeners.get(method).push(fn);
        },
        close() {
          ws.close();
        },
      });
    });

    ws.addEventListener("error", (err) => {
      reject(new RunnerError(`CDP WebSocket error: ${err.message || "connection failed"}`));
    });

    ws.addEventListener("message", (ev) => {
      const msg = JSON.parse(typeof ev.data === "string" ? ev.data : ev.data.toString());
      if (msg.id && pending.has(msg.id)) {
        const { res, rej } = pending.get(msg.id);
        pending.delete(msg.id);
        if (msg.error) rej(new RunnerError(`CDP error: ${msg.error.message}`));
        else res(msg.result);
      } else if (msg.method && listeners.has(msg.method)) {
        for (const fn of listeners.get(msg.method)) fn(msg.params);
      }
    });
  });
}

async function evalJSON(cdp, expression, awaitPromise = false) {
  const res = await cdp.send("Runtime.evaluate", {
    expression,
    returnByValue: true,
    awaitPromise,
  });
  if (res.exceptionDetails) {
    const txt = res.exceptionDetails.exception?.description || res.exceptionDetails.text;
    throw new RunnerError(`Page JS error: ${txt}`);
  }
  return res.result?.value;
}

async function main() {
  const opts = parseArgs(process.argv.slice(2));
  const chromeBin = findChrome();

  let server = null;
  let url = opts.target;
  if (!/^https?:\/\//.test(url)) {
    ({ server, url } = await serveDir(url));
  }

  const pageUrl = new URL(url);
  if (opts.test) pageUrl.searchParams.set("test", opts.test);
  if (opts.filter) pageUrl.searchParams.set("filter", opts.filter);

  const userDataDir = fs.mkdtempSync(path.join(os.tmpdir(), "grove-browser-test-"));
  let proc = null;
  let cdp = null;
  let exitCode = 2;

  try {
    const launched = await launchChromium(chromeBin, userDataDir);
    proc = launched.proc;

    const targets = await (await fetch(`http://127.0.0.1:${launched.port}/json/list`)).json();
    const pageTarget = targets.find((t) => t.type === "page") || targets[0];
    if (!pageTarget?.webSocketDebuggerUrl) fail("No debuggable Chromium page target found.");

    cdp = await connectCDP(pageTarget.webSocketDebuggerUrl);
    await cdp.send("Page.enable");
    await cdp.send("Runtime.enable");

    const pageErrors = [];
    cdp.on("Runtime.exceptionThrown", (params) => {
      const desc = params.exceptionDetails?.exception?.description || params.exceptionDetails?.text || "unknown error";
      pageErrors.push(desc);
      if (opts.console) console.error(`[pageerror] ${desc}`);
    });
    if (opts.console) {
      cdp.on("Runtime.consoleAPICalled", (params) => {
        const text = (params.args || []).map((a) => a.value ?? a.description ?? "").join(" ");
        console.error(`[console.${params.type}] ${text}`);
      });
    }

    await cdp.send("Page.navigate", { url: pageUrl.toString() });

    const deadline = Date.now() + opts.timeout;
    let ready = false;
    while (Date.now() < deadline) {
      ready = await evalJSON(cdp, "Boolean(window.shadowTest && typeof window.shadowTest.done === 'function')");
      if (ready) break;
      await new Promise((r) => setTimeout(r, 100));
    }

    if (!ready) {
      const errs = pageErrors.length ? `\nPage errors:\n  ${pageErrors.join("\n  ")}` : "";
      fail(`Page at ${pageUrl} did not load window.shadowTest within timeout.${errs}`);
    }

    const remaining = Math.max(1000, deadline - Date.now());
    const report = await Promise.race([
      evalJSON(cdp, "window.shadowTest.done()", true),
      new Promise((r) => setTimeout(() => r(null), remaining)),
    ]);

    if (!report) fail(`Tests did not finish within ${opts.timeout}ms.`);

    if (opts.json) {
      console.log(JSON.stringify(report, null, 2));
    } else {
      console.log(await evalJSON(cdp, "window.shadowTest.text()"));
    }

    if (report.status === "passed") exitCode = 0;
    else if (report.status === "failed") exitCode = 1;
    else {
      if (!opts.json) console.error("No tests ran.");
      exitCode = 2;
    }
  } finally {
    if (cdp) { try { cdp.close(); } catch {} }
    if (proc) { try { proc.kill("SIGTERM"); } catch {} }
    if (server) server.close();
    fs.rmSync(userDataDir, { recursive: true, force: true });
  }

  process.exit(exitCode);
}

main().catch((e) => {
  console.error(e instanceof RunnerError ? e.message : (e.stack || String(e)));
  process.exit(2);
});
