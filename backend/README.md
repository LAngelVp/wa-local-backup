# Backend de custodia

La API recibe bytes ya cifrados. No interpreta ni descifra copias de WhatsApp. Las únicas rutas son `POST /api/wa-backups`, `POST /api/wa-telemetry` y `GET /api/wa-app/manifest`; las tres requieren HTTPS, `X-Device-Id` y bearer. El nombre **plural** de la primera es el que usa el APK. El detalle de campos, códigos y límites está en [el contrato](../docs/API_CONTRACT.md).

## Preparación

Desde la raíz, en Bash/Git Bash con Node **22.24.0**. No usar Node 24 del sistema para resolver este lockfile. No se necesita Java.

```bash
cd backend
node --version
npm ci --ignore-scripts
npm run typecheck
npm run build
umask 077
[[ -e .env ]] || cp .env.example .env
```

Configurar `.env` solo en el entorno privado. `POSTGRES_PASSWORD` es la contraseña del propietario de desarrollo `wa_owner`; `WA_API_PASSWORD` es **otra**, la del rol limitado `wa_api`. `DATABASE_URL` se usa desde el host por las herramientas de administración (por ejemplo, con usuario `wa_owner`, host `127.0.0.1`, base `wa_backup`); el perfil de API del contenedor utiliza su propia conexión interna como `wa_api`. Proteger los valores con la bóveda y los permisos del sistema; ni la imagen ni Git incluyen `.env`, certificados o respaldos.

## Base de desarrollo

Usar Docker Compose con contenedores Linux. PostgreSQL 16.16 solo publica `127.0.0.1:5432` y persiste en un volumen. Crear el esquema **una sola vez** sobre una base vacía; la migración no borra tablas ni trata una base parcial como un éxito.

```bash
docker compose up -d --wait postgres
npm run migrate
```

Crear el rol de ejecución una sola vez. El grant de actualización sobre `devices.created_at` permite bloquear la fila con `SELECT … FOR UPDATE`; la API no recibe permiso para cambiar tokens ni habilitar dispositivos. Introducir para `wa_api` el valor de `WA_API_PASSWORD` únicamente en el prompt privado de `psql`.

```bash
docker compose exec -T postgres psql -v ON_ERROR_STOP=1 -U wa_owner -d wa_backup \
  -c 'CREATE ROLE wa_api LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE; GRANT USAGE ON SCHEMA public TO wa_api;'
docker compose exec postgres psql -U wa_owner -d wa_backup -c '\password wa_api'
docker compose exec -T postgres psql -v ON_ERROR_STOP=1 -U wa_owner -d wa_backup \
  --single-transaction -f - < sql/runtime_grants.sql
```

## Identidad de dispositivo

El titular genera en una bóveda un UUID canónico en minúsculas y un token aleatorio de **32 bytes**, base64url sin relleno (43 caracteres), y los entrega a Android por un canal privado. No usar contraseñas humanas ni poner el bearer en argumentos, URLs, historial o tickets. La herramienta administrativa recibe el token por stdin; guarda solo el SHA-256 de sus caracteres ASCII. Un alta existente falla en vez de reemplazar la identidad.

```bash
set +x
IFS= read -r -p 'UUID del dispositivo: ' device_id
IFS= read -rs -p 'Token de la bóveda: ' device_token; printf '\n'
printf '%s' "$device_token" | npm run device -- add "$device_id"
unset device_token
```

Para rotar, repetir la lectura oculta con el nuevo token y sustituir `add` por `rotate`; después actualizar el dispositivo. Para revocar: `npm run device -- disable "$device_id"`. No se borra custodia previa. Ninguna de estas operaciones es una ruta HTTP.

## Servicio HTTPS

1. Colocar la cadena de certificados y la clave privada en `private/server-cert.pem` y `private/server-key.pem`, legibles **solo** por los usuarios autorizados (el proceso contenedorizado corre como `node`, UID 1000). El nombre del servidor debe coincidir con el certificado y su CA debe ser de confianza para Android. No desactivar la verificación TLS.
2. Configurar `SMTP_HOST`, `SMTP_PORT`, `SMTP_SECURE`, remitente y destinatario. Con `SMTP_SECURE=false` se exige STARTTLS; con `true` se usa TLS implícito. Usuario y contraseña SMTP son opcionales, pero se configuran juntos. Nunca adjuntar el archivo. Usar cuentas y destinos de prueba durante la aceptación.
3. Configurar `APK_ORIGIN` como un origen HTTPS exacto aprobado. Tras publicar un APK firmado, el operador puede activar `private/release.json` con el esquema de [API_CONTRACT.md](../docs/API_CONTRACT.md) y el SHA-256 **del APK**. Sin archivo se devuelve `404`; un archivo inválido produce `503`. No se sirve el APK ni el volumen de custodia desde Express.

```bash
docker compose --profile api up -d --build api
```

El perfil sirve HTTPS en `127.0.0.1:8443`. En Windows se usa un volumen **Linux**, no un bind mount NTFS para custodia. Para el teléfono hace falta un destino HTTPS accesible desde su red: `127.0.0.1` en Android apunta al propio teléfono. Antes de exponerlo, configurar el ingreso autorizado, TLS también en el enlace a Node y límites del proxy compatibles con 8 GiB más el sobre multipart. La API no confía en un header de proxy para convertir tráfico plano en HTTPS.

En Linux también puede ejecutarse `npm start` con las variables de [.env.example](.env.example), un rol PostgreSQL limitado y un `STORAGE_DIR` absoluto, privado (`0700`), en un volumen con hard links, escritura exclusiva y `fsync` de archivos **y directorios**. En una base remota utilizar un canal PostgreSQL autenticado con verificación de CA/hostname. No compartir el volumen entre bases distintas.

## Custodia y recuperación

- Hasta cuatro cargas activas por instancia. Sin `Content-Length` también se aplican los límites reales. Se mantiene una reserva de espacio y se vuelve a consultar durante el stream. El archivo, el temporal y el manifiesto están en el mismo volumen. El manifest JSON se publica junto al archivo; el acuse solo se construye después de verificar los bytes y solo se envía tras confirmar PostgreSQL.
- Tras un acuse perdido, repetir **los mismos bytes**. `200` devuelve el recibo original para ese dispositivo/hash, incluso con otro nombre, sin crear otro correo. Si disco y fila no concuerdan, no se emite un acuse de duplicado.
- Al arrancar, antes de escuchar o consumir correo, se limpian temporales huérfanos respetando cargas de otras instancias mediante locks de sesión, se comprueban filas contra archivo/manifiesto/hash/tamaño y se aíslan finales no confirmados en `.quarantine`. Un directorio inesperado, una fila incompleta o un volumen sin las garantías necesarias bloquean el arranque. Inspeccionar en privado y recuperar desde una copia conjunta de base y volumen. No borrar evidencia para arrancar.
- El consumidor reclama trabajo con una concesión de dos minutos, envía fuera de la transacción y solo actualiza su propio intento. Tras cinco fallos queda `failed`. La API **no** confirma entrega de SMTP, y una caída después de la aceptación SMTP puede repetir un envío. Monitorizar estados pendientes/fallidos, espacio, política de retención y restauración probada antes de custodiar datos reales.

## Pruebas

`npm test` compila en modo estricto y ejecuta unitarias y contrato HTTPS con bytes aleatorios, certificado generado para loopback y PostgreSQL **16.16 real**. Requiere OpenSSL 3 en el `PATH`. No se envía correo a Internet. Para arrancar un clúster efímero se necesitan `initdb`, `postgres` y `pg_ctl` de esa versión en el mismo directorio:

```bash
pg_init=$(command -v initdb) && pg_bin=$(dirname "$pg_init")
if command -v cygpath >/dev/null; then pg_bin=$(cygpath -aw "${pg_bin:?}"); fi
WA_PG_BIN="${pg_bin:?}" npm test
```

Como alternativa, aprovisionar una **base desechable separada** llamada `wa_test` en `127.0.0.1` y cargar `WA_TEST_DATABASE_URL` desde la bóveda antes de `npm test`. Su usuario debe poder crear y eliminar un esquema de prueba. Cada suite usa un esquema aleatorio; no se usa `DATABASE_URL` como fallback ni se aplican migraciones a la base operacional. Con binarios efímeros se comprueban además los grants del rol de API. Solo unitarias, sin PostgreSQL: `npm run build && node --test test/core.test.mjs`.

En Windows el arnés de prueba sustituye **solo** el `fsync` de directorios, no disponible a través de Node allí; las escrituras y sincronizaciones de archivos, PostgreSQL, migración, HTTPS y comprobaciones de integridad son reales. El ensayo del borde de 8 GiB usa el mismo receptor con un límite reducido y prueba el siguiente byte; no genera un archivo de 8 GiB ni demuestra resistencia a un corte eléctrico.