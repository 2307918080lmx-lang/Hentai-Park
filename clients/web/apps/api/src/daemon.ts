import {spawn} from 'node:child_process';
import {randomBytes} from 'node:crypto';
import {createInterface} from 'node:readline';
import {request as httpRequest, type IncomingMessage} from 'node:http';
import {fileURLToPath} from 'node:url';
import type {FastifyReply, FastifyRequest} from 'fastify';

function unavailable() {
    return Object.assign(new Error('Rust service unavailable'), {
        code: 'STORAGE', statusCode: 503, publicError: true, retryable: true, causeCategory: 'storage',
    });
}

export class WebDaemon {
    private origin?: string;
    private credential = randomBytes(32).toString('base64url');
    private child?: ReturnType<typeof spawn>;
    private closed?: Promise<void>;

    async start(root: string, database: string, downloads: string) {
        const name = process.platform === 'win32' ? 'park-daemon.exe' : 'park-daemon';
        const child = spawn(fileURLToPath(new URL(name, import.meta.url)), ['--stdio'], {
            env: {...process.env, DATA_DIR: root, WEB_DB_PATH: database, DOWNLOAD_DIR: downloads,
                PORT: '0', AUTH_TOKEN: this.credential},
            stdio: ['pipe','pipe','inherit'], windowsHide: true,
        });
        this.child = child;
        this.closed = new Promise(resolve => child.once('close', () => {this.origin = undefined; resolve();}));
        const lines = createInterface({input: child.stdout});
        try {
            const port = await new Promise<number>((resolve,reject) => {
                const fail = () => reject(unavailable());
                child.once('error',fail);
                lines.once('close',fail);
                lines.once('line',line => {
                    const port = Number(line);
                    if (!/^\d+$/.test(line) || port < 1 || port > 65535) fail();
                    else resolve(port);
                });
            });
            this.origin = 'http://127.0.0.1:' + port;
        } catch(error) {
            await this.close();
            throw error;
        } finally {
            lines.close();
        }
    }

    async close() {
        const child = this.child;
        if (!child) return;
        this.origin = undefined;
        child.stdin?.end();
        const timeout = setTimeout(() => child.kill('SIGKILL'), 5000);
        try { await this.closed; }
        finally { clearTimeout(timeout); this.child = undefined; }
    }

    async forward(request: FastifyRequest, reply: FastifyReply, path: string, body?: object) {
        if (!this.origin) throw unavailable();
        const headers: Record<string,string> = {authorization: 'Bearer ' + this.credential};
        if (request.headers.range) headers.range = request.headers.range;
        if (body) headers['content-type'] = 'application/json';
        const controller = new AbortController();
        const stop = () => controller.abort();
        reply.raw.once('close',stop);
        try {
            const target = this.origin + '/api/v1/' + path;
            const result = await new Promise<IncomingMessage>((resolve,reject) => {
                const upstream = httpRequest(target, {
                    method: body ? 'POST' : request.method, headers, signal: controller.signal,
                }, resolve);
                upstream.once('error',reject);
                upstream.end(body ? JSON.stringify(body) : undefined);
            });
            reply.code(result.statusCode ?? 503);
            for (const name of ['content-length','content-type','accept-ranges','content-range','cache-control']) {
                const value = result.headers[name];
                if (value !== undefined) reply.header(name,value);
            }
            result.once('close',() => reply.raw.off('close',stop));
            return reply.send(result);
        } catch {
            reply.raw.off('close',stop);
            throw unavailable();
        }
    }

    async json(path: string, signal?: AbortSignal): Promise<{ status: number; body: Record<string, unknown> }> {
        if (!this.origin) throw unavailable();
        const target = this.origin + '/api/v1/' + path;
        const headers: Record<string,string> = {authorization: 'Bearer ' + this.credential};
        try {
            const response = await new Promise<IncomingMessage>((resolve, reject) => {
                const upstream = httpRequest(target, { method: 'GET', headers, signal }, resolve);
                upstream.once('error', reject);
                upstream.end();
            });
            const chunks: Buffer[] = [];
            let size = 0;
            for await (const chunk of response) {
                const buf = Buffer.isBuffer(chunk) ? chunk : Buffer.from(chunk);
                size += buf.length;
                if (size > 16 * 1024 * 1024) {
                    response.destroy();
                    throw unavailable();
                }
                chunks.push(buf);
            }
            const status = response.statusCode ?? 503;
            let body: Record<string, unknown> = {};
            if (chunks.length) {
                try {
                    const parsed = JSON.parse(Buffer.concat(chunks).toString('utf8'));
                    if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) {
                        body = parsed as Record<string, unknown>;
                    }
                } catch {
                    body = {};
                }
            }
            return { status, body };
        } catch (error) {
            if (signal?.aborted) throw error;
            throw unavailable();
        }
    }
}
