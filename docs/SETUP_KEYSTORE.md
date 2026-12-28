# Firma persistente del APK en GitHub Codespaces

Guía para el titular del repositorio, **no ejecutada en Fase 0**. Generar la identidad una sola vez, antes de la primera release. Para una app ya distribuida se recupera el JKS original: un keystore nuevo con el mismo alias **no** es la misma firma. No es la clave de WhatsApp ni un token de dispositivo.

## 1. Preparar una sesión privada

En GitHub, abrir el repositorio correcto, **Code > Codespaces** y un Codespace privado, de confianza, con JDK 17 y GitHub CLI. Abrir una terminal **Bash** dedicada y ejecutar los bloques en orden **en esa misma sesión remota**. Si falta `keytool`, elegir un Codespace con la característica Java 17 y reconstruirlo allí. No instalar nada en la PC local. La compilación y firma del APK se harán exclusivamente en Actions; aquí se genera la identidad.

Se necesita permiso de administración de los **Actions repository secrets** del repo elegido. No usar secretos de Codespaces ni del perfil personal. Si GitHub devuelve `403`, detenerse y solicitar la autorización concreta; no pegar tokens en el chat ni en el historial. No compartir pantalla, terminal o logs durante este procedimiento.

```bash
set +x
set -euo pipefail
umask 077
[[ ${CODESPACES:-} == true ]] || { printf '%s\n' 'Se requiere GitHub Codespaces.' >&2; exit 1; }
for tool in keytool java gh base64 cmp sha256sum gpg; do command -v "$tool" >/dev/null; done
java -version
IFS= read -r -p 'Destino exacto (propietario/repositorio): ' repo
[[ $repo == "${GITHUB_REPOSITORY:?}" ]] || { printf '%s\n' 'Repositorio incorrecto.' >&2; exit 1; }
gh repo view "$repo" --json nameWithOwner --jq .nameWithOwner
required=(ANDROID_KEYSTORE_BASE64 KEYSTORE_PASSWORD KEY_ALIAS KEY_PASSWORD)
names=$(gh secret list --repo "$repo" --app actions --json name --jq '.[].name')
for name in "${required[@]}"; do
  if grep -Fxq -- "$name" <<< "$names"; then
    printf 'Ya existe %s. Recuperar la firma original; no generar otra.\n' "$name" >&2
    exit 1
  fi
done
```

Comprobar que `java -version` indica 17 y que no existe una firma histórica ni secretos heredados de organización/entorno que el workflow pudiera usar en su lugar. Si ya hay instalaciones, detenerse aunque la lista esté vacía.

## 2. Generar el JKS

Crear en el gestor de contraseñas dos valores aleatorios **distintos**, de al menos 16 caracteres ASCII cada uno. Introducirlos solo en los prompts ocultos. El directorio privado está fuera del checkout; si existe, `mkdir` falla a propósito para no reemplazar material anterior.

```bash
sign_dir="$HOME/.wa-apk-signing"
mkdir -m 700 -- "$sign_dir"
keystore="$sign_dir/wa-release.jks"
key_alias='wa-backup-release'
IFS= read -rs -p 'Contraseña del almacén: ' store_pass; printf '\n'
IFS= read -rs -p 'Contraseña de la entrada: ' entry_pass; printf '\n'
[[ ${#store_pass} -ge 16 && ${#entry_pass} -ge 16 && $store_pass != "$entry_pass" ]] || exit 1
STORE_PASS="$store_pass" ENTRY_PASS="$entry_pass" keytool -genkeypair \
  -keystore "$keystore" -storetype JKS -alias "$key_alias" \
  -storepass:env STORE_PASS -keypass:env ENTRY_PASS \
  -keyalg RSA -keysize 3072 -sigalg SHA256withRSA -validity 10000 \
  -dname 'CN=Respaldo Android, O=Uso personal'
STORE_PASS="$store_pass" keytool -list -keystore "$keystore" -storetype JKS \
  -storepass:env STORE_PASS -alias "$key_alias"
STORE_PASS="$store_pass" keytool -exportcert -keystore "$keystore" -storetype JKS \
  -storepass:env STORE_PASS -alias "$key_alias" | sha256sum
```

Comprobar que la entrada sea `PrivateKeyEntry`. El último comando devuelve el SHA-256 del certificado público DER: registrar esa **huella de firmante** y el alias en la bóveda para compararlos con futuras releases. En **Settings > Secrets and variables > Actions > Variables**, crear la **variable de repositorio** `ANDROID_SIGNER_SHA256` con solo los 64 dígitos hexadecimales de la huella custodiada, sin espacios, guiones ni dos puntos. No es un quinto Secret ni el SHA-256 del APK, que cambia con cada compilación. Se especifica `-storetype JKS` porque la extensión por sí sola no selecciona el formato.

## 3. Custodiar y verificar una copia independiente

GitHub Secrets no permite recuperar los valores. Antes de activar la firma, cifrar el JKS con una frase adicional guardada en la bóveda, distinta de las dos contraseñas. GnuPG la solicitará por su propio diálogo; no pasarla como argumento ni crear archivos de contraseñas.

```bash
export GPG_TTY="$(tty)"
archive="$sign_dir/wa-release.jks.gpg"
gpg --symmetric --cipher-algo AES256 --output "$archive" "$keystore"
gpg --decrypt "$archive" | cmp - "$keystore"
```

Desde la vista de archivos del Codespace, guardar **solo el archivo `.gpg`** en el almacenamiento privado de recuperación autorizado, fuera de GitHub. Conservar las credenciales de recuperación por separado. Recuperar esa copia desde la bóveda al directorio privado con el nombre `restored.jks.gpg` y comprobar los bytes; no basta con verificar el archivo que aún está en el Codespace.

```bash
gpg --decrypt "$sign_dir/restored.jks.gpg" | cmp - "$keystore"
```

## 4. Convertir y cargar los cuatro Secrets

Base64 es transporte, **no cifrado**. Usar GNU `base64` del Codespace: línea única, sin imprimirla ni escribir un `.b64`. Comprobar el límite de [48 KB por secreto](https://docs.github.com/en/actions/reference/security/secrets#limits-for-secrets) sobre el valor **codificado** y verificar su ida y vuelta antes de enviarlo. Las contraseñas viajan por stdin de `gh`, no en sus argumentos.

```bash
encoded_bytes=$(base64 --wrap=0 "$keystore" | wc -c)
(( encoded_bytes > 0 && encoded_bytes <= 48 * 1024 )) || exit 1
base64 --wrap=0 "$keystore" | base64 --decode | cmp - "$keystore"
base64 --wrap=0 "$keystore" | gh secret set ANDROID_KEYSTORE_BASE64 --repo "$repo" --app actions
printf '%s' "$store_pass" | gh secret set KEYSTORE_PASSWORD --repo "$repo" --app actions
printf '%s' "$key_alias" | gh secret set KEY_ALIAS --repo "$repo" --app actions
printf '%s' "$entry_pass" | gh secret set KEY_PASSWORD --repo "$repo" --app actions
names=$(gh secret list --repo "$repo" --app actions --json name --jq '.[].name')
for name in "${required[@]}"; do grep -Fxq -- "$name" <<< "$names" || exit 1; done
printf '%s\n' 'Los cuatro nombres de Secrets están presentes.'
```

También se pueden comprobar los **nombres** en **Settings > Secrets and variables > Actions > Repository secrets**. La lista no valida los valores; la prueba real será la firma en Actions y la comparación del certificado con la huella custodiada. Si una carga queda a medias, no lanzar el workflow ni repetir la generación: completar únicamente los secretos faltantes con el mismo material recuperado y verificado.

## 5. Cerrar y reutilizar

Solo tras comprobar la recuperación externa y los cuatro nombres, retirar los archivos concretos de esta sesión y eliminar el Codespace privado desde GitHub. No incluir JKS, Base64, contraseñas o archivos de recuperación en Git, artefactos, cachés ni mensajes.

```bash
unset store_pass entry_pass
rm -f -- "$keystore" "$archive" "$sign_dir/restored.jks.gpg"
rmdir -- "$sign_dir"
```

El [workflow de release](../.github/workflows/android-release.yml) decodifica el secreto en un JKS temporal bajo `RUNNER_TEMP`; `KEYSTORE_PATH` es su ruta, **no un quinto Secret**. Proteger `main` y restringir quién puede modificar o ejecutar workflows con acceso a estos Secrets. Desde **Actions > Release Android > Run workflow**, seleccionar `main`. Tras un run verde, el artefacto `android-release-<run_id>-<intento>` contiene solo el APK y su `.sha256`. Para comprobarlo después de extraer ambos en el mismo directorio, ejecutar en Bash `sha256sum --check app-release.apk.sha256`.

La variante debug tiene sufijo `.debug` y no actualiza la release. Para actualizar la release por sideload: mismo `applicationId`, misma clave y `versionCode` superior. Si falta el material o cambia el certificado, detener el lanzamiento; no sustituir la clave ni cambiar la huella esperada para forzar un run verde.