# Oscuma DH Turbo v0.2.10 — instalación y uso

Para **Folia 26.3, Java 25 y cliente Distant Horizons 3.4.0**. El plugin mantiene el nombre Bukkit `DHSupport`, la ruta de base de datos y los identificadores de mundos.

La v0.2.10 corrige las solicitudes repetidas de secciones grandes que contienen terreno protegido y el límite de identidad que desactivaba la persistencia con paquetes grandes de estructuras. Conserva el perfil de rendimiento y la configuración de v0.2.9; basta sustituir el JAR. El diagnóstico está en [diagnostico-0.2.10.md](diagnostico-0.2.10.md) y las pruebas del JAR final en [validacion-0.2.10.md](validacion-0.2.10.md). Las mediciones anteriores de v0.2.9 permanecen en [performance-0.2.9.md](performance-0.2.9.md) y no equivalen al contador de chunks/s del cliente.

## Actualizar

1. Detén el servidor limpiamente y conserva una copia de `plugins/DHSupport` y de tu configuración. Un apagado limpio permite terminar las escrituras y cerrar SQLite.
2. Sustituye el JAR de DHSupport por `Oscuma-Distant-Horizons-Turbo-v0.2.10.jar`. Deja una sola implementación de DHSupport en `plugins`.
3. Conserva `data.sqlite` y la misma `database_path`. No cambies `server_key`, `level_key_prefix` ni los identificadores de los mundos. Si copias una base mientras el servidor sigue activo, la copia debe incluir un estado SQLite consistente con su WAL; evita borrar archivos laterales vivos.
4. Aplica la configuración preparada o integra las opciones siguientes. El archivo preparado para OscumaCraft mantiene los radios por mundo y los ajustes previos de terreno.
5. Inicia el servidor, verifica la versión en el registro y consulta `/dhs status`. Conecta un cliente compatible y comprueba que aumenten las lecturas reutilizadas y los guardados. La nueva línea `Persistencia de predicciones [mundo]` muestra si la huella está pendiente, activa, desactivada por configuración o no disponible con su motivo; esta comprobación complementa el contador de errores SQL.

`/dhs reload` sirve para cambios de configuración; reemplazar el JAR requiere un stop/start limpio. Esta entrega no instala ni reinicia automáticamente el servidor de producción.

## Perfil de rendimiento

Estos valores son los del archivo preparado; el JAR genérico conserva Turbo desactivado hasta que se active globalmente o por mundo.

```yaml
client_lod_request_concurrency_limit: 64
server_lod_request_concurrency_limit: 128

turbo_enabled: true
turbo_workers: 16
turbo_initial_workers: 8
turbo_pending: 128
turbo_snapshot_concurrency: 4
turbo_compression_preset: 1
turbo_coarse_lods: true
turbo_persist_lods: true

turbo_load_guard: true
turbo_cpu_limit_percent: 90
turbo_mspt_reduce: 40
turbo_mspt_pause: 50

turbo_prefetch_enabled: true
turbo_prefetch_lookahead_seconds: 12
turbo_prefetch_max_chunks: 64
turbo_prefetch_interval_ticks: 20
```

Los límites de solicitudes y `turbo_pending` son techos de trabajo concurrente; no fijan una tasa de chunks/s. La capacidad de generación comienza en ocho y se adapta al CPU, MSPT y retraso de los schedulers, hasta el máximo de trabajadores configurado. Los workers quedan libres mientras esperan SQLite, snapshots o un permiso de generación.

El preset de compresión admite 0–3 y usa XZ sin pérdida. El valor 1 reduce trabajo de compresión a cambio de un incremento moderado de bytes; 0 favorece aún más CPU sobre tamaño y 3 conserva la elección anterior. Cambiar el preset no modifica el terreno decodificado ni exige borrar LODs. Las mediciones de compresión aislada no son un multiplicador de generación total.

La protección reduce admisión a partir de 40 MSPT y pausa trabajo nuevo a partir de 50 MSPT. El trabajo ya admitido puede terminar. La carga se obtiene del global y una muestra acotada de regiones con jugadores; un MSPT bajo por sí solo no demuestra que sobren núcleos de CPU. Mantén el guard activado durante la primera comparación en tu servidor.

El límite del mundo vanilla sigue leyéndose en su scheduler propietario. Cuando un administrador ya usa límites fijos de DHS con `use_vanilla_world_border: false`, la nueva ruta evita ese salto de scheduler. El archivo preparado no cambia el tipo de límite para conseguir una cifra más alta.

## Anticipación al moverse o volar

La precarga automática observa desplazamientos de jugadores que usan DH y prepara un corredor pequeño por delante. Usa diferencias de posición, de modo que también detecta vehículos que desplazan al jugador mediante teleports sucesivos; ignora saltos grandes. La proyección usa 12 segundos de movimiento y se limita a 64 chunks hacia delante, con una distancia mínima próxima y algunas secciones laterales; el footprint completo puede extenderse más allá del punto proyectado.

Las posiciones se leen en el scheduler de entidad correspondiente. Con jugadores conectados se admiten como máximo dos trabajos anticipados a la vez. En un servidor vacío, la preparación manual puede ocupar la capacidad adaptativa libre. Las peticiones pendientes de los jugadores detienen nuevas admisiones de fondo, y si un jugador pide una sección que ya se está preparando, comparte y promueve ese trabajo.

La anticipación reduce cálculos futuros solo cuando acierta la zona que se va a solicitar. No modifica el presupuesto de CPU del cliente ni obliga a DH a dibujar secciones que todavía no ha pedido.

## Preparar una zona progresivamente

```text
/dhs turbo pregen world 0 0 1024 progressive
/dhs turbo status
/dhs turbo stop
/dhs turbo resume
```

En el primer comando:

- `world` es el nombre real del mundo.
- `0 0` son coordenadas centrales X/Z **en bloques**.
- `1024` es el radio **en chunks**, con rango permitido 1–1024.
- `progressive` prepara detalle 8, luego 7 y después 6. Puede sustituirse por `6`, `7` u `8` para preparar un solo nivel.

La zona es cuadrada. Cada fase recorre primero las secciones próximas al centro. Una sección detalle 8 cubre 256×256 bloques y una detalle 6 cubre 64×64; ambas codifican 4096 columnas, por lo que el nivel grueso representa menos detalle por columna. El plan pasa a la fase siguiente cuando terminan las solicitudes de la fase anterior.

Para un centro alineado y radio 1024, un plan completo visita 344064 secciones entre los tres niveles. Es un trabajo grande: el plan es un iterador y no asigna una lista de cientos de miles de tareas. La base crece con los LODs guardados. No se crean chunks jugables para predecir terreno ausente, ni se completan chunks parciales. Los datos reales existentes conservan prioridad.

`/dhs turbo stop` detiene nuevas admisiones automáticas y manuales; las ya aceptadas pueden terminar y guardarse. `/dhs turbo resume` reactiva la anticipación por movimiento. Para reiniciar el plan de una zona, repite el comando `pregen`; los LODs ya guardados y válidos se reutilizan. El cursor del plan no se conserva al reiniciar o recargar, pero los datos SQLite sí.

Usa **`/dhs turbo pregen`** para este flujo. El comando histórico `/dhs pregen` mantiene su comportamiento anterior.

El cliente recibe niveles gruesos únicamente cuando solicita esas secciones. Preparar un nivel 8 no sustituye de forma forzada una solicitud de nivel 6 ni envía padres no solicitados. La política del cliente y su conversión/renderizado siguen determinando cuándo aparece el horizonte.

## Datos guardados y actualización desde v0.2.8/v0.2.9

| Datos | Ubicación y reutilización |
| --- | --- |
| LODs originales y secciones completamente reales | Tabla `lods` del mismo `data.sqlite`. |
| Secciones predichas, mixtas y niveles gruesos | Tabla `turbo_lods`, con coordenadas, nivel, identidad del generador, estado de las fuentes, payload y timestamp. |
| Caché RAM | Aceleración temporal; expulsar una entrada de RAM no elimina su copia SQLite. |

La tabla `turbo_lods`, ya utilizada por v0.2.8, no sustituye ni vacía la original; se crea automáticamente si todavía no existe. Las predicciones persistidas no caducan simplemente por el paso del tiempo o por reiniciar. Al cambiar realmente recursos, generador, ajustes, servidor o terreno, se rechaza la entrada obsoleta y se reconstruye cuando corresponda.

La v0.2.9 incluye un alias de compatibilidad para el **JAR exacto v0.2.8 entregado**, SHA-256 `610ff60dd6a7759993cef4debdfc70dff66c175f17b44f3d9d3cd914a79a11e5`. Calcula la huella anterior con los mismos recursos y ajustes y la identidad conocida del código compatible. También reconoce las dos huellas anteriores que resultan de una plantilla vacía temporal de Minecraft 26.3, ausente en los recursos, que puede aparecer durante la generación real y desaparecer al reiniciar. Así puede reutilizar su trabajo sin aceptar filas de otro mundo, semilla, configuración, versión de servidor o procedencia. La lectura no recomprime ni cambia los timestamps. La identidad nueva excluye únicamente plantillas vacías temporales sin una fuente; los archivos de plantilla y los overrides en memoria no vacíos siguen comprobándose. Así evita que ese detalle temporal invalide trabajo nuevo al reiniciar. Otros builds antiguos pueden necesitar regeneración de predicciones; las filas reales históricas se conservan.

La v0.2.10 también reconoce la identidad canónica del **JAR exacto v0.2.9 entregado**, SHA-256 `73de585476e12e904785ceb4fa366c2ea84d6eba1a22e0762ed154b354710969`. Reutiliza sus filas compatibles sin recomprimirlas ni cambiar sus fechas. Los presupuestos ampliados permiten comprobar paquetes grandes completos y las plantillas se procesan temporalmente, sin llenar el repositorio de Minecraft.

Lo que una versión anterior dejó únicamente en RAM no puede recuperarse del disco después de detenerla. No se importan los viejos archivos `.tdc`. Las secciones que vuelvan a solicitarse se calculan y quedan guardadas por la ruta actual.

SQLite conserva WAL, `synchronous=FULL` y confirmación antes de responder que un resultado nuevo quedó guardado. Se agrupan operaciones compatibles sin cruzar invalidaciones ni otras barreras de orden. Si una escritura falla, no se registra como guardado exitoso. El plan manual se detiene con un error; la anticipación automática registra el fallo y aplica un intervalo de espera a esa sección antes de volver a intentarlo.

## Comprobar la mejora

Mantén iguales la versión/configuración de DH, el preset de CPU del cliente, el radio, la posición, el mundo, los recursos y la carga de jugadores. Compara por separado una zona sin datos y una segunda visita con datos guardados. Cambiar de Minimum CPU a “I paid for the whole CPU” entre pasadas no permite atribuir el cambio al plugin.

`/dhs status` informa secciones/s del servidor, distribución por detalle, cola, admisión, medias de muestreo/codificación y operaciones SQLite. El contador del HUD del cliente también incorpora la política de solicitudes y el procesamiento del cliente, y pondera las secciones por su tamaño; no es la misma unidad.

Revisa `/dhs turbo status` para saber si el fondo trabaja, espera peticiones de jugadores, está detenido o encontró un error. Los detalles de las pruebas ejecutadas, los resultados de rendimiento y lo aún no medido están en [el informe de v0.2.9](performance-0.2.9.md).
