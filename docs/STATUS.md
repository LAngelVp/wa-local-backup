# Estado del monorepo

**Actualizado:** 2026-12-28. **Fases 0 y 1 cerradas y aprobadas. En API 34 y 35 pasaron las cuatro pruebas de `ClientDeviceTest`; queda pendiente `realPickerPermissionAndPlatformStop` y la revisión de Fase 2.** Fase 3 no autorizada.

## Checklist y compuertas

- [x] **Fase 0: documentación y memoria.** Especificación funcional, arquitectura, contrato HTTP/SQL, procedimiento de firma, estado y dos guías de agentes sincronizadas. No se generaron fuentes, workflow, APK ni credenciales.
- [x] **Fase 1: esqueleto Android y CI/CD.** Run de release en `main` verde, APK y `.sha256` generados y huella verificada según confirmación expresa del titular.
- [ ] **Fase 2: lógica Android.** Cliente `1.1.0` (`versionCode = 2`) y pruebas implementados. El cierre requiere un run verde de la revisión corregida en API 34/35 y la revisión del titular. No confundir el run anterior de Fase 1 con esta evidencia.
- [ ] **Fase 3: backend y cierre del ciclo.** Requiere cierre de Fase 2 y nueva aprobación. Implementar los tres endpoints, autenticación, DDL, configuración de ejemplo, PostgreSQL con Compose, almacenamiento por dispositivo y correo asíncrono. Salida: demostrar idempotencia, integridad, manejo de fallos y recorrido Android-servidor; registrar evidencias o bloqueos y cerrar el ciclo inicial.

**Fuera del ciclo:** Fase 4 opcional para panel Angular. No se planifica código de Messenger ni de WhatsApp Business.

## Dónde retomar

| Referencia | Qué decide |
| --- | --- |
| [SPEC.md](SPEC.md) | RF-01 a RF-14, aceptación, estados de salud y límites de privacidad. |
| [ARCHITECTURE.md](ARCHITECTURE.md) | Componentes previstos, versiones fijas y fuentes, permisos, restricciones del SO, CI y orden de confirmación. |
| [API_CONTRACT.md](API_CONTRACT.md) | Formato exacto de las peticiones, recibos y errores, manifiestos y DDL de las tres tablas. |
| [SETUP_KEYSTORE.md](SETUP_KEYSTORE.md) | Procedimiento manual de Codespaces para crear, custodiar y verificar el JKS y dar de alta los cuatro Actions Secrets. |
| [AGENTS.md](../AGENTS.md) y [.github/copilot-instructions.md](../.github/copilot-instructions.md) | Reglas de ejecución y de relevo; mismo contenido esencial con enlaces relativos a cada ubicación. |

## Registro de decisiones

| ID | Decisión y motivo |
| --- | --- |
| D-01 | Solo WhatsApp personal y archivos ya cifrados. No root ni claves de WhatsApp: ambos extremos registran el SHA-256 de los bytes opacos. No se promete restauración de chats. |
| D-02 | SAF con consentimiento y concesión persistente de lectura. `BackupSourceProvider` aísla el origen; que el fabricante no exponga el árbol no autoriza pedir `MANAGE_EXTERNAL_STORAGE`. |
| D-03 | Dos muestras separadas por 5 s y verificación posterior de conteo/metadatos. Deduplicación local solo de hashes confirmados para ese destino y restricción remota única por dispositivo/hash; `200` por repetición devuelve el recibo original. |
| D-04 | WorkManager cada 6 h con red, más ejecución manual serializada. El umbral es estricto: más de 50 000 000 bytes. En API 35 la cuota del FGS es acumulada, no un presupuesto nuevo cada 6 h. |
| D-05 | Archivo y manifiesto privados antes del acuse; PostgreSQL registra custodia. El correo se reclama desde la fila confirmada y no condiciona la respuesta HTTP. La telemetría es independiente y se reenvía con el mismo ID. |
| D-06 | Solo Bash/Git Bash; prohibidos CMD y PowerShell. Sin Android Studio ni JDK local. Gradle instalado por `gradle/actions/setup-gradle@v4` en Actions, sin dependencia del JAR de wrapper. |
| D-07 | Sideload con `dev.appmovilback.backup`, firma persistente y `versionCode` creciente. Distinguir la huella del certificado, el hash de cada APK y el de cada respaldo. Un artefacto de CI no es una URL estable para el manifiesto. |
| D-08 | Cambio autorizado el 2026-12-28 antes de crear archivos de Fase 1: `androidx.work:work-runtime-ktx:2.10.0` estable incluye la corrección de `onTimeout` de `dataSync`; Node.js `22.24.0` fija la línea 22 LTS mantenida para el futuro backend. Sustituyen WorkManager 2.9.1 y la línea 20 de Node, respectivamente. La prueba de cuota en API 35 sigue siendo obligatoria en Fase 2. |
| D-09 | Separar calendario, transferencia única y entrega de telemetría: cancelar la transferencia no cancela futuros respaldos. Un 401 bloquea envíos hasta corregir la credencial y un 429 respeta `Retry-After`. Una negativa 413 se conserva separada de `last_confirmed_sha256`. |

## Evidencia de Fase 0

- En Git Bash se comprobaron los 14 requisitos, las tres rutas, los tres ejemplos JSON (incluido el hash de muestra), las tres tablas y las claves de idempotencia documentadas. Se contrastaron el patrón de nombres y el ejemplo de transporte con espacios y UTF-8.
- Se comprobaron la lista documental de permisos y acciones, la correspondencia de versiones entre arquitectura y guías, y la equivalencia del texto de ambos archivos de agentes, salvo sus enlaces relativos.
- Se analizaron los seis bloques de la guía de firma con `bash -n` y los cuatro nombres de Secrets. **No** se ejecutaron esos bloques, no se creó un Codespace ni se configuraron Secrets. El registro no contiene credenciales.
- La validación es documental: no se resolvieron dependencias Gradle/npm, no se compiló ni firmó un APK, no se ejecutó el DDL, no se enviaron archivos ni correo y no se probó ningún dispositivo. La carpeta `.sf/` preexistente queda fuera del proyecto y no se modificó como parte de esta fase.

## Evidencia de Fase 1

- **Android:** [módulo Gradle](../android-app/app/build.gradle.kts), [manifiesto](../android-app/app/src/main/AndroidManifest.xml) y [MainActivity](../android-app/app/src/main/java/dev/appmovilback/backup/MainActivity.kt). La versión inicial de release es `1.0.0` (código `1`); debug usa `.debug` y firma independiente. La pantalla muestra la versión y abre los ajustes del sistema. No se implementó escáner, selección SAF, worker ni tráfico de red.
- **Pipeline:** [android-release.yml](../.github/workflows/android-release.yml) prepara SDK 35, Temurin 17 y Gradle 8.9, comprueba debug sin Secrets y firma release con un JKS temporal. Exige coincidencia con `ANDROID_SIGNER_SHA256`; los únicos archivos publicables son `app-release.apk` y `app-release.apk.sha256`.
- **Comprobado en Git Bash:** los dos pins precedieron a los archivos nuevos; las siete coordenadas de la app coinciden con la arquitectura. Se analizaron cinco XML, los seis permisos del manifiesto fuente, el launcher, el tipo del servicio y la correspondencia de IDs/recursos con ViewBinding. No es una prueba de AAPT, del manifiesto fusionado ni del renderizado en Android.
- **Comprobado para CI:** YAML estructurado, `actionlint 1.7.7` y `bash -n` de los cuatro pasos de shell. Con bytes e informes sintéticos se comprobaron limpieza del temporal, error de build simulado, rechazo de alias ausente, Base64 inválido y huella ausente/distinta/múltiple; también la comparación válida y el checksum. Estos ensayos no ejecutaron Gradle ni el verificador criptográfico de Android.
- **Cierre confirmado por el titular:** el workflow Release Android en `main` terminó correctamente y publicó `app-release.apk` y `app-release.apk.sha256` con huella verificada. La confirmación no incluía URL/ID del run, SHA del commit ni el digest literal; no se atribuye al agente una descarga o verificación independiente del artefacto.

## Evidencia de Fase 2

- **Cliente:** [SafPermissionManager.kt](../android-app/app/src/main/java/dev/appmovilback/backup/SafPermissionManager.kt) gestiona consentimiento, concesión persistente y consultas SAF de solo lectura. [BackupScanner.kt](../android-app/app/src/main/java/dev/appmovilback/backup/BackupScanner.kt) comprueba estabilidad antes y después de copiar, deduplica por destino y limpia temporales privados. [ApiClient.kt](../android-app/app/src/main/java/dev/appmovilback/backup/ApiClient.kt) envía multipart por streaming, comprueba los recibos y separa la descarga del APK de la autenticación de la API. El diagnóstico permite configurar, seleccionar carpeta, ejecutar ahora, consultar actualización, abrir batería y desconectar.
- **Persistencia y ejecución:** token protegido con Android Keystore; DataStore guarda la URI, acuses y eventos con ID estable (hasta 64 pendientes por destino). El disparador de 6 h y el botón manual comparten una transferencia única. Por encima de 50 000 000 bytes se solicita FGS `dataSync` antes de copiar; hay cancelación, presupuesto conservador y recuperación de temporales. No se modificó el contrato, no se implementó backend ni se usaron copias reales.
- **Ejecutado localmente en Git Bash:** análisis sintáctico de 11 fuentes Kotlin, análisis de seis XML Android y cruce de los dos layouts con ViewBinding; se contrastaron los seis permisos, los tres endpoints, las tres partes multipart, los 12 pares estado/motivo y vectores sintéticos de hash y codificación de nombre. Se comprobaron APIs de las versiones publicadas, `actionlint 1.7.7`, `bash -n`, el rechazo del driver fuera de Actions y el rechazo de informes ausentes. Son comprobaciones estáticas y del driver, no pruebas de ejecución del cliente.
- **Preparadas, no ejecutadas localmente:** [7 pruebas JVM](../android-app/app/src/test/java/dev/appmovilback/backup/BackupScannerTest.kt), [4 pruebas instrumentadas de contrato/persistencia](../android-app/app/src/androidTest/java/dev/appmovilback/backup/ClientDeviceTest.kt) y [1 prueba instrumentada de plataforma](../android-app/app/src/androidTest/java/dev/appmovilback/backup/AndroidPlatformTest.kt), con un escenario distinto para cada API. Esta última exige revocación SAF en API 34 y parada por cuota del sistema con limpieza en API 35. El runner no acepta suites omitidas. No se ejecutó Gradle, JUnit, un emulador ni la firma de Fase 2 localmente.

**CI, run #3:** el titular reportó salida `124` en ambas APIs tras iniciar el daemon ADB, antes de ejecutar Gradle. El script anterior esperaba 180 s en `adb wait-for-device` y no imprimía el log del emulador al fallar. El mensaje de ADB no identifica por sí solo si la causa fue KVM, gráficos u otro problema de arranque.

- **Corrección:** el [workflow](../.github/workflows/android-release.yml) ejecuta las JVM antes del AVD en cada API. El [driver](../android-app/ci/platform-check.sh) exige las siete JVM correctas, comprueba KVM y aceleración, inicia ADB y usa arranque en frío con `swiftshader_indirect`. El presupuesto de arranque es de 720 s, con consultas individuales acotadas. Si falla desde el lanzamiento, el grupo «Diagnóstico del AVD» muestra el log y los dispositivos ADB sin reemplazar el código de error.
- **Comprobado en Git Bash:** `bash -n`, `actionlint 1.7.7`, orden de pasos y `git diff --check`. Con dobles se reprodujo el `124` silencioso anterior y se comprobaron cuatro rutas corregidas: arranque tardío con gestor de paquetes inicialmente no disponible, timeout `124`, proceso terminado con `37` y fallo posterior con `43`. Se comprobaron los flags, la captura de ambos flujos y el volcado en los fallos incluso si el diagnóstico ADB también falla. Ese ensayo local no ejecutó Gradle, KVM ni un AVD real.

**Compilación posterior:** según el titular, el paso JVM previo al AVD llegó a `:app:compileDebugKotlin` y falló con `state` no resuelto y `Any` donde se requería `Reason`. En [BackupWorker.kt](../android-app/app/src/main/java/dev/appmovilback/backup/BackupWorker.kt), la operación de encolar telemetría ya no aporta el valor de la rama de cancelación: tras intentar registrarla, se relanza la excepción original. Tanto el motivo del escaneo como el que se persiste tienen tipo explícito `Reason`. No cambian los estados de salud ni la política de reintentos.

Se comparó esa rama antes y después y se revisaron las 11 fuentes Kotlin de Fase 2 (8 de la app, 1 JVM y 2 instrumentadas), incluidos los resultados de `try` y las cláusulas `finally`. No se encontró otro caso del mismo patrón. Esta comprobación es estática; no se ejecutaron el compilador Kotlin, JUnit ni un AVD con la corrección local.

**Arranque del AVD:** según el diagnóstico reportado por el titular, en API 34 y 35 el emulador no reconoció `phase2` porque no encontró `phase2.ini`. El [driver](../android-app/ci/platform-check.sh) exporta `ANDROID_USER_HOME="$HOME/.android"` y `ANDROID_AVD_HOME="$HOME/.android/avd"` para ambas herramientas, crea el directorio antes de `avdmanager create avd` y detiene el arranque si no existe `$ANDROID_AVD_HOME/phase2.ini`. Pasaron `bash -n android-app/ci/platform-check.sh` y `git diff --check` en Git Bash; no se arrancó un AVD localmente.

**Fixture en API 34/35:** después de arrancar ambos AVD, Actions denegó la escritura del `msgstore-fixture.db.crypt15` sintético en `/sdcard/Android/media/…` (`Operation not permitted`), según el titular. El driver conserva la carpeta que acepta el selector de producción. Solo en el AVD depurable, sin WhatsApp y con usuario Android 0, usa `adb root` para crear el fixture en el almacenamiento subyacente `/data/media/0` (3 bytes en API 34; 805306368 bytes en API 35). Después ejecuta `adb unroot` y exige UID `2000` antes de la instrumentación. La app y el test siguen usando el permiso SAF real, sin root ni cambios Kotlin.

Pasaron `bash -n android-app/ci/platform-check.sh` y `git diff --check`. Con dobles Bash de ADB se comprobaron las dos ramas y que el driver se detiene si no recupera UID `2000`. No se ejecutó el nuevo sembrado en un emulador local.

**Selector SAF:** el titular confirmó que ambos AVD llegaron a la instrumentación y pasaron 4/5 pruebas por API. La restante falló en el helper `click` de [AndroidPlatformTest.kt](../android-app/app/src/androidTest/java/dev/appmovilback/backup/AndroidPlatformTest.kt); el mensaje `Required value was null` no identifica cuál de sus cuatro llamadas agotó la espera. Una discrepancia comprobada: el test solo buscaba `action_menu_select` para elegir la carpeta, mientras que el pie del selector AOSP usa `android:id/button1` en Android 14 y 15.

- **Ajuste del test:** espera por separado la pantalla de la app, su consentimiento, DocumentsUI y el permiso del sistema. Si la pista inicial no muestra `Databases`, abre el almacenamiento interno por el menú y recorre `Android/media/com.whatsapp/WhatsApp/Databases`. Distingue «Usar esta carpeta» de «Permitir» y comprueba la autoridad, el ID completo del árbol, la concesión persistida y el archivo sintético. Si falta un control, el error identifica el paso, el paquete y hasta 16 IDs visibles, sin volcar datos del formulario.
- **Validación local:** sintaxis Kotlin analizada con Tree-sitter y `git diff --check` correctos. Se cotejaron las APIs de UI Automator `2.3.0`, los recursos AOSP 14/15 y las etiquetas EN/ES. La ruta coincide con el fixture de CI y las ramas de revocación y parada por cuota no cambiaron. No se compiló ni se ejecutó el test corregido localmente; el 4/5 corresponde al run anterior.

## Próximo paso

1. Verificar en Actions la revisión corregida del selector: debe conceder el árbol correcto y completar las cinco pruebas instrumentadas en ambas APIs. Para revisión manual sin publicar release, usar **`platform_checks`** sobre esa revisión.
2. Registrar aquí URL/ID, SHA del commit y resultado de ambas APIs; revisar fallos de compilación, ejecución o límites del dispositivo si los hay. No sustituir esta evidencia por el run verde de Fase 1. La prueba contra el backend real corresponde a la integración posterior, no a estas fixtures.
3. **Detenerse para revisión del titular.** Ni la implementación ni un run verde autorizan por sí mismos iniciar la Fase 3.