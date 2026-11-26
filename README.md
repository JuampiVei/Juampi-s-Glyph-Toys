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

Para añadir F1, café o afinador, crea un paquete propio, define un `ToolboxModule` con un ID estable y añádelo al catálogo de `ToolboxActivity`. Registra su Activity y, si corresponde, su propio `TileService` en el manifiesto. Cada módulo comprueba si está habilitado en sus puntos de entrada y solicita solo sus permisos de ejecución al usar la función que los necesita. El catálogo no inicia servicios de los módulos. Se mantiene un solo APK; esta separación por paquetes no utiliza Play Feature Delivery.

### Comprobación manual en Android 14+ / Nothing OS

- Instalación limpia: abrir el hub, habilitar el módulo y abrirlo sin que aparezca un aviso de ubicación. Pulsar activar, denegar, reintentar y conceder ubicación precisa.
- Añadir el mosaico y abrir el módulo desde Ajustes Rápidos y desde el acceso directo del launcher. Comprobar que ninguno inicia el GPS hasta pulsar activar.
- Salir de la pantalla sin Toy activo y comprobar que se detiene la sesión. En Nothing Phone (3), probar también inicio y fin desde el selector de Glyph Toys con el permiso opcional de ubicación en segundo plano.
- Deshabilitar el módulo mientras el Toy está activo y comprobar que cesa el seguimiento, se retira el acceso directo y el mosaico deja de abrirlo.
