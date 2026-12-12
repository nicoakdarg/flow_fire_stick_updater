# Flow Updater — Fire TV 4K

Aplicación Android TV / Fire OS (`com.nicolas.flowupdater`) pensada para **Amazon Fire TV Stick 4K** que simplifica la actualización de **Personal Flow (Android TV)** directamente desde el televisor.

---

## Objetivo

La aplicación oficial de **Personal Flow** recibe actualizaciones periódicas en Android TV, pero el **Amazon Fire TV Stick** utiliza Fire OS y no cuenta con un marketplace de Android (Google Play Store) que la mantenga actualizada automáticamente ni está disponible en la tienda de Amazon con paridad de versiones. Como resultado, cada actualización obliga a realizar una gestión **100% manual**: buscar versiones nuevas desde otra PC o navegador, descargar APKs o bundles (`.xapk`, `.apkm`), transferirlos al Fire Stick y lidiar con bloqueos web (Cloudflare), descargas incompletas y split APKs.

**Flow Updater** reemplaza esa gestión manual en una interfaz landscape pensada para control remoto (D-Pad / Leanback):

1. Detecta si Personal Flow está instalado actualmente en el Fire Stick y qué versión tiene.
2. Consulta las últimas 10 versiones disponibles desde múltiples repositorios.
3. Descarga el paquete mediante un motor multicapa resistente a bloqueos y cortes de red.
4. Valida la integridad del paquete, filtra los splits adecuados para el hardware del Fire TV e instala la actualización con `PackageInstaller`.

---

## Alcance actual

### Qué incluye

- **Detección del paquete instalado** (`MainActivity.kt`, `AndroidManifest.xml`):
  - Verifica los 6 identificadores conocidos declarados en `<queries>` (`ar.com.flow.androidtv`, `ar.com.personal.flow.tv`, `com.cablevision.flow.androidtv`, `ar.com.cablevision.flow`, `com.flow.tv`, `ar.com.flow.tv`) más búsqueda heurística de apps instaladas.
- **Descubrimiento progresivo de versiones** (`ReleaseRepository.kt`):
  - **Catálogo TV (Aptoide API v7)**: descarga directa en 1 clic (`isDirectDownload = true`). Muestra resultados de inmediato sin esperar al scraping web.
  - **APKPure y APKMirror**: consulta rápida por `OkHttp` con fallback a `WebView` (timeout de 14 s por URL, manejo de errores HTTP/red y polling de DOM).
- **Motor de descarga multicapa e integridad** (`DownloadEngine.kt`):
  - **Capa 1 (`OkHttp`)**: descarga directa usando `User-Agent`, `Referer` y `Cookie` reales capturados del navegador.
  - **Capa 2 (`WebViewDownloadBridge`)**: descarga dentro del contexto Chromium del `WebView` mediante JS `fetch()` + streaming Base64 a disco (hereda sesión, cookies `HttpOnly` y fingerprint TLS, soporta `blob:` y cambio de origen vía `loadDataWithBaseURL` ante restricciones CORS).
  - **Capa 3 (`DownloadManager`)**: fallback nativo con detección temprana de pausas o descargas estancadas.
  - **Validación estricta**: rechaza respuestas HTML/texto/JSON, verifica magic bytes ZIP, valida el *Central Directory* completo con `ZipFile` (detecta archivos truncados) y verifica tamaño/SHA-1 cuando la fuente los provee.
- **Instalación universal de APK y App Bundles** (`ApkInstallerEngine.kt`):
  - Soporta APK standalone y bundles `.xapk` / `.apkm` / `.apks`, leyendo `manifest.json` y `info.json` cuando están presentes.
  - Selecciona el split de CPU según `Build.SUPPORTED_ABIS` en orden de prioridad (rechaza bundles incompatibles) y el bucket DPI más cercano a `densityDpi`.
  - Ejecuta hasta 3 estrategias de instalación (`PackageInstaller.Session` multi-APK, `PackageInstaller.Session` APK único y `ACTION_VIEW` vía `FileProvider`), bloqueando la instalación de `base.apk` suelto cuando el bundle requiere splits nativos o de recursos.
  - Persiste el estado de instalación en `InstallStateStore` (`SharedPreferences`), limpia sesiones huérfanas y ofrece desinstalación guiada (`ACTION_DELETE`) ante conflictos de firma o downgrade.

### Qué queda fuera de alcance (por ahora)

- **Validación criptográfica de firma previa**: cuando Flow *no* está instalado previamente, no compara la huella SHA-256 del certificado firmante del APK contra una firma oficial conocida.
- **Resolución automática de CAPTCHAs**: si APKPure o APKMirror presentan un challenge interactivo de Cloudflare, debe completarse manualmente en el panel `WebView` integrado.
- **Actualizaciones automáticas en segundo plano**: la app funciona bajo demanda cuando el usuario la abre.
- **Tests instrumentados en dispositivo**: la suite actual cubre lógica pura en JVM (`app/src/test/java/com/nicolas/flowupdater/UpdaterUnitTest.kt`); la verificación end-to-end contra Fire OS y las fuentes web en vivo se realiza sobre el dispositivo físico.

---

## Instalación

### Opción 1: Descargar el APK compilado desde GitHub Actions

Cada push a la rama ejecuta el workflow [`.github/workflows/build.yml`](.github/workflows/build.yml) (`gradle testDebugUnitTest assembleDebug`) y sube el artefacto **`FlowUpdater-APK`** (`app-debug.apk`).

1. Ir a la pestaña **Actions** del repositorio en GitHub.
2. Abrir la ejecución más reciente y descargar el artefacto `FlowUpdater-APK`.

### Opción 2: Compilar localmente

**Requisitos** (según [`build.gradle.kts`](build.gradle.kts) y [`app/build.gradle.kts`](app/build.gradle.kts)):
- JDK 17
- Android SDK con `platforms;android-34` y `build-tools;34.0.0` (`minSdk = 24`, `targetSdk = 34`)
- Gradle instalado en el sistema (en CI se utiliza Gradle `8.7`; el repositorio no incluye `gradlew`)

```bash
gradle testDebugUnitTest assembleDebug
```

El APK generado queda en:
`app/build/outputs/apk/debug/app-debug.apk`

### Instalación y uso en Fire TV Stick 4K

1. En el Fire Stick, habilitar **Opciones para desarrolladores** y activar **Depuración ADB** (si se instala por ADB) o **Apps de origen desconocido** (por ejemplo para *Downloader*).
2. Instalar el APK:
   - **Por ADB**:
     ```bash
     adb connect <IP_DEL_FIRE_STICK>:5555
     adb install -r app/build/outputs/apk/debug/app-debug.apk
     ```
   - **Sin PC**: transferir `app-debug.apk` al Fire Stick (vía *Downloader* o gestor de archivos) e instalarlo.
3. Abrir **Flow Updater**, elegir una versión (las marcadas como **Directo 1-Clic** descargan e instalan sin navegador; las de **Navegador** abren el panel interno para pulsar el botón de descarga).
4. La primera vez que instale Flow, aceptar la solicitud del sistema para habilitar **"Instalar aplicaciones desconocidas"** para *Flow Updater*.

---

## Pendientes (Roadmap y Deuda Técnica)

### Features pendientes

- [ ] **Verificación de firma del APK**: validar la huella SHA-256 del certificado firmante del APK descargado antes de iniciar la instalación (especialmente en instalaciones limpias).
- [ ] **Mejor ergonomía D-Pad en WebView**: agregar cursor virtual o accesos rápidos por control remoto para interactuar con páginas complejas de APKPure/APKMirror sin mouse.
- [ ] **Identidad visual Leanback**: agregar `android:banner` e íconos (`mipmap` / `drawable`) dedicados para la grilla principal de Fire OS / Android TV.
- [ ] **Fuentes directas adicionales y extracción inteligente**: reducir la necesidad de navegación manual en APKPure/APKMirror cuando cambie su estructura HTML.
- [ ] **Chequeo periódico opcional**: notificación o aviso cuando haya una versión más nueva que la instalada.

### Deuda técnica

- [ ] **Agregar Gradle Wrapper (`gradlew`)**: incluir `gradle/wrapper/` para garantizar builds reproducibles sin depender de una instalación global de Gradle.
- [ ] **Build de `release` firmado y R8**: configurar `buildTypes.release` con `isMinifyEnabled = true`, reglas ProGuard y esquema de firma para no distribuir siempre `app-debug.apk`.
- [ ] **Modularizar recursos y UI**: mover textos hardcodeados en español a `res/values/strings.xml` y desacoplar la construcción de vistas programáticas de [`MainActivity.kt`](app/src/main/java/com/nicolas/flowupdater/MainActivity.kt).
- [ ] **Ampliar cobertura de pruebas**: sumar tests con `MockWebServer` para `DownloadEngine` y `ReleaseRepository`, y tests instrumentados de `ApkInstallerEngine` en Android/Fire OS.
- [ ] **Endurecer política de red**: reemplazar `android:usesCleartextTraffic="true"` en [`AndroidManifest.xml`](app/src/main/AndroidManifest.xml) por un `network_security_config.xml` restrictivo (o exigir HTTPS estricto si las fuentes lo permiten).

---

## Contribuciones

- Los **forks** son bienvenidos.
- No se aceptan cambios directos al repositorio sin autorización: toda propuesta debe enviarse mediante **Pull Request** hacia `main`, sujeto a validación automática (`build`) y revisión/aprobación de `@nicoakdarg`.
