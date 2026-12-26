const http = require('http');
const fs = require('fs');
const path = require('path');

const PORT = 3000;

function resolveApkPath() {
  const candidates = [
    path.join(__dirname, 'soundwave-pwa', 'soundwave.apk'),
    path.join(__dirname, '.build-outputs', 'app-debug.apk'),
    path.join(__dirname, 'app', 'build', 'outputs', 'apk', 'debug', 'app-debug.apk')
  ];
  for (const candidate of candidates) {
    if (fs.existsSync(candidate) && fs.statSync(candidate).size > 1000000) {
      return candidate;
    }
  }
  return null;
}

const server = http.createServer((req, res) => {
  const urlPath = req.url.split('?')[0].toLowerCase();

  // Enable CORS
  res.setHeader('Access-Control-Allow-Origin', '*');
  res.setHeader('Access-Control-Allow-Methods', 'GET, HEAD, OPTIONS');

  if (req.method === 'OPTIONS') {
    res.writeHead(204);
    res.end();
    return;
  }

  // APK download endpoints
  const isApkRequest = [
    '/soundwave.apk',
    '/download',
    '/soundwave-latest.apk',
    '/app-debug.apk',
    '/soundwave-debug.apk',
    '/apk',
    '/download/'
  ].includes(urlPath);

  if (isApkRequest) {
    const apkPath = resolveApkPath();
    if (!apkPath) {
      res.writeHead(404, { 'Content-Type': 'text/plain; charset=utf-8' });
      res.end('APK não encontrado.');
      return;
    }

    const stat = fs.statSync(apkPath);
    const totalSize = stat.size;
    const range = req.headers.range;

    if (range) {
      // Support HTTP Range requests (crucial for Android download managers)
      const parts = range.replace(/bytes=/, "").split("-");
      const start = parseInt(parts[0], 10);
      const end = parts[1] ? parseInt(parts[1], 10) : totalSize - 1;
      const chunksize = (end - start) + 1;
      const fileStream = fs.createReadStream(apkPath, { start, end });

      res.writeHead(206, {
        'Content-Range': `bytes ${start}-${end}/${totalSize}`,
        'Accept-Ranges': 'bytes',
        'Content-Length': chunksize,
        'Content-Type': 'application/vnd.android.package-archive',
        'Content-Disposition': 'attachment; filename="SoundWave-debug.apk"'
      });
      fileStream.pipe(res);
    } else {
      res.writeHead(200, {
        'Content-Length': totalSize,
        'Accept-Ranges': 'bytes',
        'Content-Type': 'application/vnd.android.package-archive',
        'Content-Disposition': 'attachment; filename="SoundWave-debug.apk"',
        'Cache-Control': 'no-cache'
      });
      if (req.method === 'HEAD') {
        res.end();
      } else {
        fs.createReadStream(apkPath).pipe(res);
      }
    }
    return;
  }

  // Version info
  if (urlPath === '/version.json') {
    const versionFile = path.join(__dirname, 'version.json');
    if (fs.existsSync(versionFile)) {
      res.writeHead(200, { 'Content-Type': 'application/json' });
      fs.createReadStream(versionFile).pipe(res);
      return;
    }
  }

  // Static files in soundwave-pwa
  let safePath = path.normalize(urlPath).replace(/^(\.\.[\/\\])+/, '');
  if (safePath === '/' || safePath === '\\') safePath = 'index.html';
  const fullPath = path.join(__dirname, 'soundwave-pwa', safePath);

  if (fs.existsSync(fullPath) && fs.statSync(fullPath).isFile()) {
    const ext = path.extname(fullPath).toLowerCase();
    const mimeTypes = {
      '.html': 'text/html; charset=utf-8',
      '.js': 'application/javascript',
      '.css': 'text/css',
      '.json': 'application/json',
      '.png': 'image/png',
      '.jpg': 'image/jpeg',
      '.svg': 'image/svg+xml',
      '.ttf': 'font/ttf',
      '.apk': 'application/vnd.android.package-archive'
    };
    res.writeHead(200, { 'Content-Type': mimeTypes[ext] || 'application/octet-stream' });
    if (req.method === 'HEAD') {
      res.end();
    } else {
      fs.createReadStream(fullPath).pipe(res);
    }
  } else {
    // Fallback: simple landing page with download button
    res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' });
    res.end(`<!DOCTYPE html>
<html lang="pt-BR">
<head>
  <meta charset="UTF-8">
  <title>SoundWave - Download APK</title>
  <meta name="viewport" content="width=device-width, initial-scale=1.0">
  <style>
    body { font-family: sans-serif; background: #0f0f13; color: #fff; display: flex; flex-direction: column; align-items: center; justify-content: center; min-height: 100vh; margin: 0; padding: 20px; box-sizing: border-box; }
    .card { background: #1a1a24; border-radius: 16px; padding: 32px; max-width: 480px; width: 100%; text-align: center; border: 1px solid #2a2a3a; box-shadow: 0 8px 32px rgba(0,0,0,0.4); }
    h1 { color: #a855f7; margin-bottom: 8px; }
    p { color: #a1a1aa; line-height: 1.6; }
    .btn { display: inline-block; background: linear-gradient(135deg, #a855f7, #6366f1); color: #fff; padding: 16px 32px; border-radius: 9999px; text-decoration: none; font-weight: bold; font-size: 18px; margin-top: 20px; box-shadow: 0 4px 20px rgba(168,85,247,0.4); }
    .btn:active { transform: scale(0.98); }
    .badge { display: inline-block; background: #27273a; color: #22c55e; padding: 4px 12px; border-radius: 9999px; font-size: 12px; margin-bottom: 16px; }
  </style>
</head>
<body>
  <div class="card">
    <div class="badge">Versão Atualizada</div>
    <h1>SoundWave APK</h1>
    <p>Baixe a versão mais recente com suporte a multi-peer no Soulseek e correções na porta 5032.</p>
    <a href="/download" class="btn">⬇️ Baixar APK Agora</a>
  </div>
</body>
</html>`);
  }
});

server.listen(PORT, '0.0.0.0', () => {
  console.log(`SoundWave server listening on 0.0.0.0:${PORT}`);
});
