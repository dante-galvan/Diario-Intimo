# Auditoría y corrección de AdMob — Diario Íntimo

App: `com.secretdiarywithlock.app`
Rama: `fix/admob-compliance`
Fecha: 2026-12-06
SDK publicitario: **Google Mobile Ads Next-Gen** (`com.google.android.libraries.ads.mobile.sdk:ads-mobile-sdk`), no el SDK clásico de `com.google.android.gms:play-services-ads`.

---

## 1. Versiones verificadas

| Componente | Versión |
|---|---|
| Android Gradle Plugin | 8.13.2 |
| Gradle | 8.14.1 |
| Kotlin | 2.3.10 |
| Jetpack Compose BOM | 2026.02.01 |
| Google Mobile Ads SDK (Next-Gen) | 1.5.0 |
| compileSdk / targetSdk / minSdk | 36 / 36 / 24 |
| Java/JVM target | 11 |

Fuentes: `gradle/libs.versions.toml`, `app/build.gradle.kts`, `gradle/wrapper/gradle-wrapper.properties`.

---

## 2. Tabla de llamadas publicitarias (estado original auditado)

Las líneas son las del código **antes** de esta corrección.

| Archivo | Línea | Tipo | Qué la dispara | ¿Seguro? |
|---|---:|---|---|---|
| `ui/ads/AdMobConfig.kt` | 21 | `USE_TEST_ADS = false` | Constante fija | **No.** Un build DEBUG seguía solicitando unidades de producción. |
| `ui/ads/AdMobConfig.kt` | 24–26 | IDs de producción | Constantes | Sí, pero se usaban también en depuración. |
| `ui/ads/AdMobConfig.kt` | 29–30 | IDs de prueba | Constantes | El banner de prueba era `9214589741` (adaptativo), no el requerido `6300978111`. |
| `ui/ads/AdMobInitializer.kt` | 73–75 | `MobileAds.initialize` | `MainActivity.onCreate` | **No.** Se inicializaba siempre, incluso antes del PIN/biometría. |
| `ui/ads/AdMobInitializer.kt` | 80 | `startPreloading()` | Fin de inicialización | Riesgo: precarga de intersticial al arrancar, también con la app bloqueada. |
| `MainActivity.kt` | 53 | Inicialización del SDK | `onCreate` | **No.** Actividad publicitaria antes del desbloqueo. |
| `MainActivity.kt` | 55 | `bindActivity(this)` | `onCreate` | **No.** El gestor guardaba una actividad y un observador de ciclo de vida. |
| `ui/ads/BannerAdView.kt` | 58 | `AdView(context)` | Composición | Aceptable, pero el `AdView` no se recreaba de forma controlada por ancho y el callback usaba la Activity. |
| `ui/ads/BannerAdView.kt` | 65–72 | `loadAd` | `LaunchedEffect(adUnitId, adWidthDp)` | Aceptable en sí; sin protección explícita ante callbacks tras `destroy()`. |
| `ui/ads/InterstitialAdManager.kt` | 61 | `ACTIONS_PER_INTERSTITIAL = 3` | Contador de acciones | **No.** Disparador por conteo de clics/interacciones. |
| `ui/ads/InterstitialAdManager.kt` | 64 | `EDITOR_TRIGGER_MS = 3 min` | Temporizador en el editor | **No.** Disparador por tiempo de permanencia y muestra mientras se escribe. |
| `ui/ads/InterstitialAdManager.kt` | 75 | `MIN_INTERVAL_BETWEEN_ADS_MS = 5 s` | Cooldown | **No.** Muy inferior a los 120 s exigidos; sin periodo de gracia. |
| `ui/ads/InterstitialAdManager.kt` | 78 | Buffer de precarga 2 | Inicialización | Solicitud doble innecesaria. |
| `ui/ads/InterstitialAdManager.kt` | 233–247 | `onRelevantAction` | Tercer clic "relevante" en Home/editor/calendario/ajustes | **No.** Contador de interacciones genéricas. |
| `ui/ads/InterstitialAdManager.kt` | 255–337 | `showIfPossible` → `ad.show(activity)` | Contador o temporizador de 3 min | **No.** Podía mostrarse al escribir, al volver del editor, en Ajustes o al salir. |
| `ui/ads/InterstitialAdManager.kt` | 345–365 | Ticker de 3 minutos + `delay(30 s)` | Entrada al editor | **No.** Temporizador propio y repetición. |
| `ui/navigation/AppNavigation.kt` | 89 | Intersticial tras cambiar filtro | Clic en filtro | **No.** Interacción genérica. |
| `ui/navigation/AppNavigation.kt` | 92 | Intersticial al abrir entrada | Clic en tarjeta | **No.** Entrada/lectura de contenido privado. |
| `ui/navigation/AppNavigation.kt` | 97 | Intersticial al crear entrada | Clic en "nueva entrada" | **No.** Inicio de escritura. |
| `ui/navigation/AppNavigation.kt` | 103 | Intersticial al abrir calendario | Clic en calendario | **No.** Navegación/calendario. |
| `ui/navigation/AppNavigation.kt` | 108 | Intersticial al abrir Ajustes | Clic en Ajustes | **No.** Ajustes. |
| `ui/navigation/AppNavigation.kt` | 126–127 | `setEditorActive(true/false)` | Entrada/salida del editor | **No.** Temporizador de permanencia en pantalla. |
| `ui/navigation/AppNavigation.kt` | 156 | Intersticial al salir del editor | Botón Atrás | **No.** Salida de escritura y botón Atrás. |
| `ui/navigation/AppNavigation.kt` | 172, 177 | Intersticial al abrir/volver del calendario | Navegación | **No.** Calendario y botón Atrás. |
| `ui/navigation/AppNavigation.kt` | 210 | Intersticial al volver de Ajustes | Botón Atrás | **No.** Ajustes y botón Atrás. |
| `ui/screens/EditorScreen.kt` | 563 | Banner | Composición del editor | **No.** Banner junto a campos de texto/teclado y botones de exportar. |
| `ui/screens/HomeScreen.kt` | 261 | Banner | Composición de Home | Permitido, pero sin separación mínima ni slot reservado. |
| `ui/screens/CalendarScreen.kt` | 233 | Banner | Composición del calendario | Permitido, con el mismo problema de separación. |
| `ui/screens/SettingsScreen.kt` | 249 | Banner | Composición de Ajustes | Permitido, con el mismo problema de separación. |
| `ui/ads/InterstitialAdManager.kt` | 395–408 | Callbacks de precarga | SDK | Sin control de duplicados ni política de reintento. |

### Resumen de riesgos del estado original

- **Intersticial por contador:** 3 clics en acciones variadas (filtros, abrir entradas, navegar) → `show()`.
- **Intersticial por temporizador:** 3 minutos dentro del editor, con reintento cada 30 s → `show()` **mientras el usuario escribe**.
- **Intersticial en momentos prohibidos:** salida del editor, salida de Ajustes, salida del calendario, entrada/salida de pantallas y botón Atrás.
- **Cooldown insuficiente:** 5 s, sin gracia de sesión y sin bandera `isShowing` única.
- **DEBUG con IDs reales:** `USE_TEST_ADS = false` y el App ID real fijo en el manifest.
- **Banner en el editor:** cerca de campos de texto, teclado y botones de exportación.
- **Banners sin separación visual mínima ni slot estable:** el banner aparecía después de cargar, desplazando controles bajo el dedo.

---

## 3. Contadores, temporizadores, gestos y listeners que influían en anuncios

| Elemento | Ubicación original | Influencia | Estado final |
|---|---|---|---|
| `actionCount` / `onRelevantAction` | `InterstitialAdManager.kt:87,233` | Tercer clic → intersticial | **Eliminado** |
| Ticker de 3 min + `delay` | `InterstitialAdManager.kt:345–365` | Tiempo en editor → intersticial | **Eliminado** |
| `setEditorActive` + `DisposableEffect` | `AppNavigation.kt:125–128` | Abría/cerraba la ventana de 3 min | **Eliminado** |
| `bindActivity` + `LifecycleEventObserver` | `MainActivity.kt:55`, manager | Medía tiempo y mostraba desde el ticker | **Eliminado** |
| `pointerInput` global | `MainActivity.kt:152–159` | Solo renueva el auto-lock; nunca anuncios | **Se conserva sin relación con anuncios** |
| `session.registerInteraction()` | `MainActivity.kt:86` | Auto-lock, no anuncios | **Se conserva** |
| Listeners de filtros/navegación | `AppNavigation.kt` | Envolvían la navegación en `onRelevantAction` | **Restaurados a navegación directa** |
| Temporizadores de UI (autoguardado, avisos, animaciones) | Varias pantallas | No disparan anuncios | **Se conservan intactos** |

Tras la corrección **no existe ningún contador, temporizador, gesto ni listener que dispare un anuncio**.

---

## 4. Solicitudes duplicadas, Activity, fugas y ciclo de vida

### Estado original

- `InterstitialAdPreloader` con buffer de **2** anuncios: solicitudes adicionales sin necesidad.
- `showIfPossible` podía intentarse desde el contador y desde el ticker; el `showingToken` evitaba solapamientos, pero no existía un cooldown global real ni gracia de sesión.
- El manager guardaba `hostActivity` como `WeakReference` (correcto) pero el ticker podía intentar mostrar sobre una pantalla ya destruida; se comprobaba `isFinishing`/`isDestroyed`, aunque el diseño seguía siendo frágil.
- `bindActivity` reemplazaba el observador anterior, pero en `ON_DESTROY` solo ponía `boundLifecycle = null` sin `removeObserver`.
- `BannerAdView` usaba `activity.runOnUiThread` desde callbacks de carga; una carga tardía podía llegar tras la destrucción de la Activity.
- El banner se mostraba solo al cargar, provocando un cambio de layout que podía mover botones bajo el dedo.

### Estado final

- Un único `InterstitialAdManager` (objeto singleton), sin actividad almacenada.
- `AtomicReference` para el anuncio, `AtomicBoolean isLoading` para una sola carga en vuelo y `AtomicBoolean isShowing` para el slot fullscreen.
- `SystemClock.elapsedRealtime()` en memoria para cooldown de **120 s** y gracia de **60 s**.
- `InterstitialAd.load()` (Next-Gen) silencioso, lanzado una sola vez cuando el grafo desbloqueado (Home) ya está en pantalla, sin precarga doble ni reintentos en bucle.
- `onAdDismissedFullScreenContent` / `onAdFailedToShowFullScreenContent`: se destruye el anuncio, se libera `isShowing` y se precarga el siguiente sin mostrarlo.
- Si no hay anuncio o falla cualquier guarda, `onFinished()` se ejecuta de inmediato; nunca se bloquea la navegación.
- `BannerAdView`: un `AdView` por pantalla/ancho con `remember`, `destroy()` en `onDispose` y en `ON_DESTROY`, sin temporizador de recarga propio.
- Slot de banner con altura reservada y separación de **1 dp (divisor) + 12 dp**, por lo que el contenido no se desplaza cuando llega el anuncio.
- El SDK se inicializa **solo cuando el diario ya está desbloqueado**; con el diario bloqueado no se inicializa ni se solicita nada.

---

## 5. Consentimiento (Google UMP)

**No existe consentimiento UMP en el proyecto.**

Verificado:

- No hay dependencia `com.google.android.ump:user-messaging-platform`.
- No se usa `UserMessagingPlatform`, `ConsentInformation`, `canRequestAds()` ni ningún formulario de consentimiento.
- No hay pantalla ni flujo de privacidad publicitaria.

Por indicación expresa, **no se ha implementado UMP**. Esto queda pendiente y es un riesgo relevante para una app íntima que además solicita el permiso `com.google.android.gms.permission.AD_ID` (añadido por el SDK). Antes de producción en regiones con requisitos de consentimiento habría que:

1. Añadir la dependencia oficial de UMP.
2. Solicitar y actualizar el consentimiento antes de inicializar el SDK o solicitar anuncios.
3. Consultar `canRequestAds()` antes de cualquier `load`/`show`.
4. Ofrecer el punto de revocación/privacidad si el formulario lo requiere.

No se debe afirmar que la cuenta quedará protegida mientras esto siga ausente.

---

## 6. Dónde estaban y dónde están los IDs

### Producción (se conservan, no se inventaron)

| Uso | ID |
|---|---|
| App ID | `ca-app-pub-5164274166340440~9415513447` |
| Banner | `ca-app-pub-5164274166340440/3529506802` |
| Intersticial | `ca-app-pub-5164274166340440/2216425134` |

Se usan solo cuando `BuildConfig.DEBUG == false`.

### Prueba (solo DEBUG)

| Uso | ID |
|---|---|
| App ID | `ca-app-pub-3940256099942544~3347511713` |
| Banner | `ca-app-pub-3940256099942544/6300978111` |
| Intersticial | `ca-app-pub-3940256099942544/1033173712` |

El App ID de prueba se inyecta con `manifestPlaceholders` en el bloque `debug`; el manifest usa `${admobAppId}`. El valor de producción queda en `defaultConfig` y en `release`.

Los IDs de prueba solo existen en `AdMobConfig.kt` (rama seleccionada por `BuildConfig.DEBUG`) y en el bloque `debug` de `app/build.gradle.kts`.

---

## 7. Decisión sobre los dos únicos puntos de transición (Fase 2.3)

**Resultado: no se muestra ningún intersticial.**

### Guardado de entrada (`EditorScreen`)

Rechazado. El autoguardado llama a `DiaryViewModel.updateEntry` → `persist()`, que lanza `repository.save()` en `viewModelScope` sin devolver confirmación a la UI. Además el usuario permanece en el editor escribiendo y el teclado puede estar abierto. No se cumple "guardado confirmado en almacenamiento + pantalla estable sin interacción pendiente". Mostrar aquí violaría también la prohibición de interrumpir escritura/guardado.

### Exportación (`LetterSheetExporter`)

Rechazado. `shareFile()` lanza el selector del sistema con `startActivity` sin resultado fiable de "el usuario cerró el selector y volvió". El guardado en galería es asíncrono y la pantalla sigue siendo el editor. No hay una señal estable y verificable de retorno; mostrar al volver podría interrumpir al usuario o aparecer sobre una app/diálogo externo. Ante la duda, la regla aplicada es **no mostrar**.

Por tanto, `InterstitialAdManager.showIfAllowed()` queda como único punto de entrada blindado, **sin ninguna llamada** en el código actual. La precarga sigue siendo silenciosa y limitada a una solicitud; no hay impresiones intersticiales.

---

## 8. Cambios realizados

| Archivo | Cambio |
|---|---|
| `ui/ads/AdMobConfig.kt` | IDs de producción y prueba separados; `useTestAds = BuildConfig.DEBUG`; banner de prueba cambiado a `6300978111`. |
| `ui/ads/AdMobInitializer.kt` | `RequestConfiguration` con `setTestDeviceIds(emptyList())` y comentarios para obtener el ID de dispositivo por Logcat; inicialización única, disparada solo tras el desbloqueo. |
| `ui/ads/InterstitialAdManager.kt` | Reescrito: sin contadores ni temporizadores; cooldown global 120 s; gracia 60 s; `isShowing`/`isLoading`; `InterstitialAd.load()`; callbacks de ciclo de vida; sin referencias a Activity. |
| `ui/ads/BannerAdView.kt` | Slot reservado, divisor + 12 dp, `AdView` único con `remember`, `destroy()` por ciclo de vida, sin temporizador propio. |
| `ui/navigation/AppNavigation.kt` | Eliminados todos los envoltorios `onRelevantAction`, `setEditorActive` y el host de Activity; navegación restaurada a su forma directa. La precarga silenciosa arranca una sola vez, ya con Home en pantalla. |
| `ui/screens/EditorScreen.kt` | Eliminado el banner del editor. |
| `MainActivity.kt` | Eliminado `bindActivity`; el SDK se inicializa solo tras el desbloqueo. |
| `app/build.gradle.kts` | `manifestPlaceholders["admobAppId"]` con App ID de producción por defecto y de prueba en `debug`. |
| `AndroidManifest.xml` | App ID por placeholder `${admobAppId}`. |

No se tocó PIN, biometría, creación/edición/almacenamiento de entradas, exportación, navegación general ni diseño de pantallas.

---

## 9. Verificación ejecutada

| Comprobación | Resultado |
|---|---|
| `./gradlew assembleDebug` | **BUILD SUCCESSFUL** |
| `./gradlew assembleRelease` | **BUILD SUCCESSFUL** |
| `./gradlew lint` | **BUILD SUCCESSFUL** (solo avisos de versiones/dependencias) |
| Manifest DEBUG fusionado | App ID = `ca-app-pub-3940256099942544~3347511713` |
| Manifest RELEASE fusionado | App ID = `ca-app-pub-5164274166340440~9415513447` |
| `grep` de `onRelevantAction` / `setEditorActive` / `bindActivity` / contadores | Sin referencias |
| `grep` de `InterstitialAd.show` | Solo dentro de `InterstitialAdManager.showIfAllowed()` |
| Llamadas a `showIfAllowed` | **Ninguna** en la app |
| Banners | Solo Home, Calendar y Settings; ninguno en Lock, Recovery ni Editor |
| UMP | Ausente (documentado) |

---

## 10. Pendiente de probar en dispositivo real

- LockScreen con PIN y biometría: no debe aparecer ningún anuncio ni solicitud visible.
- Recuperación de acceso y cambio de contraseña: sin anuncios.
- Editor: escribir, autoguardar, abrir/cerrar teclado, firmar y borrar; sin anuncios y sin pérdida de datos.
- Exportar PNG/PDF y compartir: el selector del sistema no debe quedar cubierto por un anuncio; al volver, no debe aparecer ninguno.
- Home con banner: comprobar que el slot reservado no tapa el botón "nueva entrada" ni recibe clics accidentales.
- Calendar y Settings: banner separado 12 dp + divisor y respetando la barra de navegación.
- Modo avión / sin red: la app debe funcionar igual, con slots vacíos y sin errores.
- Rotación y cambio de tema: el banner no debe duplicarse ni recargarse en bucle.
- Bloqueo automático y regreso desde segundo plano: sin anuncios al desbloquear.

---

## 11. Riesgos pendientes

1. **UMP ausente:** el consentimiento no está implementado; es el pendiente más importante antes de distribuir en regiones que lo exigen.
2. **La suspensión de AdMob no se resuelve con código:** esta auditoría elimina los patrones de riesgo detectados, pero no garantiza que la cuenta quede libre de riesgo ni que la suspensión se levante.
3. **Precarga sin visualización:** al no existir un punto seguro, el intersticial se precarga pero nunca se muestra. Es una única solicitud silenciosa; si se prefiere cero solicitudes de intersticial, puede desactivarse, pero se mantiene el gestor centralizado y blindado para el futuro.
4. **`AD_ID`:** el SDK declara `com.google.android.gms.permission.AD_ID`; sin UMP no hay control de consentimiento sobre personalización. Revisar política de privacidad de la app.
5. **SDK Next-Gen 1.5.0:** no expone `pause()`/`resume()` en `AdView`; solo `destroy()`, que sí se usa. Verificar en dispositivo el comportamiento del banner al ir a segundo plano.
