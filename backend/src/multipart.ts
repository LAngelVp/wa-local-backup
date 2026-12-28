import busboy from 'busboy';
import { createHash } from 'node:crypto';
import { open } from 'node:fs/promises';
import type { IncomingMessage } from 'node:http';
import { Transform, type Readable } from 'node:stream';
import { decodeFilename, HASH, MAX_BYTES, Problem, unavailable } from './contract.js';

export interface VerifiedFile { filename: string; sha256: string; size_bytes: number }
export async function receive(req: IncomingMessage, path: string, checkSpace: () => Promise<void>, max = MAX_BYTES): Promise<VerifiedFile> {
  let parser: ReturnType<typeof busboy>;
  try {
    parser = busboy({ headers: req.headers, preservePath: true, limits: {
      files: 1, fields: 2, parts: 4, fileSize: max + 1, fieldSize: 65, headerPairs: 32
    } });
  } catch { throw new Problem('INVALID_MULTIPART'); }

  let envelopeBytes = 0;
  const envelope = new Transform({ transform(chunk: Buffer, _encoding, done) {
    envelopeBytes += chunk.length;
    if (envelopeBytes > max + 65_536) done(new Problem('PAYLOAD_TOO_LARGE')); else done(null, chunk);
  } });
  const hash = createHash('sha256');
  const fields = new Map<string, string>();
  let filename: string | undefined, active: Readable | undefined, writing: Promise<void> | undefined;
  let bytes = 0, nextSpaceCheck = 0;
  let failure: Error | undefined;
  const { promise: complete, resolve, reject } = Promise.withResolvers<void>();
  const fail = (error: Error) => { failure ??= error; reject(failure); };
  const malformed = () => fail(new Problem('INVALID_MULTIPART'));
  parser.on('error', malformed).on('filesLimit', malformed).on('fieldsLimit', malformed).on('partsLimit', malformed);
  parser.on('field', (key, value, info) => {
    if (info.valueTruncated || Buffer.byteLength(value) > 64) return fail(new Problem('PAYLOAD_TOO_LARGE'));
    if (info.nameTruncated || fields.has(key) || !['sha256', 'size_bytes'].includes(key)) return malformed();
    fields.set(key, value);
  });
  parser.on('file', (key, source, info) => {
    active = source;
    source.on('error', malformed);
    if (failure || writing || key !== 'file' || info.mimeType !== 'application/octet-stream') { source.resume(); return malformed(); }
    try { filename = decodeFilename(info.filename ?? ''); } catch { source.resume(); return fail(new Problem('INVALID_FILENAME')); }
    source.on('limit', () => fail(new Problem('PAYLOAD_TOO_LARGE')));
    writing = (async () => {
      const handle = await open(path, 'wx', 0o600);
      try {
        if (failure) throw failure;
        for await (const chunk of source) {
          if (failure) throw failure;
          bytes += chunk.length;
          if (bytes > max) throw new Problem('PAYLOAD_TOO_LARGE');
          if (bytes >= nextSpaceCheck) { await checkSpace(); nextSpaceCheck = bytes + 8 * 1024 ** 2; }
          hash.update(chunk);
          await handle.writeFile(chunk);
        }
        if (failure) throw failure;
        await handle.sync();
      } finally { await handle.close(); }
    })().catch(error => fail(error instanceof Problem ? error : unavailable()));
  });
  const disconnected = () => { if (!req.complete) malformed(); };
  req.on('close', disconnected).on('error', malformed);
  envelope.on('error', fail);
  parser.once('close', resolve);
  try {
    if (req.destroyed) malformed(); else req.pipe(envelope).pipe(parser);
    await complete;
    await writing;
    if (failure) throw failure;
    const expected = fields.get('sha256'), size = fields.get('size_bytes');
    if (!filename || !expected || !HASH.test(expected) || size === undefined || !/^(?:0|[1-9][0-9]*)$/.test(size)) throw new Problem('INVALID_MULTIPART');
    if (BigInt(size) > BigInt(max)) throw new Problem('PAYLOAD_TOO_LARGE');
    if (!bytes || Number(size) !== bytes) throw new Problem('SIZE_MISMATCH');
    const digest = hash.digest('hex');
    if (digest !== expected) throw new Problem('HASH_MISMATCH');
    return { filename, size_bytes: bytes, sha256: digest };
  } finally {
    req.unpipe(envelope); envelope.unpipe(parser);
    active?.destroy(failure); envelope.destroy(); parser.destroy();
    await writing;
    req.off('close', disconnected).off('error', malformed);
  }
}