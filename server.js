// ロボット体験 受付端末 — 画面の配信用サーバー（会場 LAN 内）
// 整理券などのデータはすべて Cloudflare Workers の API（仕様書）が持つ。このサーバーは public/ の画面を配るだけ。
// 依存パッケージなし（Node.js 18 以上）。 起動: node server.js
'use strict';

const http = require('http');
const fs = require('fs');
const path = require('path');
const os = require('os');

const PUBLIC_DIR = path.join(__dirname, 'public');
const PORT = Number(process.env.PORT) || 3000;

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.png': 'image/png',
  '.svg': 'image/svg+xml',
};

const server = http.createServer((req, res) => {
  if (req.method !== 'GET' && req.method !== 'HEAD') { res.writeHead(405); return res.end(); }
  let pathname = new URL(req.url, 'http://localhost').pathname;
  if (pathname === '/') pathname = '/index.html';
  let file;
  try { file = path.normalize(path.join(PUBLIC_DIR, decodeURIComponent(pathname))); } catch { res.writeHead(400); return res.end(); }
  if (!file.startsWith(PUBLIC_DIR + path.sep)) { res.writeHead(403); return res.end(); }
  fs.readFile(file, (err, buf) => {
    if (err) { res.writeHead(404, { 'Content-Type': 'text/plain; charset=utf-8' }); return res.end('Not found'); }
    res.writeHead(200, { 'Content-Type': MIME[path.extname(file)] || 'application/octet-stream', 'Cache-Control': 'no-cache' });
    res.end(req.method === 'HEAD' ? undefined : buf);
  });
});

server.listen(PORT, '0.0.0.0', () => {
  console.log('ロボット体験 受付端末（画面の配信）を起動しました');
  console.log(`  このPC:        http://localhost:${PORT}/`);
  for (const list of Object.values(os.networkInterfaces())) {
    for (const a of list || []) {
      if (a.family === 'IPv4' && !a.internal) console.log(`  ほかの端末から: http://${a.address}:${PORT}/`);
    }
  }
  console.log('データは Cloudflare のサーバーにあります（各画面の「接続設定」）。');
  console.log('止めるときはこの画面で Ctrl + C を押してください');
});
