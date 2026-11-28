// One public address, two projects. ngrok's free plan gives a single address, and ClearSale AI already uses it, so
// the tunnel points here (port 5190) and this sends:
//   /agent/...      -> this project's backend (8091): the tools (MCP) and the model relay Agora calls
//   everything else -> ClearSale AI's page (5180), exactly as before, WebSockets included
// Run: node tunnel/router.mjs     then: ngrok http 5190 --url=<the address>
import http from 'node:http';
import net from 'node:net';

const PORT = Number(process.env.ROUTER_PORT || 5190);
const OURS = { host: '127.0.0.1', port: 8091 };
const THEIRS = { host: 'localhost', port: 5180 };
const target = (url) => (url === '/agent' || url.startsWith('/agent/') ? OURS : THEIRS);

const server = http.createServer((req, res) => {
  const to = target(req.url);
  const out = http.request({ ...to, method: req.method, path: req.url, headers: req.headers }, (answer) => {
    res.writeHead(answer.statusCode, answer.headers);
    answer.pipe(res);                                   // streamed as it arrives, so speech starts early
  });
  out.on('error', () => { if (!res.headersSent) res.writeHead(502); res.end(); });
  req.pipe(out);
});

// WebSockets (ClearSale's dev page uses one): the raw connection is passed straight through
server.on('upgrade', (req, socket, head) => {
  const to = target(req.url);
  const out = net.connect(to.port, to.host, () => {
    out.write(`${req.method} ${req.url} HTTP/1.1\r\n` + Object.entries(req.headers).map(([k, v]) => `${k}: ${v}`).join('\r\n') + '\r\n\r\n');
    if (head.length) out.write(head);
    socket.pipe(out).pipe(socket);
  });
  out.on('error', () => socket.destroy());
  socket.on('error', () => out.destroy());
});

server.listen(PORT, () => console.log(`router on ${PORT}: /agent -> ${OURS.port}, the rest -> ${THEIRS.port}`));
