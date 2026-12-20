// What the mock servers have in common: the files of `public`, and a page to switch faults on and off.
import { readFile } from 'node:fs/promises';
import { extname, join, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const PUBLIC = fileURLToPath(new URL('./public/', import.meta.url));
const TYPES = { '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.txt': 'text/plain' };

export async function servePublic(response, pathname) {
    const path = normalize(join(PUBLIC, pathname.endsWith('/') ? `${pathname}index.html` : pathname));
    let status = 200;
    let type = TYPES[extname(path)] ?? 'application/octet-stream';
    let body;
    try {
        if (!path.startsWith(PUBLIC)) {
            throw new Error('outside public');
        }
        body = await readFile(path);
    } catch {
        [status, type, body] = [404, 'text/plain', 'not found'];
    }
    response.writeHead(status, {
        'Content-Type': `${type}; charset=utf-8`, 'Access-Control-Allow-Origin': '*', 'Cache-Control': 'no-store',
    });
    response.end(body);
}

/** @param texts what each fault does, by name. */
export function faultsPage(texts, active) {
    const items = Object.entries(texts).map(([name, text]) =>
        `<li><a href="/mock/${name}">${name}</a> ${active.has(name) ? '<b>ON</b>' : ''}: ${text}`);
    return `<title>Mock faults</title><h1>Faults</h1><p>Click to switch on or off.<ul>${items.join('')}</ul>`;
}

/** Whether a request comes from this machine and from our own page, as `SnapshotServer` checks it. */
export function ours({ headers }) {
    const host = headers.host ?? '';
    return ['localhost', '127.0.0.1', '[::1]'].includes(host.replace(/:\d+$/, ''))
        && (!headers.origin || headers.origin === `http://${host}`);
}
