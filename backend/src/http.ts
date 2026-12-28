import express, { type ErrorRequestHandler, type NextFunction, type Request, type Response } from 'express';
import helmet from 'helmet';
import { MIMEType } from 'node:util';
import { eventSchema, hasCode, manifestSchema, MAX_BYTES, Problem, readIdentity, unavailable, type Identity } from './contract.js';
import { receive } from './multipart.js';
import type { Repository } from './repository.js';
import { readSmallJson } from './storage.js';

export interface HttpOptions { manifestFile: string; apkOrigin: string; maxBytes?: number; concurrentUploads?: number }
function route(handler: (req: Request, res: Response, next: NextFunction) => Promise<void>) {
  return (req: Request, res: Response, next: NextFunction) => { void handler(req, res, next).catch(next); };
}
function expectMedia(req: Request, expected: string): void {
  try {
    const values = req.headersDistinct['content-type'] ?? [];
    const media = new MIMEType(values[0] ?? '');
    if (values.length === 1 && media.essence === expected && (media.params.get('charset') ?? 'utf-8').toLowerCase() === 'utf-8') return;
  } catch { throw new Problem('UNSUPPORTED_MEDIA_TYPE'); }
  throw new Problem('UNSUPPORTED_MEDIA_TYPE');
}
function publicError(error: unknown): Problem {
  if (error instanceof Problem) return error;
  if (error && typeof error === 'object' && 'type' in error) {
    if (error.type === 'entity.too.large') return new Problem('PAYLOAD_TOO_LARGE');
    if (error.type === 'charset.unsupported' || error.type === 'encoding.unsupported') return new Problem('UNSUPPORTED_MEDIA_TYPE');
    if (error.type === 'entity.parse.failed' || error.type === 'request.size.invalid' || error.type === 'request.aborted') return new Problem('INVALID_EVENT');
  }
  if (error instanceof Error && 'code' in error) return unavailable();
  return new Problem('INTERNAL_ERROR');
}

export function createApp(repo: Repository, options: HttpOptions) {
  const maxBytes = options.maxBytes ?? MAX_BYTES, concurrent = options.concurrentUploads ?? 4;
  if (!Number.isSafeInteger(maxBytes) || maxBytes < 1 || maxBytes > MAX_BYTES || !Number.isSafeInteger(concurrent) || concurrent < 1) throw Error('Invalid limits');
  const app = express();
  const version = manifestSchema(options.apkOrigin);
  const accepted = new Set(['POST /api/wa-backups', 'POST /api/wa-telemetry', 'GET /api/wa-app/manifest']);
  let active = 0;
  app.disable('x-powered-by'); app.disable('etag'); app.set('strict routing', true); app.set('case sensitive routing', true);
  app.use(helmet());
  app.use(route(async (req, res, next) => {
    res.set('Cache-Control', 'no-store');
    if (!req.secure) throw new Problem('INVALID_REQUEST');
    if (!accepted.has(`${req.method} ${req.path}`)) throw new Problem('NOT_FOUND');
    const identity = readIdentity(req);
    await repo.authenticate(identity);
    res.locals.identity = identity;
    if (req.originalUrl.includes('?') || req.headers.cookie !== undefined) throw new Problem('INVALID_REQUEST');
    const encodings = req.headersDistinct['content-encoding'];
    if (encodings && (encodings.length !== 1 || encodings[0]?.toLowerCase() !== 'identity')) throw new Problem('UNSUPPORTED_MEDIA_TYPE');
    next();
  }));

  app.post('/api/wa-backups', route(async (req, res) => {
    expectMedia(req, 'multipart/form-data');
    if (active >= concurrent) throw new Problem('RATE_LIMITED');
    active++;
    try {
      const result = await repo.backup(res.locals.identity as Identity, path => receive(req, path, () => repo.storage.checkSpace(), maxBytes));
      res.status(result.status).json(result.body);
    } finally { active--; }
  }));
  app.post('/api/wa-telemetry', (req, _res, next) => { expectMedia(req, 'application/json'); next(); },
    express.json({ limit: 8192, inflate: false, strict: true }), route(async (req, res) => {
      const event = eventSchema.safeParse(req.body);
      if (!event.success) throw new Problem('INVALID_EVENT');
      const status = await repo.telemetry(res.locals.identity as Identity, event.data);
      res.status(status).json({ event_id: event.data.event_id });
    }));
  app.get('/api/wa-app/manifest', route(async (req, res) => {
    if (req.headers['transfer-encoding'] !== undefined || Number(req.headers['content-length'] ?? 0) !== 0) throw new Problem('INVALID_REQUEST');
    let data: unknown;
    try { data = await readSmallJson(options.manifestFile); }
    catch (error) { throw hasCode(error, 'ENOENT') ? new Problem('MANIFEST_NOT_PUBLISHED') : unavailable(); }
    const manifest = version.safeParse(data);
    if (!manifest.success) throw unavailable();
    res.json(manifest.data);
  }));
  const onError: ErrorRequestHandler = (error: unknown, req, res, _next) => {
    if (res.headersSent || res.destroyed) return;
    const problem = publicError(error);
    if (problem.status === 401) res.set('WWW-Authenticate', 'Bearer');
    if (problem.status === 429) res.set('Retry-After', '5');
    if (!req.complete) { res.shouldKeepAlive = false; res.set('Connection', 'close'); req.resume(); }
    res.status(problem.status).json({ error: { code: problem.code, message: problem.message } });
  };
  app.use(onError);
  return app;
}