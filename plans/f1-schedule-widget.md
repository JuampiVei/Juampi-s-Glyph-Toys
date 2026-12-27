# Widgets + F1 Schedule Widget — plan de implementación

## 1. Objetivo

Añadir a Glyph Toolbox dos piezas nuevas:

1. **Una ventana de widgets** dentro de la app: un catálogo tipo "Widgets" que lista los widgets de pantalla de inicio del proyecto, cada uno con **previsualización viva** y un botón **Añadir a pantalla de inicio**.
2. **El primer widget del catálogo: horarios de la próxima carrera de F1** (FP1/FP2/FP3/Sprint/SQ/Clasificación/Carrera), con estética plana Nothing OS (fondo `#141414`, rojo Nothing `#D71921`, tipografía monoespaciada en mayúsculas).

Todo vive en el mismo APK, bajo el paquete `widgets/`, siguiendo el contrato de módulos ya descrito en el [README](../README.md:80).

## 2. Decisiones ya acordadas

| Decisión | Valor |
|---|---|
| Capa de datos | **Standalone**: paquete nuevo con `HttpURLConnection` + `kotlinx.serialization`, sin tocar la capa Retrofit de Pit Wall. Duplicación pequeña y aceptada a propósito. |
| Ventana de widgets | Nueva pantalla **Widgets** en el Toolbox: catálogo con previsualización viva + botón "Añadir a pantalla de inicio" que abre el picker del sistema. |
| Previsualización | **Compose mirror**: un ViewModel compartido y un archivo de tokens compartidos alimentan a la vez el widget Glance real y la previsualización Compose. |
| Tipografía | `FontFamily.Monospace` como fuente operativa, con un **punto único de swap** documentado para `res/font/ndot.ttf`. |

### Desviación consciente respecto a la especificación original

- La spec pedía `minSdk = 31`. El proyecto usa `minSdk = 34` ([`app/build.gradle.kts`](../app/build.gradle.kts:15)). **No se baja el minSdk**: bajarlo afectaría a Fountain, Tuner y Pit Wall. Glance 1.1.x soporta API 21+, así que el widget funciona sin problema en 34/35.
- La spec pide `2x2` fijo con hasta 7 sesiones visibles. **Imposible físicamente**: 2x2 ≈ 110 dp de alto no cabe 7 filas de texto. Solución: la lista de sesiones será una `LazyColumn` desplazable dentro del contenedor; en 2x2 se ven ~3 sesiones y el resto se revelan al deslizar; en 3x2 caben ~5.

## 3. Arquitectura

```mermaid
graph TD
    API["api.jolpi.ca/ergast/f1/current/next.json"] -->|HttpURLConnection| REPO[F1Repository]
    REPO -->|JSON raw| STORE[(DataStore f1-schedule)]
    WM[F1SyncWorker 12h] --> REPO
    WM --> STORE
    WM --> GLANCE_UPDATE[GlanceAppWidget.updateAll]
    TAP[ActionCallback refresh] --> WM
    STORE --> STATE[F1WidgetStateMapper]
    STATE --> GLANCE[F1GlanceWidget]
    STATE --> PREVIEW[Compose mirror preview]
    GLANCE --> HOME[Escritorio Android]
    PREVIEW --> CATALOG[WidgetCatalogActivity]
    CATALOG --> PIN[requestPinAppWidget]
```

### Capas

| Capa | Fichero | Responsabilidad |
|---|---|---|
| Tokens | `widgets/WidgetTokens.kt` | Colores, tipografía, radios, espaciado. **Punto único de swap de Ndot.** |
| Catálogo | `widgets/WidgetCatalogActivity.kt` | Pantalla "Widgets": lista, previsualización, "Añadir a pantalla de inicio". |
| Dominio | `widgets/f1/F1Schedule.kt` | Modelos de dominio, parseo de sesiones, orden, formateo, mapeo a estado visual. Kotlin puro, sin Android. |
| Datos | `widgets/f1/F1Models.kt`, `F1Repository.kt` | DTOs `kotlinx.serialization` + cliente `HttpURLConnection`. |
| Caché | `widgets/f1/F1ScheduleStore.kt` | DataStore Preferences: último JSON válido + marca de tiempo. |
| Fondo | `widgets/f1/F1SyncWorker.kt` | `PeriodicWorkRequest` 12 h, red conectada; refresca caché y llama a `GlanceAppWidget.updateAll`. |
| Widget | `widgets/f1/F1GlanceWidget.kt`, `F1WidgetReceiver.kt` | UI Glance, `ActionCallback` de refresco, `GlanceAppWidgetReceiver`. |
| Previsualización | `widgets/f1/F1WidgetPreview.kt`, `F1PreviewViewModel.kt` | Espejo Compose + estado observable. |

### Contrato de los datos

Endpoint: `GET https://api.jolpi.ca/ergast/f1/current/next.json`

Respuesta: `MRData.RaceTable.Races[0]` con los objetos de sesión `FirstPractice`, `SecondPractice`, `ThirdPractice`, `SprintQualifying`, `SprintShootout`, `Sprint`, `Qualifying`, `Race`, cada uno con `date` (yyyy-MM-dd) y `time` (ISO-8601 UTC, terminado en `Z`).

Mapeo a etiquetas: `FP1`, `FP2`, `FP3`, `SQ`, `SPRINT`, `QUALI`, `RACE`. `SprintQualifying` y `SprintShootout` comparten la etiqueta `SQ` y **se deduplican** por instante de inicio (si ambos aparecen con la misma hora, solo una fila).

Reglas de derivación:

- El instante de cada sesión = `date` + `time` interpretado como UTC, convertido a `ZoneId.systemDefault()`.
- Se descartan las sesiones sin `date`, sin `time`, o con `time` que no termine en `Z` (mismo criterio que [`jolpicaWindows`](../app/src/main/java/com/foundfountains/glyphcompass/pitwall/PitProviders.kt:165)).
- Orden cronológico ascendente por instante.
- Nombre corto: `raceName` en mayúsculas, sin diacríticos, con `Grand Prix` → `GP`. Ej.: `Abu Dhabi Grand Prix` → `ABU DHABI GP`; `São Paulo Grand Prix` → `SAO PAULO GP`.
- Formato día/hora: `EEE HH:mm` en inglés → `FRI 13:30`.

### Estado visual de cada sesión

Para un instante `now`:

- **Pasada** (`start <= now`): etiqueta y hora en gris `#555555`.
- **Próxima inmediata** (la primera con `start > now`): etiqueta en rojo `#D71921`, hora en blanco `#FFFFFF`.
- **Futuras posteriores**: etiqueta en `#E0E0E0`, hora en `#FFFFFF`.

Si no hay ninguna sesión futura, todas las pasadas quedan en gris y no hay fila resaltada. Si no hay datos en caché, el widget muestra un estado de carga/error sobrio (`SIN DATOS` + botón de reintento visual), nunca una pantalla en blanco.

## 4. Ficheros a crear

### Kotlin — `app/src/main/java/com/foundfountains/glyphcompass/widgets/`

```
WidgetTokens.kt            Tokens compartidos + punto de swap de Ndot
WidgetCatalogActivity.kt   Pantalla "Widgets"
f1/F1Schedule.kt           Dominio puro: sesiones, orden, formateo, estado visual
f1/F1Models.kt             @Serializable DTOs de Jolpica
f1/F1Repository.kt         Cliente HttpURLConnection
f1/F1ScheduleStore.kt      DataStore Preferences (caché)
f1/F1SyncWorker.kt         WorkManager periódico + refresco inmediato
f1/F1WidgetState.kt        Mapper dominio → estado de UI
f1/F1GlanceWidget.kt       UI Glance + ActionCallback
f1/F1WidgetReceiver.kt     GlanceAppWidgetReceiver
f1/F1PreviewViewModel.kt   Estado observable para la previsualización
f1/F1WidgetPreview.kt      Espejo Compose del widget
```

### Recursos

```
res/xml/f1_widget_info.xml        Proveedor del widget (2x2, redimensionable)
res/drawable/ic_f1_widget.xml      Icono del widget + previewImage
res/values/widget_strings.xml      Strings EN
res/values-es/widget_strings.xml   Strings ES
```

### Ficheros a modificar

| Fichero | Cambio |
|---|---|
| [`app/build.gradle.kts`](../app/build.gradle.kts) | Añadir `glance-appwidget`, `glance-material3`, `datastore-preferences`, `lifecycle-viewmodel-compose`. |
| [`AndroidManifest.xml`](../app/src/main/AndroidManifest.xml) | `INTERNET` ya está; añadir `<receiver>` del widget y la Activity del catálogo. |
| [`ToolboxActivity.kt`](../app/src/main/java/com/foundfountains/glyphcompass/toolbox/ToolboxActivity.kt) | Registrar el módulo del catálogo; soportar módulos siempre activos (sin switch). |
| [`ModuleSettings.kt`](../app/src/main/java/com/foundfountains/glyphcompass/toolbox/ModuleSettings.kt) | Campo `alwaysEnabled` en `ToolboxModule`. |
| [`README.md`](../README.md) | Sección "Widgets", punto de swap de Ndot, instrucciones de verificación manual. |

## 5. Detalles de implementación

### 5.1 Dependencias

```kotlin
implementation("androidx.glance:glance-appwidget:1.1.1")
implementation("androidx.glance:glance-material3:1.1.1")
implementation("androidx.datastore:datastore-preferences:1.1.2")
implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
```

`work-runtime-ktx`, `datastore`, `kotlinx-serialization-json`, Compose BOM y coroutines ya están presentes. No se añade Hilt: el receptor, el worker y el repositorio se construyen sin inyección, siguiendo el estilo directo que ya usa Pit Wall.

### 5.2 Tokens compartidos

```kotlin
object WidgetTokens {
    val background = Color(0xFF141414)
    val nothingRed = Color(0xFFD71921)
    val textPrimary = Color(0xFFFFFFFF)
    val textMuted = Color(0xFFE0E0E0)
    val textPast = Color(0xFF555555)
    val cornerRadius = 28.dp

    /**
     * PUNTO ÚNICO DE SWAP DE TIPOGRAFÍA.
     * Para usar Ndot: coloca el .ttf en app/src/main/res/font/ndot.ttf y pon
     * este valor a R.font.ndot. Mientras tanto null => FontFamily.Monospace.
     */
    const val FONT_RESOURCE_ID: Int? = null
}
```

Cada renderizador traduce el token: Glance usa `androidx.glance.text.FontFamily(resId)`; Compose usa `FontFamily(Font(resId))`. Con `null` ambos caen en `FontFamily.Monospace`.

### 5.3 Cliente HTTP (sin dependencias pesadas)

```kotlin
internal class F1Repository(private val endpoint: String = DEFAULT_ENDPOINT) {
    fun fetchRaw(): String   // HttpURLConnection, timeouts 8s/8s, sin redirects, body con tope de 256 KB
}
```

Detalles: `HttpURLConnection` con `instanceFollowRedirects = false`, `connectTimeout`/`readTimeout` de 8 s, `Accept: application/json`, lectura del `inputStream` con límite duro de tamaño para no aceptar respuestas desatendidas. Cualquier código HTTP distinto de 200 lanza excepción.

### 5.4 Caché

DataStore Preferences con dos claves: `schedule_json` (el JSON crudo validado) y `schedule_updated` (epoch millis). Se escribe **solo** tras validar que el JSON contiene al menos una sesión con fecha y hora parseables. Un fallo de red o un JSON inválido **no** pisa la caché anterior: el widget sigue mostrando el último estado bueno con su marca de tiempo.

### 5.5 Worker

```kotlin
class F1SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params)
```

- `PeriodicWorkRequest` de 12 h con `NetworkType.CONNECTED`, enqueued como unique work `f1-schedule-periodic` con `ExistingPeriodicWorkPolicy.KEEP`.
- Tras guardar la caché, invoca `F1GlanceWidget().updateAll(context)` para repintar todos los widgets.
- `Result.retry()` con backoff ante fallo de red, hasta 4 intentos; después `Result.failure()`.
- El `ActionCallback` del widget encola un `OneTimeWorkRequest` de nombre único con `ExistingWorkPolicy.REPLACE` para forzar refresco inmediato.

### 5.6 Widget Glance

- `GlanceAppWidget` con `provideGlance` que lee la caché de DataStore, mapea a `F1WidgetState` y compone:
  - `Column` con `background(ColorProvider(WidgetTokens.background))`, `cornerRadius(28.dp)`, `padding(16.dp)`, alineación a `Alignment.Start`.
  - Cabecera: `Row` con el nombre del GP en `16.sp` blanco, y un `Box` de 8 dp con fondo rojo en la esquina superior derecha.
  - Cuerpo: `LazyColumn` con las sesiones en orden; cada fila es un `Row` con etiqueta (ancho fijo para alinear) y día/hora.
- Todo el texto en mayúsculas; se aplica `uppercase()` en el mapper, no en el render, para que Glance y Compose Recevan exactamente la misma cadena.
- Interacción: `actionRunCallback<RefreshCallback>()` en la superficie completa.
- `updateAll` y `update` para repintado.

Consideración: `LazyColumn` dentro de Glance 1.1 es soportado; el desplazamiento dentro del widget funciona con el gesto vertical del launcher. Se usa `GlanceModifier` estándar sin `scrollable` para no interferir con el gesto del launcher.

### 5.7 Receptor y proveedor

```xml
<receiver android:name=".widgets.f1.F1WidgetReceiver"
    android:exported="true"
    android:label="@string/widget_f1_name">
    <intent-filter>
        <action android:name="android.appwidget.action.APPWIDGET_UPDATE" />
    </intent-filter>
    <meta-data android:name="android.appwidget.provider"
        android:resource="@xml/f1_widget_info" />
</receiver>
```

`res/xml/f1_widget_info.xml`:

- `minWidth="140dp"`, `minHeight="140dp"`, `targetCellWidth="2"`, `targetCellHeight="2"`.
- `resizeMode="horizontal|vertical"`, `widgetCategory="home_screen"`.
- `updatePeriodMillis="0"` (el refresco lo gobierna WorkManager, no el sistema).
- `initialLayout="@layout/glance_default_loading_layout"` (lo aporta Glance).
- `previewImage="@drawable/ic_f1_widget"`, `description="@string/widget_f1_description"`.

### 5.8 Previsualización Compose y catálogo

- `F1PreviewViewModel` expone un `StateFlow<F1WidgetState>` alimentado por la misma caché; al abrir la pantalla encola un refresco inmediato para que la previsualización sea real, no un placeholder.
- `F1WidgetPreview` replica la composición Glance con los mismos tokens, tamaños de fuente y colores, respetando el `contentDescription` por texto para accesibilidad.
- `WidgetCatalogActivity` es una `ComponentActivity` con Compose:
  - Título "WIDGETS" en monoespaciada, fondo `#141414`.
  - Tarjeta por widget: nombre, descripción, la previsualización viva a escala, y botón **AÑADIR A PANTALLA DE INICIO**.
  - El botón llama a `AppWidgetManager.requestPinAppWidget(provider, null, null)`, que hace aparecer el diálogo del sistema con la previsualización real del widget. Si el launcher no admite pinning, se informa con un mensaje y se indica añadirlo manualmente desde el editor de widgets.

### 5.9 Integración en el Toolbox

- `ToolboxModule` gana un campo `alwaysEnabled: Boolean = false`. El catálogo de widgets se registra con `alwaysEnabled = true`, de modo que aparece en el Toolbox sin switch de habilitación (un widget del sistema se gestiona desde el launcher, no desde un switch de la app).
- `ToolboxActivity` omite el `MaterialSwitch` cuando `alwaysEnabled` es true, pero sigue mostrando el botón de abrir.
- Se añade el acceso directo dinámico con el icono del widget, coherente con el resto de módulos.

### 5.10 Strings

EN (`values/widget_strings.xml`) y ES (`values-es/widget_strings.xml`):

| Clave | EN | ES |
|---|---|---|
| `widget_catalog_title` | WIDGETS | WIDGETS |
| `widget_catalog_subtitle` | Home screen widgets for Glyph Toolbox. | Widgets de pantalla de inicio para Glyph Toolbox. |
| `widget_f1_name` | F1 Schedule | Horarios F1 |
| `widget_f1_description` | Next Grand Prix session times. | Horarios de la próxima sesión del Gran Premio. |
| `widget_add_to_home` | ADD TO HOME SCREEN | AÑADIR A PANTALLA DE INICIO |
| `widget_f1_empty` | NO DATA | SIN DATOS |
| `widget_f1_updated` | UPDATED %1$s | ACTUALIZADO %1$s |
| `widget_pin_unsupported` | Your launcher cannot pin widgets. Add it from the widget picker instead. | Tu launcher no permite anclar widgets. Añádelo desde el selector de widgets. |

El texto de las sesiones del propio widget (etiquetas `FP1`, `QUALI`, `RACE`, días `MON`…) se genera en inglés por formato `EEE HH:mm` en `Locale.ENGLISH`, tal y como pide la spec, independientemente del idioma del sistema.

## 6. Tests unitarios

`app/src/test/java/com/foundfountains/glyphcompass/F1ScheduleTest.kt`:

1. Parseo de un JSON de Jolpica completo: 6 sesiones con etiquetas y horas esperadas.
2. Fin de semana con Sprint: aparecen `SQ` y `SPRINT`; `SprintQualifying` y `SprintShootout` con la misma hora generan **una** sola fila.
3. `SprintShootout` (2024+): se reconoce como `SQ` sin necesidad de `SprintQualifying`.
4. Sesión sin `time` o con `time` no terminada en `Z`: se descarta sin romper el parseo.
5. Nombre corto: `"Abu Dhabi Grand Prix"` → `"ABU DHABI GP"`; `"São Paulo Grand Prix"` → `"SAO PAULO GP"`.
6. Formato de fecha/hora con zona horaria del sistema: la misma sesión UTC produce la hora local esperada.
7. Estados: pasada → gris, próxima → etiqueta roja, futura posterior → texto claro.
8. Orden cronológico independientemente del orden de las claves en el JSON.

Se ejecutan con `./gradlew testDebugUnitTest`.

## 7. Verificación manual

- `./gradlew assembleDebug` compila y genera el APK.
- En un emulador o Nothing Phone: añadir el widget desde el catálogo, redimensionar a 3x2, comprobar que la lista se desplaza, forzar un refresco con un toque y verificar la petición a `api.jolpi.ca`.
- Comprobar que el widget sobrevive a un reinicio del proceso con la caché de DataStore.
- Verificar que una sesión ya pasada aparece en gris y la siguiente en rojo.
- Confirmar que el worker periódico no dispara con el móvil sin red.

## 8. Riesgos

| Riesgo | Mitigación |
|---|---|
| Glance 1.1.x y el Compose BOM 2024.12.01 pueden pedir versiones de runtime distintas | Fijar las versiones de Glance y resolver cualquier conflicto en `app/build.gradle.kts`; `resolutionStrategy` solo si Gradle lo exige. |
| `LazyColumn` en Glance puede no estar disponible en 1.1.1 | Si falla, degradar a `Column` con las sesiones recortadas al alto disponible y un indicador `+N`. |
| Jolpica puede devolver `Races` vacío en la frontera de temporada | La caché se conserva y el widget mantiene el último estado bueno. |
| `requestPinAppWidget` no está soportado por todos los launchers | Se captura el resultado y se muestra un mensaje con la ruta alternativa manual. |
