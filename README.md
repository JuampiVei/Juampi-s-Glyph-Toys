# Glyph Toolbox

Una sola aplicación Android para herramientas Glyph. Su primer módulo convierte la **Glyph Matrix** del Nothing Phone (3) en una brújula que apunta a la fuente de agua potable funcional más cercana mediante la API de **FoundFountains**.

## Uso del módulo de fuentes

1. En Glyph Toolbox, habilita **Brújula de fuentes**. El hub guarda tu elección sin solicitar permisos ni activar sensores.
2. Abre el módulo desde el hub, desde el acceso directo que aparece al mantener pulsado el icono de Glyph Toolbox o desde el mosaico **Fuentes**. Puedes añadir el mosaico desde el hub con la confirmación de Android, o desde el editor de Ajustes Rápidos.
3. Pulsa **Activar brújula Glyph**. Solo entonces se solicita la ubicación si falta. Android permite conceder ubicación aproximada, pero la brújula necesita una medición suficientemente precisa para calcular la dirección. Denegar el permiso no impide usar el hub.
4. Para usar el Toy desde Nothing OS sin abrir la pantalla de la brújula, habilítalo primero en Glyph Toolbox y usa **Configurar ubicación del Toy** para revisar el permiso opcional «Todo el tiempo». La sesión iniciada en pantalla se libera al salir; un Toy activo puede conservar su propia sesión.

Al deshabilitar el módulo se detiene el seguimiento, se retira el acceso directo dinámico y el mosaico queda no disponible. Android permite al usuario quitar el mosaico desde el editor. La opción de ocultar el icono del launcher no está implementada.

---

## 📱 Características Principales

1. **Integración con Glyph Matrix SDK 2.0 (Nothing OS 3+)**:
   - Detección dinámica de la longitud matricial mediante `Common.getDeviceMatrixLength()` ($25 \times 25$ LEDs para Phone (3) con identificador `Glyph.DEVICE_23112`).
   - Soporte dual: **Foreground Service** de la sesión iniciada en pantalla y **Glyph Toy Service** registrado para el carrusel de widgets traseros de Nothing OS.
   - Procesamiento de eventos del botón físico Glyph (`GlyphToy.EVENT_CHANGE` para refresco forzado y `GlyphToy.EVENT_AOD` para Always-On Display).

2. **Motor de Renderizado Matricial (`GlyphCompassRenderer`)**:
   - Renderizado vectorial y sub-pixel anti-aliasing sobre la cuadrícula de 625 LEDs (intensidades de 0 a 255).
   - **Distancia > 100m:** Flecha direccional sólida, nítida y estable.
   - **Distancia 30m - 100m:** Flecha direccional continua en aproximación.
   - **Distancia < 30m:** Flecha con pulso rítmico central en el núcleo del compás que se intensifica conforme te aproximas.
   - **Llegada (< 10m):** Animación de ondas circulares concéntricas continuas simulando una gota cayendo en el pilón de agua.
   - **Buscando / Sin fuentes / Sin señal:** Animación de barrido de radar tipo sonar con estela fosforescente y punto central pulsante.
   - **Modo Bolsillo / Reposo:** Apagado total de LEDs mediante el sensor de proximidad (`Sensor.TYPE_PROXIMITY`).

3. **Cálculo de Orientación Suavizado**:
   - Sensor `Sensor.TYPE_ROTATION_VECTOR` con descomposición en seno y coseno para filtrado paso bajo angular (elimina discontinuidades de $0^\circ / 360^\circ$ y vibraciones manteniendo 14-15 FPS fluidos).
   - Cálculo del ángulo relativo:
     $$\text{relativeAngle} = (\text{fountainBearing} - \text{phoneAzimuth} + 360^\circ) \pmod{360^\circ}$$

4. **Respeto Estricto del Rate Limit y Caché Inteligente**:
   - **Límite de API:** Máximo 1 petición cada 5 segundos por IP (soporte de cabecera `Retry-After` en caso de HTTP 429).
   - **Política de Refresco:** Solo consulta la API si el usuario se ha desplazado $\ge 15\text{ metros}$ y han transcurrido $\ge 10\text{ segundos}$ desde la última llamada.
   - **Actualización Continua Local:** Mientras no se cumpla el umbral de refresco, la app recalcula continuamente el vector geodésico (distancia y rumbo) hacia las coordenadas de la fuente en caché a partir de los datos frescos del GPS (`FusedLocationProviderClient`).

5. **Simulador de Glyph Matrix en Pantalla Frontal**:
   - Componente personalizado `GlyphMatrixPreviewView` que replica en tiempo real y pixel a pixel el estado de los LEDs en la interfaz gráfica del teléfono.

---

## 🛠️ Requisitos de Compilación y Ejecución

- **Android Studio:** Ladybug / Meerkat o superior
- **JDK:** Java 17+ (o Java 21)
- **SDK Objetivo:** Android 14+ (API 34+) / Android 15 & 16 (API 35+)
- **Dispositivo:** Nothing Phone (3) o emulador Android 14+ para depuración visual.

### Habilitación de depuración de Glyph Interface en Nothing OS:
```bash
adb shell settings put global nt_glyph_interface_debug_enable 1
```

### Compilar y ejecutar pruebas:
```bash
# Ejecutar tests unitarios de matemáticas, estados y renderizado
./gradlew testDebugUnitTest

# Generar APK de depuración
./gradlew assembleDebug
```
El APK generado se encuentra en:
`app/build/outputs/apk/debug/app-debug.apk`

---

## 📂 Estructura del Código

- `toolbox/`: pantalla del launcher, catálogo de módulos, preferencias y accesos directos. No gestiona permisos de ubicación ni controla el GPS.
- `fountain/`: descriptor del módulo, mosaico, pantalla, permisos y lógica de ubicación, API y renderizado.
- `service/`: servicio y control de sesión de la brújula. El servicio conserva su nombre de componente para Nothing OS.

- `tuner/`: ajustes, análisis local de audio y Glyph Toy del afinador.

Para añadir otro módulo, crea un paquete propio, define un `ToolboxModule` con un ID estable y añádelo al catálogo de `ToolboxActivity`. Registra su Activity y, si corresponde, su propio `TileService` en el manifiesto. Cada módulo comprueba si está habilitado en sus puntos de entrada y solicita solo sus permisos de ejecución al usar la función que los necesita. Se mantiene un solo APK; esta separación por paquetes no utiliza Play Feature Delivery.

## Afinador Glyph

Habilita **Afinador Glyph**, abre el módulo y elige modo cromático, guitarra, bajo de cuatro cuerdas, ukelele con sol agudo o violín. El único ajuste adicional es la referencia del la (A4), de 415 a 466 Hz, con 440 Hz por defecto. Pulsa **Preparar afinador**, apaga la pantalla y selecciona el Toy en Nothing OS. Toca una nota a la vez: la aguja se mueve a la izquierda si está baja y a la derecha si está alta; el centro se ilumina dentro de ±3 cents y se emite una vibración breve cuando la nota se mantiene afinada. La vibración respeta los ajustes del sistema.

En el **Nothing Phone (3)**, mantén pulsado el botón Glyph para cambiar de modo: **CH → GT → BS → UK → VI**. El modo se muestra encima de la nota y queda guardado también en la app. La pulsación corta sigue cambiando de Toy. El [Developer Kit de Nothing](https://github.com/Nothing-Developer-Programme/GlyphMatrix-Developer-Kit) solo documenta Toys AOD, sin Glyph Touch, para el Phone (4a) Pro; el afinador interactivo no se activa allí.

Android solo solicita el permiso de micrófono al pulsar **Preparar afinador**. El servicio en primer plano espera sin abrir el micrófono, sin sondeos, sin red y sin mantener el procesador despierto. La selección del Toy inicia la captura; al salir del Toy o tras cinco minutos de escucha, el micrófono se libera y el servicio vuelve a esperar. El audio se analiza en memoria, sin guardarlo ni enviarlo. **Desactivar afinador**, en la app o en la notificación, detiene también el servicio. Si Android lo detiene o reinicias el teléfono, hay que prepararlo de nuevo.

**Prueba en Nothing OS:** prepara el afinador sin seleccionar el Toy y verifica que el micrófono sigue apagado. Bloquea la pantalla, selecciona el Toy y toca una nota; cambia a otro Toy y verifica que se libera el micrófono. Vuelve a seleccionar el afinador sin encender la pantalla para comprobar que puede reanudar la captura. Esta prueba requiere un Phone (3); los tests unitarios no verifican la autorización de audio de Nothing OS.

### Comprobación manual en Android 14+ / Nothing OS

- Instalación limpia: abrir el hub, habilitar el módulo y abrirlo sin que aparezca un aviso de ubicación. Pulsar activar, denegar, reintentar y conceder ubicación precisa.
- Añadir el mosaico y abrir el módulo desde Ajustes Rápidos y desde el acceso directo del launcher. Comprobar que ninguno inicia el GPS hasta pulsar activar.
- Salir de la pantalla sin Toy activo y comprobar que se detiene la sesión. En Nothing Phone (3), probar también inicio y fin desde el selector de Glyph Toys con el permiso opcional de ubicación en segundo plano.
- Deshabilitar el módulo mientras el Toy está activo y comprobar que cesa el seguimiento, se retira el acceso directo y el mosaico deja de abrirlo.

## Pit Wall Matrix

Enable **Pit Wall Matrix** in Glyph Toolbox, then open the companion screen or select its separate Toy in Nothing OS. “Solo los resultados de la última carrera, nada de countdown ni results” means **show the selected favorite’s finishing position in the latest completed Grand Prix**, not a countdown, podium, or separate results page. The Toy needs no location permission; there is no home-screen widget.

- **One selection:** Configure and order favorites in the companion. Hold the physical Glyph Button or the companion display to cycle them; the companion also has an accessible **Next favorite** button. The stable driver identity is persisted and shared. Reordering keeps the selected driver, removing it selects the first remaining favorite, and there is no Top 3, short-press action, or timeout reset.
- **Race finish:** Jolpica’s latest published Grand Prix classification is fetched independently of the schedule and other session classifications, with previous-season lookup when needed. WorkManager refreshes in the background; **Refresh race data** is the manual option. An absent or unclassified favorite has a dash, not another driver’s result.
- **Confirmed live:** During a confirmed fresh OpenF1 session, both surfaces show that favorite’s running position (or a dash when missing), with a steady dot on Glyph and **LIVE** in the companion. Waiting, stale, failed, or finished feeds never show live positions or the live indicator. Replay, alerts, and telemetry are not part of either surface.
- **Glyph boundary:** Nothing's [Developer Kit](https://github.com/Nothing-Developer-Programme/GlyphMatrix-Developer-Kit/blob/999b1143a6bff0dd79db11d21b92c15c56a346b1/README.md#glyphmatrixframe) documents 25×25 (Phone (3)) and 13×13 (Phone (4a) Pro) frames and provides the [LED allocation diagram](https://github.com/Nothing-Developer-Programme/GlyphMatrix-Developer-Kit/blob/999b1143a6bff0dd79db11d21b92c15c56a346b1/image/23111_25111_LED_allocation.svg). The bundled SDK reports those lengths and uses row-major frames. Pit Wall transcribes only the diagram's opaque white LED cells (487 and 135); it conservatively treats yellow reference cells and dim cells as unavailable. This is a Pit Wall safe area, not a claim that the excluded cells are all physically absent. Unknown sizes do not receive Pit frames; their companion shows a labeled Phone (3) preview.
- **Glyph layout:** The preview draws the same frame and safe area as the Toy. Phone (3) shows a large `P`-prefixed rank, while the smaller layout omits the prefix to leave space for both digits, a full three-character driver badge, and a separate live marker. Both show dashes for an unavailable rank or an unrenderable badge for a selected favorite. Nothing documents Phone (4a) Pro as AOD-only with no Glyph Touch, so use the companion to change favorites there.
- **Advanced OpenF1:** Use an authorized live token and explicitly enable live access. The token is process-memory only. The visible companion and active Toy share a poller. To continue after leaving, manually choose **Start live sync** from the resumed app during an eligible scheduled session. Workers and timers cannot start the foreground service; Android start and timeout limits still apply.
- **Device verification pending:** On Nothing Phone (3), check short press stays OS-owned, each long press advances exactly once, both surfaces retain the same favorite across Toy changes, the dot is legible, and stale or ended sessions clear it. Also verify screen-off binding, module disable, and Android foreground-service limits. No live session or hardware test is implied by the unit tests.

### Experimental F1Dash Free status test — practice on November 27, 2026

**Try it offline:** Open **Glyph Toolbox → Pit Wall Matrix → Advanced settings**, scroll to **Experimental · F1Dash Free status test**, and tap **Simulate race (offline)**. The shared status readout shows the synthetic **Simulated Grand Prix · Race** going from Inactive → Active → Stale → Finished (Inactive), then resets after about 12 seconds. Tap **Stop simulation**, close Advanced settings, or leave the companion to end it early. It works without a key and during a real-test cooldown, but cannot run alongside real F1Dash polling. It makes no network requests, uses no quota, and does not change live state, Glyph LEDs, or ranks.

**Run the real status test:**

1. Open **Glyph Toolbox → Pit Wall Matrix** (enable the module if prompted). Tap **Advanced settings** and scroll past OpenF1 to **Experimental · F1Dash Free status test**.
2. At practice time, manually enter your authorized **F1Dash Free API key (memory only)** and tap **Start 15-minute test**. No OpenF1 token or **Start live sync** is needed. The key is used only for the timed run and is not stored or logged by the app.
3. Keep this panel open. Read **Feed status**, **Session**, **Feed age at check**, **Last check**, and the next-check countdown. **Active** means the provider reported live and estimated feed age is below 250 seconds (an app diagnostic threshold, not a provider guarantee). A live response with unknown or older age is **Stale**; a successful non-live response is **Inactive**. An HTTP, connection, or payload failure is **Error**.
4. Tap **Stop F1Dash test** when done, or close Advanced/leave the companion to stop immediately. The Toy, workers, and foreground service never probe F1Dash. The test never restarts on its own; enter your key again for a new run.

The experiment uses only the documented [F1Dash Developer API](https://f1dash.net/api) HTTPS `GET https://f1dash.net/api/free/live?type=all` with `X-API-Key`. The authorized smoke test reported `access.timing_data: false`; no running rank was verified. The app does not interpret `driver_list.Line`, track coordinates, or lap count as position. There is no F1Dash Glyph indicator or change to the existing LIVE dot, OpenF1 positions, Jolpica results, or Fountain. This diagnostic does not redistribute provider data; see [F1Dash terms](https://f1dash.net/terms).

Free allows **30 requests/hour**. A process-wide minimum spacing of **125 seconds** means about **29/hour** steady-state at that interval and **at most 29 in any sliding hour** per process (at most 8 per 15-minute run). View exits, re-entry, and key changes do not reset it. A 429 honors `Retry-After` and/or provider reset, using the later valid deadline when both are present; without usable headers, it waits one hour. No automatic HTTP follow-ups or redirects. Other clients using the key count toward the provider quota, and restarting the app process does not reset the provider's limit.
