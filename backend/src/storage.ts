import { createHash, randomUUID } from 'node:crypto';
import { createReadStream } from 'node:fs';
import { link, lstat, mkdir, open, opendir, rename, rm, statfs, writeFile } from 'node:fs/promises';
import { basename, dirname, join, resolve } from 'node:path';
import { isDeepStrictEqual } from 'node:util';
import { hasCode, unavailable, UUID, type Custody } from './contract.js';
import type { VerifiedFile } from './multipart.js';

export async function syncDirectory(path: string): Promise<void> {
  const handle = await open(path, 'r');
  try { await handle.sync(); } finally { await handle.close(); }
}

export async function readSmallJson(path: string, limit = 16_384): Promise<unknown> {
  const handle = await open(path, 'r');
  try {
    const info = await handle.stat();
    if (!info.isFile() || info.size > limit) throw unavailable();
    const buffer = Buffer.alloc(limit + 1);
    let length = 0;
    while (length < buffer.length) {
      const { bytesRead } = await handle.read(buffer, length, buffer.length - length);
      if (!bytesRead) break;
      length += bytesRead;
    }
    if (length > limit) throw unavailable();
    return JSON.parse(new TextDecoder('utf-8', { fatal: true }).decode(buffer.subarray(0, length))) as unknown;
  } finally { await handle.close(); }
}

async function privateDir(path: string): Promise<void> {
  await mkdir(path, { mode: 0o700, recursive: true });
  const info = await lstat(path);
  if (!info.isDirectory() || (process.platform !== 'win32' && (info.mode & 0o077) !== 0)) throw unavailable();
}

function relativePath(device: string, received: string, filename: string): string {
  if (!UUID.test(device) || filename !== basename(filename) || filename.includes('\\')) throw unavailable();
  return `${device}/${received.replace(/[-:.]/g, '')}_${filename}`;
}

export class Storage {
  readonly root: string;
  readonly incoming: string;
  private readonly quarantine: string;
  constructor(root: string, private readonly syncDir = syncDirectory) {
    this.root = resolve(root);
    this.incoming = join(this.root, '.incoming');
    this.quarantine = join(this.root, '.quarantine');
  }

  async init(): Promise<void> {
    await privateDir(this.root);
    await privateDir(this.incoming);
    await privateDir(this.quarantine);
    await this.syncDir(this.root);
  }

  async checkSpace(): Promise<void> {
    const info = await statfs(this.root, { bigint: true });
    if (info.bavail * info.bsize < 40n * 1024n ** 2n) throw unavailable();
  }

  async publish(stage: string, device: string, file: VerifiedFile): Promise<Custody> {
    const dir = join(this.root, device);
    await privateDir(dir);
    await this.syncDir(this.root);
    const id = randomUUID();
    for (let time = Date.now(); ; time++) {
      const received = new Date(time).toISOString();
      const relpath = relativePath(device, received, file.filename);
      const row = { backup_id: id, device_id: device, ...file, received_at: received, storage_relpath: relpath };
      const path = join(this.root, relpath);
      try { await link(join(stage, 'payload'), path); }
      catch (error) { if (hasCode(error, 'EEXIST')) continue; throw error; }
      let linkedManifest = false;
      try {
        const sidecar = join(stage, 'manifest');
        await writeFile(sidecar, JSON.stringify(row) + '\n', { mode: 0o600, flush: true });
        try { await link(sidecar, path + '.json'); }
        catch (error) {
          if (!hasCode(error, 'EEXIST')) throw error;
          await rm(path); continue;
        }
        linkedManifest = true;
        await this.syncDir(dir);
        return row;
      } catch (error) {
        if (linkedManifest) await rm(path + '.json');
        await rm(path, { force: true });
        throw error;
      }
    }
  }

  async undo(row: Custody): Promise<void> {
    const path = join(this.root, row.storage_relpath);
    await rm(path + '.json', { force: true }); await rm(path, { force: true });
    await this.syncDir(dirname(path));
  }

  async verify(row: Custody): Promise<void> {
    if (row.storage_relpath !== relativePath(row.device_id, row.received_at, row.filename)) throw unavailable();
    const path = join(this.root, row.storage_relpath);
    const info = await lstat(path);
    if (!info.isFile() || info.size !== row.size_bytes || !(await lstat(path + '.json')).isFile() ||
        !isDeepStrictEqual(await readSmallJson(path + '.json'), row)) throw unavailable();
    const hash = createHash('sha256');
    for await (const chunk of createReadStream(path)) hash.update(chunk);
    if (hash.digest('hex') !== row.sha256) throw unavailable();
  }

  async reconcileDevice(device: string, rows: Custody[]): Promise<void> {
    const dir = join(this.root, device);
    if (!(await lstat(dir)).isDirectory()) throw unavailable();
    const expected = new Set<string>();
    for (const row of rows) {
      await this.verify(row);
      expected.add(basename(row.storage_relpath)); expected.add(basename(row.storage_relpath) + '.json');
    }
    let orphanDir: string | undefined;
    for await (const entry of await opendir(dir)) {
      if (expected.has(entry.name)) continue;
      orphanDir ??= join(this.quarantine, `${device}-${randomUUID()}`);
      await privateDir(orphanDir);
      await rename(join(dir, entry.name), join(orphanDir, entry.name));
    }
    if (orphanDir) { await this.syncDir(orphanDir); await this.syncDir(this.quarantine); await this.syncDir(dir); }
  }
}