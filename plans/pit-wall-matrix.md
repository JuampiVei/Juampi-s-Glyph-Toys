# Pit Wall Matrix — especificación histórica

Esta propuesta se conserva como referencia histórica. La [descripción actual de Pit Wall](../README.md#pit-wall-matrix) sustituye las vistas y los controles de esta propuesta.

## 1. Arquitectura

Pit Wall Matrix será el segundo módulo funcional de Glyph Toolbox, en el mismo APK. No cambia el nombre del componente de la brújula, ni reutiliza su servicio de ubicación. El alta del módulo sigue el contrato descrito en el [README](../README.md:72).

| Capa | Responsabilidad |
|---|---|
| Configuración | Activity Compose enlazada desde el catálogo y desde la introducción del Toy. ViewModel con un único estado observable y escrituras a DataStore. |
| Datos | Adaptadores Retrofit para OpenF1 y Jolpica; caché persistente de calendario, última clasificación y roster; snapshots de sesión normalizados y fechados. |
| Dominio | Kotlin puro: construye el carrusel, reduce eventos serializados y proyecta una vista semántica. No conoce HTTP, Compose ni el SDK. |
| Glyph | Servicio enlazado por Nothing OS, independiente de la captura de datos. Adapta pulsación larga y ciclo de vida, y dibuja únicamente mientras el Toy está activo. |
| Planificación | WorkManager para actualizar calendario y resultados sin sondeo continuo. Servicio de captura privada en primer plano solo si se habilita el seguimiento de la sesión y Android permite iniciarlo. |

Activar Compose y el plugin de compilación compatible con la versión de Kotlin del proyecto; conservar View Binding para fuentes. El panel presenta una vista previa dot-matrix hecha con el mismo renderer del Toy, selector Minimalista/Completo, selector Acrónimo/Dorsal, Top 3 automático opcional, favoritos reordenables, tiempo de retorno y tres interruptores independientes. Mostrar también si hay datos en directo disponibles, su antigüedad y si el seguimiento programado necesita acción del usuario. No solicitar ubicación.

### Calendario, red y política de batería

- **Calendario:** Jolpica para eventos y horarios publicados, contrastados con el programa oficial FIA/F1. No asumir que la FIA ofrece una API pública estable. Prever una fuente de correcciones estructurada para cambios y aplazamientos; resolver sesiones por temporada, evento y tipo, con horas en UTC. Usar horarios reales de libres, clasificación, sprint y carrera; si falta una hora, no inventar la ventana.
- **OpenF1:** consultar sesiones, pilotos, posiciones y dirección de carrera; obtener vueltas actuales y totales solo cuando estén disponibles y validadas, y el reloj de libres/clasificación solo si existe una fuente fiable. Comprobar las condiciones de acceso al directo (puede requerir autenticación o un plan); si no hay acceso, mantener histórico y cuenta atrás sin anunciar datos como live. No incorporar credenciales compartidas al APK.
- **Ventana planificada ≠ estado deportivo.** El horario habilita el sondeo, no confirma Live. Un inicio, suspensión, reanudación y final se obtienen de señales de sesión/dirección de carrera. Una bandera roja no finaliza la sesión. Aplicar un margen acotado a retrasos o sesiones extendidas; salir al confirmar el final o llegar al límite de la ventana. Si la ventana está abierta pero no hay datos frescos, indicar espera o datos obsoletos; nunca presentar una posición vieja como actual. Usar el reloj de pared para horarios y el monotónico para intervalos de UI.
- **Un solo sondeo compartido** por sesión entre consumidores. Consultar incrementalmente por clave de sesión, fecha/cursor y solapamiento para tolerar retrasos. Deduplicar, espaciar peticiones dentro de las cuotas, respetar 429 y Retry-After y aplicar backoff. Detener el sondeo al cerrar la ventana o desactivar el módulo. Fuera de pista, el Toy lee caché; no necesita un servicio en primer plano para alternar sus dos vistas.
- **Inicio automático con condiciones.** WorkManager puede refrescar el calendario y preparar la ventana, pero ni ese trabajo ni una alarma ordinaria garantizan iniciar un servicio en primer plano desde segundo plano. Primera versión: al abrir el Toy durante una ventana, usar la unión del sistema para seguimiento mientras esté disponible; para continuidad al salir del Toy, iniciar el servicio de datos desde la app visible o desde una acción explícita en una notificación. Si se exige inicio sin interacción, validar antes una exención aplicable; una alarma exacta no se presupone disponible ni se pide como permiso por defecto. Sin vía autorizada, degradar a notificación o al próximo acceso al Toy. No dejar un servicio esperando horas a la próxima sesión.
- **Servicio de datos:** privado y separado, con tipo dataSync si su función se limita a transferir datos, permisos y notificación correspondientes, parada explícita y manejo de límites de Android 15 (incluido el presupuesto compartido del tipo). Al deshabilitar el módulo, cancelar trabajos y sesiones. No usar el tipo location de la brújula ni mantener un wake lock permanente.
- **Resultados:** Jolpica para clasificaciones cuando las publique; para libres u otras sesiones sin cobertura, persistir una clasificación final verificable desde el proveedor de sesión. Si solo se dispone de un orden provisional, indicarlo en ajustes; no reutilizar el podio de otra sesión como si fuera el último. Mostrar una vista vacía si no hay resultado ni caché.

### Integración Nothing OS

Registrar un segundo servicio Toy en el [manifiesto](../app/src/main/AndroidManifest.xml:69) con nombre, imagen, introducción propia y metadato de pulsación larga. En el código actual, el [receptor de eventos](../app/src/main/java/com/foundfountains/glyphcompass/service/GlyphCompassService.kt:131) recibe la pulsación larga como [`GlyphToy.EVENT_CHANGE`](../app/src/main/java/com/foundfountains/glyphcompass/service/GlyphCompassService.kt:136). Traducirla a un único evento de dominio; no interceptar el toque corto. Liberar el renderer en fin de Toy o desconexión; el evento AOD, si se habilita tras validación, solo refresca el frame. Comprobar que un callback tardío no borra ni sobrescribe el frame del otro Toy. El lienzo 15×15 de abajo es lógico: consultar el tamaño soportado por el SDK y mapearlo a la matriz física (25×25 según la configuración documentada para Phone (3)). No enviar 225 valores directamente al hardware de 625 LEDs.

## 2. Modelo y máquina de estados Kotlin

Guardar preferencias en un DataStore tipado con Kotlin Serialization. Usar claves estables de piloto, no acrónimos ni dorsales: la capa de datos resuelve la identidad entre proveedores y aporta el dorsal de la sesión. El orden de favoritos es parte de la preferencia. Al editar, deduplicar y normalizar el timeout (por ejemplo, 5–120 s). Si ningún favorito aparece en el roster y el Top 3 no aporta entradas, usar el líder disponible; no meterse en un ciclo vacío.

```kotlin
import java.time.Instant
import kotlinx.serialization.Serializable

@Serializable enum class Density { MINIMAL, FULL }
@Serializable enum class IdFormat { ACRONYM, NUMBER }
enum class Critical { RED, SC, VSC }

@Serializable data class UserPreferences(
    val favoriteIds: List<String> = emptyList(),
    val includeTop3: Boolean = true,
    val density: Density = Density.MINIMAL,
    val idFormat: IdFormat = IdFormat.ACRONYM,
    val showSc: Boolean = true,
    val showVsc: Boolean = true,
    val showRed: Boolean = true,
    val returnSeconds: Int = 15,
) {
    fun shows(kind: Critical) = when (kind) {
        Critical.RED -> showRed
        Critical.SC -> showSc
        Critical.VSC -> showVsc
    }
}

data class Driver(val id: String, val code: String?, val number: Int?, val position: Int?)
sealed interface Progress {
    data class Laps(val current: Int?, val total: Int?) : Progress
    data class SessionClock(val remainingSeconds: Long?) : Progress
}
data class Alert(val episodeId: String, val kind: Critical)
data class NextSession(val label: String, val startsAt: Instant)

sealed interface Session {
    data object Waiting : Session  // ventana abierta, sin confirmación de inicio
    data class Live(
        val key: String,
        val fresh: Boolean,
        val drivers: List<Driver>,
        val progress: Progress?,
        val alert: Alert?,       // incidente global vigente, no el último mensaje recibido
    ) : Session
    data class OffTrack(val podium: List<Driver>, val next: NextSession?) : Session
}

enum class OffPage { PODIUM, COUNTDOWN }
data class ToyState(
    val sessionKey: String? = null,
    val selectedId: String? = null,
    val lastPressAt: Long? = null,
    val revealUntil: Long = 0,
    val offPage: OffPage = OffPage.PODIUM,
    val alertId: String? = null,
    val blinkUntil: Long = 0,
)

sealed interface View {
    data object Waiting : View
    data object Stale : View
    data object NoDriver : View
    data class Position(val position: Int?) : View
    data class Identifier(val label: String) : View
    data class Full(val position: Int?, val label: String, val progress: Progress?) : View
    data class Warning(val kind: Critical, val blink: Boolean) : View
    data class Podium(val labels: List<String>) : View
    data class Countdown(val next: NextSession?) : View
}

// El runtime invoca step en cambios de snapshot, preferencias, pulsación o vencimiento.
// now es elapsedRealtime en ms; solo LongPress pasa longPress=true.
fun step(old: ToyState, session: Session, p: UserPreferences, now: Long,
         longPress: Boolean = false): Pair<ToyState, View> {
    when (session) {
        Session.Waiting -> return ToyState() to View.Waiting
        is Session.OffTrack -> {
            val previous = if (old.sessionKey == null) old.offPage else OffPage.PODIUM
            val page = if (!longPress) previous else when (previous) {
                OffPage.PODIUM -> OffPage.COUNTDOWN
                OffPage.COUNTDOWN -> OffPage.PODIUM
            }
            val view = when (page) {
                OffPage.PODIUM -> View.Podium(session.podium.take(3).map { label(it, p) })
                OffPage.COUNTDOWN -> View.Countdown(session.next)
            }
            return ToyState(offPage = page) to view
        }
        is Session.Live -> {
            var s = if (old.sessionKey == session.key) old else ToyState(sessionKey = session.key)
            val ranked = session.drivers.filter { it.position != null }.sortedBy { it.position }
            val byId = session.drivers.associateBy { it.id }
            val top = if (p.includeTop3) ranked.take(3) else emptyList()
            val ring = (top + p.favoriteIds.mapNotNull(byId::get)).distinctBy { it.id }
                .ifEmpty { ranked.take(1).ifEmpty { session.drivers.take(1) } }
            val timeout = p.returnSeconds.coerceIn(5, 120) * 1000L
            val expired = s.lastPressAt?.let { now - it >= timeout } == true
            if (expired || ring.none { it.id == s.selectedId }) {
                s = s.copy(selectedId = null, lastPressAt = null, revealUntil = 0)
            }
            if (p.density == Density.FULL) s = s.copy(revealUntil = 0)
            val base = ring.firstOrNull { it.id == s.selectedId } ?: ring.firstOrNull()
            val alert = session.alert?.takeIf { session.fresh && p.shows(it.kind) }
            if (s.alertId != alert?.episodeId) {
                s = s.copy(alertId = alert?.episodeId, blinkUntil = if (alert != null) now + 2000 else 0)
            }
            if (longPress && alert == null && session.fresh && base != null && ring.size > 1) {
                val next = ring[(ring.indexOf(base) + 1) % ring.size]
                s = s.copy(selectedId = next.id, lastPressAt = now,
                    revealUntil = if (p.density == Density.MINIMAL) now + 2000 else 0)
            }
            val driver = ring.firstOrNull { it.id == s.selectedId } ?: ring.firstOrNull()
            val view = when {
                !session.fresh -> View.Stale
                alert != null -> View.Warning(alert.kind, now < s.blinkUntil)
                driver == null -> View.NoDriver
                p.density == Density.FULL -> View.Full(driver.position, label(driver, p), session.progress)
                now < s.revealUntil -> View.Identifier(label(driver, p))
                else -> View.Position(driver.position)
            }
            return s to view
        }
    }
}

private fun label(driver: Driver, p: UserPreferences): String = when (p.idFormat) {
    IdFormat.ACRONYM -> driver.code ?: driver.number?.toString() ?: "---"
    IdFormat.NUMBER -> driver.number?.toString() ?: driver.code ?: "---"
}
```

### Contratos del runtime y del renderer

- La selección manual se conserva por identidad cuando cambia el orden de carrera; al vencer el timeout se vuelve al primer piloto **actual**, sin transición automática de ID. La pulsación durante una alerta visible se ignora para evitar cambios invisibles; no reinicia el timeout. Una segunda pulsación válida durante la transición sustituye la selección y su plazo. El estado transitorio se reinicia al salir del Toy.
- El normalizador produce un solo incidente global activo: prioridad RED, SC, VSC entre incidentes habilitados y realmente vigentes. No usar banderas locales como alerta global. Purgar episodios cancelados, datos de otra sesión y mensajes fuera de orden; distinguir fin de SC/VSC y reanudación. Una repetición de API conserva la misma clave de episodio y no vuelve a disparar el destello. Al recuperar datos frescos tras una pérdida de conexión se puede volver a anunciar la alerta activa. El motor de dominio comprueba otra vez el interruptor. Cambiar un interruptor recalcula el incidente a partir de la misma caché, sin esperar red.
- Programar el próximo vencimiento en vez de un loop permanente: fin de identificación, retorno, cambio de fase de alerta, caducidad de datos o salto de unidad de cuenta atrás. Serializar cambios con un único consumidor y recalcular plazos al despertar. La alerta alterna icono brillante y apagado cada 500 ms desde el inicio del episodio visual durante 2 s; después deja el icono fijo hasta que termine o se silencie. Limitar el brillo y apagar al perder el enlace. Solo enviar un frame cuando cambie.
- Minimalista: P4 con fuente gruesa; dos dígitos grandes sin prefijo cuando no quepa (por ejemplo 12). Diseño Completo: dos líneas, primera con posición e ID compactos, segunda con vueltas o reloj. En 15×15, usar fuente compacta o quitar separadores (por ejemplo 4ALO y 42/58) para evitar recortes; si un valor no se conoce, mostrar guiones o dejar esa línea vacía. Para podio, usar tres líneas compactas o páginas temporizadas si hacen falta más píxeles. La cuenta atrás usa el inicio UTC de la siguiente sesión, con ejemplos FP1 -14H y RACE -2D; nunca mostrar tiempo negativo si ya pasó el inicio.

## 3. Arte ASCII — 15 columnas × 15 filas

Punto = apagado. Almohadilla = encendido. Los tres recuadros son fotogramas independientes.

**P4 — vista a distancia**

```text
...............
...............
..#####..##..#.
..#####..##..#.
..##.##..##..#.
..##.##..##..#.
..#####..#####.
..#####..#####.
..##.........#.
..##.........#.
..##.........#.
..##.........#.
..##.........#.
...............
...............
```

**ALO — transición de 2 segundos**

```text
...............
...............
...#..#....###.
...#..#....###.
..#.#.#....#.#.
..#.#.#....#.#.
..###.#....#.#.
..###.#....#.#.
..#.#.#....#.#.
..#.#.#....#.#.
..#.#.###..###.
..#.#.###..###.
...............
...............
...............
```

**SC — fase encendida y vista fija posterior**

```text
...............
....###..###...
....#....#.....
....###..#.....
......#..#.....
....###..###...
...............
...............
.....#####.....
....#.....#....
...#########...
..##.#####.##..
...##.....##...
...............
...............
```

## 4. Orden de implementación y aceptación

1. Integrar módulo y pantalla Compose con un repositorio simulado. Comprobar que el orden de favoritos y los seis controles de modo, formato, timeout y alertas persisten tras reiniciar.
2. Añadir el reductor y pruebas unitarias con reloj falso: volver a posición en 2.000 ms, reiniciar el plazo en otra pulsación, retorno al primer piloto en el timeout, favoritos duplicados y ausentes, cambio de líder, sesión nueva y vacía, y alternancia post-sesión. Probar los tres interruptores, eventos fuera de orden y deduplicación del parpadeo. Añadir pruebas de cuadros de 225 píxeles y adaptación al dispositivo.
3. Integrar proveedores y el programador. Simular retraso, roja con reanudación, cambio de UTC, 429, error de acceso al directo, caída de red y resultado de libres ausente. Verificar que no hay sondeo periódico fuera de las ventanas y que un inicio no autorizado no provoca un crash.
4. Registrar el Toy y validar en Nothing Phone (3): pantalla apagada, toque corto del sistema, pulsación larga, alerta manteniendo el carrusel, salida y vuelta al Toy, cambio a la brújula sin frames cruzados y detención al deshabilitar. Validar restricciones de Android 14/15 y si el vínculo de Nothing OS sostiene el seguimiento sin servicio adicional en el firmware objetivo.

Este documento no instala ni modifica servicios, y el Kotlin es una referencia para implementar y probar después de aprobar el diseño.
