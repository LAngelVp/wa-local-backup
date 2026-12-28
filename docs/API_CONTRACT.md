# Contrato HTTP y de persistencia

**Versión 1, especificada en Fase 0.** Este documento es la referencia común para el cliente de Fase 2 y el servidor de Fase 3. No hay endpoints ni migraciones ejecutados en Fase 0. Los ejemplos son sintéticos.

## Reglas comunes

- Solo HTTPS. Las tres rutas requieren exactamente un `X-Device-Id: <uuid>` y un `Authorization: Bearer <token>`; el dispositivo de la petición se obtiene exclusivamente de esos headers. Sin registro público, parámetros de consulta, cookies ni tokens en URLs. Rechazar headers de identidad ambiguos antes de consumir el cuerpo.
- El operador aprovisiona un UUID canónico en minúsculas y un token aleatorio de 32 bytes codificado en base64url sin relleno (43 caracteres). PostgreSQL conserva únicamente el SHA-256 de los caracteres ASCII del token. Verificar el digest en tiempo constante, comprobar que el dispositivo esté habilitado y no revelar qué dato falló. Rotar por dispositivo fuera de banda.
- Respuestas `application/json`, UTF-8 y `Cache-Control: no-store`; fechas UTC RFC 3339 con `Z`. En JSON, tamaños y códigos de versión son enteros, nunca cadenas. Los hashes en la interfaz HTTP son exactamente 64 caracteres `[0-9a-f]`.
- Error estable: `{"error":{"code":"HASH_MISMATCH","message":"El contenido no coincide con el hash declarado."}}`. El cliente decide por HTTP y `code`, no por el mensaje. Nunca incluir trazas, rutas físicas ni credenciales.

| HTTP | `error.code` común | Conducta del cliente |
| --- | --- | --- |
| `401` | `UNAUTHORIZED`: identidad ausente, repetida, inválida, desconocida o deshabilitada. Incluir `WWW-Authenticate: Bearer`. | Detener reintentos automáticos hasta corregir credenciales. |
| `413` | `PAYLOAD_TOO_LARGE`: se superó un límite de tamaño. | No repetir el mismo cuerpo. |
| `415` | `UNSUPPORTED_MEDIA_TYPE`: tipo o codificación del cuerpo no admitidos. | Corregir el cliente. |
| `429` | `RATE_LIMITED`: cuota temporal. Incluir `Retry-After` en segundos. | No reintentar antes de ese plazo. |
| `500`, `503` | `INTERNAL_ERROR`, `UNAVAILABLE`, respectivamente; `503` incluye indisponibilidad temporal de disco o base de datos. | Backoff acotado, sin asumir que un `5xx` revierte un commit ya efectuado. |

Un timeout de transporte, una desconexión o un `408` del proxy no son acuses; repetir con la misma identidad lógica. Un `400` indica petición inválida, no un duplicado. Sin compresión del cuerpo de petición. No exponer almacenamiento de respaldos como contenido estático.

## POST /api/wa-backups

`Content-Type: multipart/form-data; boundary=...`. Exactamente tres partes, sin repetidas ni adicionales; se acepta cualquier orden. No es obligatorio `Content-Length`. El digest y los límites se aplican al archivo binario, no al envoltorio multipart.

| Parte | Tipo | Obligación |
| --- | --- | --- |
| `file` | Archivo `application/octet-stream` | Bytes cifrados sin transformación. `filename` de `Content-Disposition` es el nombre original, nunca una ruta. |
| `sha256` | Campo de texto ASCII | SHA-256 del archivo completo en hexadecimal minúsculo. |
| `size_bytes` | Campo de texto ASCII | Entero decimal positivo sin signo, espacios ni ceros iniciales. Mínimo 1; máximo inclusivo 8 GiB (8 589 934 592 bytes). |

El nombre original debe coincidir por completo con `^msgstore.*\.crypt(14|15)$`, como en [SPEC.md](SPEC.md), y ocupar hasta 160 bytes UTF-8. En el parámetro `filename`, el cliente deja literales solo letras y dígitos ASCII, punto, guion y guion bajo; representa los demás bytes como `%HH` hexadecimal. Así, `msgstore copia.db.crypt15` viaja como `msgstore%20copia.db.crypt15`; los nombres convencionales no cambian. El servidor valida la representación y decodifica **una sola vez** sin normalizar el nombre. Rechazar escapes o UTF-8 inválidos, separadores de ruta, NUL y controles, tanto en el parámetro como en el nombre recuperado. Validar antes de cualquier operación que quite directorios; nunca aceptar una ruta convirtiéndola en un basename. Limitar los campos de texto a 64 bytes cada uno; limitar también cabeceras, concurrencia, duración y espacio libre. El proxy debe permitir el tamaño del archivo **más** el pequeño sobre multipart.

**Recepción:** autenticar, transmitir con `busboy` a un temporal privado en el mismo volumen de `STORAGE_DIR`, con contrapresión, conteo real y SHA-256 simultáneo. Esperar tanto el fin válido de multipart como el cierre correcto de la escritura. Un stream truncado por límite no es un archivo completo. Verificar incluso en reintentos que declaran un hash ya conocido. Temporal, manifiesto y registro siguen el orden de publicación descrito en [ARCHITECTURE.md](ARCHITECTURE.md).

| HTTP | Resultado específico |
| --- | --- |
| `201` | Primera copia confirmada para `(device_id, sha256)`; el correo queda pendiente sin retrasar la respuesta. |
| `200` | Ya existe esa copia íntegra para el dispositivo. Devolver el **mismo recibo original**, sin sobrescribir ni crear otro correo, incluso si el nombre enviado era distinto. |
| `400` | `INVALID_MULTIPART` (estructura, campo o valor inválido), `INVALID_FILENAME`, `SIZE_MISMATCH` (conteo distinto o archivo vacío) o `HASH_MISMATCH` (digest distinto). Descartar el temporal. Un exceso del límite de bytes usa `413`. |

Recibo de `201` y `200` (campos obligatorios, sin rutas ni tokens). `backup_id` es UUID, `size_bytes` es el conteo del servidor y `received_at` es el instante de recepción original. El cliente compara hash y tamaño con su instantánea **antes** de actualizar DataStore.

```json
{
  "backup_id": "5f61cf34-96fc-4dcf-946d-5251ac636946",
  "sha256": "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
  "size_bytes": 3,
  "received_at": "2026-12-28T12:00:00.000Z"
}
```

Guardar el binario en `STORAGE_DIR/<device_id>/<timestamp>_<filename>` y su manifiesto en la misma ruta con `.json` añadido. `timestamp` es UTC del servidor en formato `YYYYMMDDTHHMMSSmmmZ` (milisegundos); si la ruta está ocupada, reservar un nuevo instante, nunca reemplazar. El JSON privado contiene exactamente los campos del recibo más `device_id`, `filename` (nombre original validado) y `storage_relpath` (ruta relativa bajo `STORAGE_DIR`). No confundirlo con el manifiesto de actualización del APK: su distribución es independiente y la consulta de versión también exige autenticación.

## POST /api/wa-telemetry

`Content-Type: application/json`, máximo 8 KiB. Objeto estricto validado con Zod, sin claves adicionales ni nulos. Campos obligatorios: `event_id` (UUID canónico generado una vez por el cliente), `occurred_at` (instante UTC con precisión de milisegundos), `app_version_code` (entero 1 a 2 100 000 000), `state` y `reason` (literales de la tabla). No enviar nombre de archivo, URI, contenido, token ni mensajes de excepción.

| `state` | `reason` admitido |
| --- | --- |
| `OK` | `CONFIRMED` |
| `NO_CHANGES` | `UNCHANGED`, `EMPTY`, `UNSTABLE` |
| `PERMISSION_REVOKED` | `TREE_ACCESS_LOST` |
| `UPLOAD_ERROR` | `LOCAL_IO`, `NETWORK`, `AUTH`, `INTEGRITY`, `SERVER`, `FGS_RESTRICTED`, `REJECTED` |

Si no hubo envíos ni errores y se descartó algún candidato inestable, usar `UNSTABLE`; sin candidatos, `EMPTY`; en los demás casos sin cambios, `UNCHANGED`. `REJECTED` incluye nombre no transportable o tamaño superior al límite. El orden de prioridad entre estados es el de [SPEC.md](SPEC.md).

```json
{
  "event_id": "3c365c6f-e945-4bf8-a338-96bdf967ed82",
  "occurred_at": "2026-12-28T13:00:00.000Z",
  "app_version_code": 1,
  "state": "NO_CHANGES",
  "reason": "UNCHANGED"
}
```

`201` al insertar y `200` si se repiten los mismos valores para `(device_id, event_id)`, con cuerpo `{"event_id":"3c365c6f-e945-4bf8-a338-96bdf967ed82"}` en ambos casos. `409 EVENT_ID_CONFLICT` si el mismo ID se reutiliza con otros valores; `400 INVALID_EVENT` para JSON mal formado o esquema inválido. El tiempo de recepción del servidor se registra por separado del reloj del teléfono.

## GET /api/wa-app/manifest

Sin cuerpo. `200` devuelve exactamente `versionCode` (entero positivo hasta 2 100 000 000, creciente), `versionName` (texto de 1 a 64 caracteres), `apkUrl` (URL HTTPS absoluta de un origen de distribución aprobado, sin credenciales embebidas) y `sha256` (del **APK firmado**, no del respaldo). `404 MANIFEST_NOT_PUBLISHED` si no hay versión publicada; `503 UNAVAILABLE` si la configuración publicada es ilegible o inválida. Una versión igual o anterior también se sirve con `200`; el cliente decide no actualizar.

```json
{
  "versionCode": 2,
  "versionName": "1.1.0",
  "apkUrl": "https://releases.example.invalid/android/app-2.apk",
  "sha256": "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
}
```

El operador publica primero el APK comprobado en un alojamiento HTTPS estable y solo después activa el manifiesto en el backend. Un artefacto temporal de Actions no es una URL de distribución. El archivo APK no necesita el bearer de la API; nunca reenviarlo al alojamiento de descargas. No se añade un cuarto endpoint.

## Esquema PostgreSQL

DDL normativo para PostgreSQL 16; en la Fase 3 se materializará en `backend/sql/001_init.sql`. El cuerpo del respaldo queda fuera de PostgreSQL. Las claves foráneas no deben borrar evidencia en cascada; para retirar un dispositivo se deshabilita su acceso.

```sql
CREATE TABLE devices (
    device_id uuid PRIMARY KEY,
    token_sha256 bytea NOT NULL UNIQUE CHECK (octet_length(token_sha256) = 32),
    enabled boolean NOT NULL DEFAULT true,
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE backups (
    backup_id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    device_id uuid NOT NULL REFERENCES devices(device_id) ON DELETE RESTRICT,
    sha256 text NOT NULL CHECK (sha256 ~ '^[0-9a-f]{64}$'),
    size_bytes bigint NOT NULL CHECK (size_bytes BETWEEN 1 AND 8589934592),
    filename text NOT NULL CHECK (octet_length(filename) <= 160 AND
      filename ~ '^msgstore.*[.]crypt(14|15)$' AND filename !~ '[[:cntrl:]]' AND
      position('/' in filename) = 0 AND position(chr(92) in filename) = 0),
    storage_relpath text NOT NULL UNIQUE,
    received_at timestamptz(3) NOT NULL,
    mail_state text NOT NULL DEFAULT 'pending'
        CHECK (mail_state IN ('pending', 'sending', 'sent', 'failed')),
    mail_attempts integer NOT NULL DEFAULT 0 CHECK (mail_attempts >= 0),
    mail_due_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (device_id, sha256)
);

CREATE TABLE telemetry_events (
    device_id uuid NOT NULL REFERENCES devices(device_id) ON DELETE RESTRICT,
    event_id uuid NOT NULL,
    occurred_at timestamptz(3) NOT NULL,
    received_at timestamptz NOT NULL DEFAULT now(),
    app_version_code integer NOT NULL CHECK (app_version_code BETWEEN 1 AND 2100000000),
    state text NOT NULL,
    reason text NOT NULL,
    PRIMARY KEY (device_id, event_id),
    CHECK ((state = 'OK' AND reason = 'CONFIRMED') OR
           (state = 'NO_CHANGES' AND reason IN ('UNCHANGED', 'EMPTY', 'UNSTABLE')) OR
           (state = 'PERMISSION_REVOKED' AND reason = 'TREE_ACCESS_LOST') OR
           (state = 'UPLOAD_ERROR' AND reason IN
               ('LOCAL_IO', 'NETWORK', 'AUTH', 'INTEGRITY', 'SERVER', 'FGS_RESTRICTED', 'REJECTED')))
);

CREATE INDEX telemetry_device_time ON telemetry_events (device_id, received_at DESC);
CREATE INDEX backups_mail_due ON backups (mail_due_at) WHERE mail_state IN ('pending', 'sending');
```

**Aceptación en Fase 3:** verificar el límite exacto y el siguiente byte, hash fallido pese a existir el digest declarado, multipart incompleto, mismo hash en dispositivos distintos, carrera y repetición tras acuse perdido, pares de salud inválidos, repetición y conflicto de evento, manifiesto ausente y SMTP caído. Ninguna prueba necesita datos reales de WhatsApp.