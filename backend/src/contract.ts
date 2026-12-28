import { createHash, timingSafeEqual } from 'node:crypto';
import type { IncomingMessage } from 'node:http';
import { z } from 'zod';

export const MAX_BYTES = 8 * 1024 ** 3;
export const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;
export const HASH = /^[0-9a-f]{64}$/;
const messages = {
  UNAUTHORIZED: [401, 'Identidad no autorizada.'],
  INVALID_MULTIPART: [400, 'Petición multipart inválida.'],
  INVALID_FILENAME: [400, 'Nombre de archivo inválido.'],
  SIZE_MISMATCH: [400, 'El tamaño no coincide.'],
  HASH_MISMATCH: [400, 'El contenido no coincide con el hash declarado.'],
  INVALID_EVENT: [400, 'Evento de salud inválido.'],
  INVALID_REQUEST: [400, 'Petición inválida.'],
  EVENT_ID_CONFLICT: [409, 'El identificador corresponde a otro evento.'],
  PAYLOAD_TOO_LARGE: [413, 'Se superó el límite de tamaño.'],
  UNSUPPORTED_MEDIA_TYPE: [415, 'Tipo o codificación no admitidos.'],
  RATE_LIMITED: [429, 'Cuota temporal agotada.'],
  MANIFEST_NOT_PUBLISHED: [404, 'No hay una versión publicada.'],
  NOT_FOUND: [404, 'Ruta no disponible.'],
  UNAVAILABLE: [503, 'Servicio temporalmente no disponible.'],
  INTERNAL_ERROR: [500, 'Error interno.']
} as const;

export class Problem extends Error {
  constructor(readonly code: keyof typeof messages) { super(messages[code][1]); }
  get status(): number { return messages[this.code][0]; }
}
export function unavailable(): Problem { return new Problem('UNAVAILABLE'); }
export function hasCode(error: unknown, code: string): boolean {
  return error instanceof Error && 'code' in error && error.code === code;
}

export interface Identity { device: string; digest: Buffer }
export function tokenDigest(token: string): Buffer {
  if (!/^[A-Za-z0-9_-]{43}$/.test(token) || Buffer.from(token, 'base64url').toString('base64url') !== token) throw new Problem('UNAUTHORIZED');
  return createHash('sha256').update(token, 'ascii').digest();
}
export function readIdentity(req: IncomingMessage): Identity {
  const devices = req.headersDistinct['x-device-id'];
  const auth = req.headersDistinct.authorization;
  const device = devices?.[0] ?? '';
  const match = /^Bearer ([A-Za-z0-9_-]{43})$/i.exec(auth?.[0] ?? '');
  const token = match?.[1];
  if (devices?.length !== 1 || auth?.length !== 1 || !UUID.test(device) || !token) throw new Problem('UNAUTHORIZED');
  return { device, digest: tokenDigest(token) };
}

const dummyDigest = Buffer.alloc(32);
export function verifyIdentity(identity: Identity, row?: { enabled: boolean; token_sha256: Buffer }): void {
  const valid = timingSafeEqual(identity.digest, row?.token_sha256 ?? dummyDigest);
  if (!valid || !row?.enabled) throw new Problem('UNAUTHORIZED');
}

export function decodeFilename(wire: string): string {
  if (!/^(?:[A-Za-z0-9._-]|%[0-9A-F]{2})+$/.test(wire) || wire.length > 480) throw new Problem('INVALID_FILENAME');
  let name: string;
  try { name = decodeURIComponent(wire); } catch { throw new Problem('INVALID_FILENAME'); }
  const canonical = encodeURIComponent(name).replace(/[!'()*~]/g, char => '%' + char.charCodeAt(0).toString(16).toUpperCase());
  if (canonical !== wire || Buffer.byteLength(name) > 160 || !/^msgstore.*\.crypt(?:14|15)$/.test(name) ||
      /[\/\\\u0000-\u001f\u007f-\u009f]/u.test(name)) throw new Problem('INVALID_FILENAME');
  return name;
}

const reasons = {
  OK: ['CONFIRMED'], NO_CHANGES: ['UNCHANGED', 'EMPTY', 'UNSTABLE'], PERMISSION_REVOKED: ['TREE_ACCESS_LOST'],
  UPLOAD_ERROR: ['LOCAL_IO', 'NETWORK', 'AUTH', 'INTEGRITY', 'SERVER', 'FGS_RESTRICTED', 'REJECTED']
} satisfies Record<string, string[]>;
const version = z.int().min(1).max(2_100_000_000);
export const eventSchema = z.strictObject({
  event_id: z.string().regex(UUID), occurred_at: z.iso.datetime({ precision: 3 }), app_version_code: version,
  state: z.enum(['OK', 'NO_CHANGES', 'PERMISSION_REVOKED', 'UPLOAD_ERROR']), reason: z.string()
}).refine(event => reasons[event.state].includes(event.reason));
export type HealthEvent = z.infer<typeof eventSchema>;

export function httpsUrl(value: string): URL | undefined {
  try {
    const url = new URL(value);
    if (!/^https:\/\//i.test(value) || /[\s\\#]/.test(value) || /^https:\/\/[^/?#]*@/i.test(value) || url.username || url.password) return undefined;
    return url;
  } catch { return undefined; }
}
export function manifestSchema(origin: string) {
  return z.strictObject({ versionCode: version, versionName: z.string().min(1).max(64),
    apkUrl: z.string().refine(value => httpsUrl(value)?.origin === origin), sha256: z.string().regex(HASH) });
}

export interface Receipt { backup_id: string; sha256: string; size_bytes: number; received_at: string }
export interface Custody extends Receipt { device_id: string; filename: string; storage_relpath: string }
export function receipt(row: Custody): Receipt {
  return { backup_id: row.backup_id, sha256: row.sha256, size_bytes: row.size_bytes, received_at: row.received_at };
}