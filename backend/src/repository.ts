import { randomUUID } from 'node:crypto';
import { mkdir, opendir, rm } from 'node:fs/promises';
import { join } from 'node:path';
import type { Pool, PoolClient } from 'pg';
import { Problem, receipt, unavailable, UUID, verifyIdentity, type Custody, type HealthEvent, type Identity } from './contract.js';
import type { VerifiedFile } from './multipart.js';
import { Storage } from './storage.js';

type DeviceRow = { enabled: boolean; token_sha256: Buffer };
type BackupRow = Omit<Custody, 'received_at'> & { received_at: Date };
const columns = 'backup_id, device_id, sha256, size_bytes::float8, filename, storage_relpath, received_at';
const toCustody = (row: BackupRow): Custody => ({ ...row, received_at: row.received_at.toISOString() });
const lockKey = (id: string) => `wa:stage:${id}`;

async function connection<T>(pool: Pool, action: (client: PoolClient) => Promise<T>): Promise<T> {
  const client = await pool.connect().catch(() => { throw unavailable(); });
  let broken = true;
  try { const result = await action(client); broken = false; return result; }
  finally { client.release(broken); }
}

async function transaction<T>(client: PoolClient, action: () => Promise<T>, undo?: () => Promise<void>): Promise<T> {
  await client.query('BEGIN');
  let result: T;
  try { result = await action(); }
  catch (error) {
    try { await undo?.(); } finally { await client.query('ROLLBACK'); }
    throw error;
  }
  await client.query('COMMIT');
  return result;
}

async function authenticate(db: Pool | PoolClient, identity: Identity, lock: boolean): Promise<void> {
  const result = await db.query<DeviceRow>('SELECT enabled, token_sha256 FROM devices WHERE device_id=$1' + (lock ? ' FOR UPDATE' : ''), [identity.device]);
  verifyIdentity(identity, result.rows[0]);
}

export class Repository {
  constructor(private readonly pool: Pool, readonly storage: Storage) {}
  authenticate(identity: Identity) { return authenticate(this.pool, identity, false); }

  async backup(identity: Identity, receive: (path: string) => Promise<VerifiedFile>) {
    return connection(this.pool, async client => {
      await this.storage.checkSpace();
      const id = randomUUID(), stage = join(this.storage.incoming, id);
      await client.query('SELECT pg_advisory_lock(hashtextextended($1,0))', [lockKey(id)]);
      await mkdir(stage, { mode: 0o700 });
      try {
        const file = await receive(join(stage, 'payload'));
        let owned: Custody | undefined;
        const committed = await transaction(client, async () => {
          await authenticate(client, identity, true);
          const found = await client.query<BackupRow>(`SELECT ${columns} FROM backups WHERE device_id=$1 AND sha256=$2`, [identity.device, file.sha256]);
          if (found.rows[0]) {
            const row = toCustody(found.rows[0]);
            if (row.size_bytes !== file.size_bytes) throw unavailable();
            return { status: 200, row };
          }
          owned = await this.storage.publish(stage, identity.device, file);
          await client.query(`INSERT INTO backups (backup_id,device_id,sha256,size_bytes,filename,storage_relpath,received_at)
            VALUES ($1,$2,$3,$4,$5,$6,$7)`, [owned.backup_id, owned.device_id, owned.sha256, owned.size_bytes, owned.filename, owned.storage_relpath, owned.received_at]);
          return { status: 201, row: owned };
        }, async () => { if (owned) await this.storage.undo(owned); });
        if (committed.status === 200) {
          try { await this.storage.verify(committed.row); } catch { throw unavailable(); }
        }
        return { status: committed.status, body: receipt(committed.row) };
      } finally {
        await rm(stage, { recursive: true, force: true });
        await client.query('SELECT pg_advisory_unlock(hashtextextended($1,0))', [lockKey(id)]);
      }
    });
  }

  async telemetry(identity: Identity, event: HealthEvent): Promise<number> {
    return connection(this.pool, client => transaction(client, async () => {
      await authenticate(client, identity, true);
      const values = [identity.device, event.event_id, event.occurred_at, event.app_version_code, event.state, event.reason];
      const inserted = await client.query(`INSERT INTO telemetry_events (device_id,event_id,occurred_at,app_version_code,state,reason)
        VALUES ($1,$2,$3,$4,$5,$6) ON CONFLICT (device_id,event_id) DO NOTHING`, values);
      if (inserted.rowCount) return 201;
      const match = await client.query(`SELECT 1 FROM telemetry_events WHERE device_id=$1 AND event_id=$2
        AND occurred_at=$3 AND app_version_code=$4 AND state=$5 AND reason=$6`, values);
      if (!match.rowCount) throw new Problem('EVENT_ID_CONFLICT');
      return 200;
    }));
  }

  async reconcile(): Promise<void> {
    await this.storage.init();
    await connection(this.pool, async client => {
      for await (const entry of await opendir(this.storage.incoming)) {
        if (!entry.isDirectory() || !UUID.test(entry.name)) throw unavailable();
        await transaction(client, async () => {
          const lock = await client.query<{ held: boolean }>('SELECT pg_try_advisory_xact_lock(hashtextextended($1,0)) AS held', [lockKey(entry.name)]);
          if (lock.rows[0]?.held) await rm(join(this.storage.incoming, entry.name), { recursive: true, force: true });
        });
      }
      const devices = new Set((await client.query<{ device_id: string }>('SELECT DISTINCT device_id FROM backups')).rows.map(row => row.device_id));
      for await (const entry of await opendir(this.storage.root)) {
        if (entry.name === '.incoming' || entry.name === '.quarantine') continue;
        if (!entry.isDirectory() || !UUID.test(entry.name)) throw unavailable();
        devices.add(entry.name);
      }
      for (const device of devices) await transaction(client, async () => {
        const found = await client.query('SELECT 1 FROM devices WHERE device_id=$1 FOR UPDATE', [device]);
        if (!found.rowCount) throw unavailable();
        const backups = await client.query<BackupRow>(`SELECT ${columns} FROM backups WHERE device_id=$1`, [device]);
        await this.storage.reconcileDevice(device, backups.rows.map(toCustody));
      });
    });
  }
}