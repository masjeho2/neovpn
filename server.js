'use strict';
/**
 * NeoVPN download server.
 *
 * Hanya menyajikan file yang ada di whitelist (ROUTES). Apa pun di folder proyek
 * (keystore, local.properties, source, dll.) TIDAK pernah dibaca atau dikirim,
 * karena path dari request tidak pernah dipakai untuk membentuk path file.
 */
const http = require('http');
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');

const PORT = parseInt(process.env.PORT, 10) || 1680;
const HOST = process.env.HOST || '0.0.0.0';
const APP_DIR = process.env.APP_DIR || __dirname;
const APK_NAME = process.env.APK_NAME || 'app-arm-release.apk';

const CSP = "default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; " +
    "img-src data:; connect-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'";

// URL (pathname persis) -> file. Hanya ini yang bisa diakses.
const ROUTES = {
    '/': { file: 'index.html', type: 'text/html; charset=utf-8', cache: 'no-cache', html: true },
    '/index.html': { file: 'index.html', type: 'text/html; charset=utf-8', cache: 'no-cache', html: true },
    ['/' + APK_NAME]: {
        file: APK_NAME,
        type: 'application/vnd.android.package-archive',
        cache: 'no-cache',
        download: APK_NAME,
    },
};
const SHA_ROUTE = '/' + APK_NAME + '.sha256';

function baseHeaders(extra) {
    return Object.assign({
        'X-Content-Type-Options': 'nosniff',
        'X-Frame-Options': 'DENY',
        'Referrer-Policy': 'no-referrer',
        'Cross-Origin-Resource-Policy': 'same-origin',
    }, extra);
}

function sendText(res, status, text, extra) {
    const body = Buffer.from(text + '\n');
    res.writeHead(status, baseHeaders(Object.assign({
        'Content-Type': 'text/plain; charset=utf-8',
        'Content-Length': body.length,
    }, extra)));
    res.end(body);
}

// SHA-256 APK, di-cache berdasarkan mtime+size.
let shaCache = { key: '', value: '' };
function apkSha256(filePath, stat, cb) {
    const key = stat.mtimeMs + ':' + stat.size;
    if (shaCache.key === key) return cb(null, shaCache.value);
    const hash = crypto.createHash('sha256');
    const rs = fs.createReadStream(filePath);
    rs.on('error', cb);
    rs.on('data', (d) => hash.update(d));
    rs.on('end', () => {
        shaCache = { key, value: hash.digest('hex') };
        cb(null, shaCache.value);
    });
}

// Parse "Range: bytes=a-b" (satu rentang). Return null = tidak ada/abaikan, false = tidak valid.
function parseRange(header, size) {
    if (!header) return null;
    const m = /^bytes=(\d*)-(\d*)$/.exec(header.trim());
    if (!m || (m[1] === '' && m[2] === '')) return false;
    let start, end;
    if (m[1] === '') {
        const n = parseInt(m[2], 10);
        if (!n) return false;
        start = Math.max(size - n, 0);
        end = size - 1;
    } else {
        start = parseInt(m[1], 10);
        end = m[2] === '' ? size - 1 : Math.min(parseInt(m[2], 10), size - 1);
    }
    if (start > end || start >= size) return false;
    return { start, end };
}

function serveFile(req, res, route) {
    const filePath = path.join(APP_DIR, route.file);
    fs.stat(filePath, (err, stat) => {
        if (err || !stat.isFile()) return sendText(res, 404, 'Not Found');

        const etag = '"' + stat.size.toString(16) + '-' + Math.floor(stat.mtimeMs).toString(16) + '"';
        const lastModified = stat.mtime.toUTCString();
        const headers = {
            'Content-Type': route.type,
            'Accept-Ranges': 'bytes',
            'Cache-Control': route.cache,
            'ETag': etag,
            'Last-Modified': lastModified,
        };
        if (route.html) headers['Content-Security-Policy'] = CSP;
        if (route.download) headers['Content-Disposition'] = 'attachment; filename="' + route.download + '"';

        if (req.headers['if-none-match'] === etag) {
            res.writeHead(304, baseHeaders(headers));
            return res.end();
        }

        const range = req.headers.range && req.headers['if-range'] !== undefined &&
            req.headers['if-range'] !== etag && req.headers['if-range'] !== lastModified
            ? null // If-Range tidak cocok: kirim penuh
            : parseRange(req.headers.range, stat.size);

        if (range === false) {
            res.writeHead(416, baseHeaders({ 'Content-Range': 'bytes */' + stat.size }));
            return res.end();
        }

        let status = 200;
        let opts;
        if (range) {
            status = 206;
            headers['Content-Range'] = 'bytes ' + range.start + '-' + range.end + '/' + stat.size;
            headers['Content-Length'] = range.end - range.start + 1;
            opts = { start: range.start, end: range.end };
        } else {
            headers['Content-Length'] = stat.size;
        }

        res.writeHead(status, baseHeaders(headers));
        if (req.method === 'HEAD') return res.end();

        const stream = fs.createReadStream(filePath, opts);
        stream.on('error', () => res.destroy());
        res.on('close', () => stream.destroy()); // klien putus: lepas file
        stream.pipe(res);
    });
}

const server = http.createServer((req, res) => {
    if (req.method !== 'GET' && req.method !== 'HEAD') {
        return sendText(res, 405, 'Method Not Allowed', { Allow: 'GET, HEAD' });
    }

    let pathname;
    try {
        pathname = new URL(req.url, 'http://localhost').pathname; // buang query string
    } catch (e) {
        return sendText(res, 400, 'Bad Request');
    }

    if (pathname === SHA_ROUTE) {
        const filePath = path.join(APP_DIR, APK_NAME);
        return fs.stat(filePath, (err, stat) => {
            if (err || !stat.isFile()) return sendText(res, 404, 'Not Found');
            apkSha256(filePath, stat, (e, hex) => {
                if (e) return sendText(res, 500, 'Server Error');
                sendText(res, 200, hex + '  ' + APK_NAME, { 'Cache-Control': 'no-cache' });
            });
        });
    }

    const route = Object.prototype.hasOwnProperty.call(ROUTES, pathname) ? ROUTES[pathname] : null;
    if (!route) return sendText(res, 404, 'Not Found');
    serveFile(req, res, route);
});

// Batas koneksi agar tidak mudah ditahan (slowloris).
server.headersTimeout = 15000;
server.requestTimeout = 30000;
server.keepAliveTimeout = 5000;
server.maxHeadersCount = 50;

server.listen(PORT, HOST, () => {
    console.log('NeoVPN web server on http://' + HOST + ':' + PORT + ' (dir: ' + APP_DIR + ')');
});

function shutdown() {
    server.close(() => process.exit(0));
    setTimeout(() => process.exit(0), 5000).unref();
}
process.on('SIGTERM', shutdown);
process.on('SIGINT', shutdown);
