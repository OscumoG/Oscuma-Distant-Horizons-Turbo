# Oscuma Distant Horizons Turbo

Diseño inicial — 2 de diciembre de 2026. **No es una implementación todavía.**

## Objetivo

Portar el motor de generación distante de Turbo for Distant Horizons al plugin Distant Horizons Support (DHS) para Paper/Folia. Generar LODs del terreno que Minecraft aún no ha generado, sin crear ni guardar chunks jugables por peticiones de DH. El cliente conserva Distant Horizons estándar, sin mod adicional; el servidor no transmite la semilla deliberadamente. No se promete protección absoluta frente a inferencia de semillas a partir del terreno.

## Fuentes verificadas

- JAR aportado: DistantHorizonsSupport-0.15.0-SNAPSHOT.jar, SHA-256 8c7a3b8c2bff77acd7e80bf22d868eb485cf6c05c48bbd84feb9bff28e5f367c. Inspección estática mediante javap y lectura de plugin.yml/config.yml.
- [DHS upstream](https://gitlab.com/distant-horizons-team/distant-horizons-server-plugin/), [licencia GPL-3.0-only](https://modrinth.com/plugin/distant-horizons-support).
- [Turbo upstream (MIT)](https://github.com/Pocky-l/dhturbo), [documentación técnica 26.3](https://github.com/Pocky-l/dhturbo/blob/26.3/docs/how-it-works.md).
- [SurfaceSampler](https://github.com/Pocky-l/dhturbo/blob/26.3/common/src/main/java/com/pockyl/dhturbo/surface/SurfaceSampler.java), [SurfaceTile](https://github.com/Pocky-l/dhturbo/blob/26.3/common/src/main/java/com/pockyl/dhturbo/surface/SurfaceTile.java), [ColumnBuilder](https://github.com/Pocky-l/dhturbo/blob/26.3/common/src/main/java/com/pockyl/dhturbo/surface/ColumnBuilder.java), [LodTileWriter](https://github.com/Pocky-l/dhturbo/blob/26.3/common/src/main/java/com/pockyl/dhturbo/dh/LodTileWriter.java), [TurboWorldGenerator](https://github.com/Pocky-l/dhturbo/blob/26.3/common/src/main/java/com/pockyl/dhturbo/dh/TurboWorldGenerator.java).
- [Folia schedulers](https://docs.papermc.io/paper/dev/folia-support/).

No se ha confirmado aún la versión exacta de Minecraft/Folia del servidor ni el commit de DHS correspondiente al snapshot. El port debe fijar ambos y la rama/commit de Turbo de esa misma versión; no basta con la versión del cliente. No se ha compilado ni probado en juego.

## Hallazgos sobre el JAR

- plugin.yml declara DHSupport, folia-supported: true, clase principal no.jckf.dhsupport.bukkit.DhSupportBukkitPlugin.
- DhSupport.getLod(UUID, SectionPosition) consulta SQLite; ante falta de datos llama a generateLod(UUID, SectionPosition, boolean).
- generateLod prepara los chunks de la sección antes de queueBuilder; su lambda llama a WorldInterface.loadOrGenerateChunkAsync cuando se permite generar terreno nuevo. Cambiar únicamente builder_type no elimina ese coste. generate_new_chunks=false evita generación nueva, pero por sí solo no sintetiza LODs. discard_new_chunks no garantiza cero escrituras.
- Lod.width = 64. LodHandler acepta detailLevel=6 y solicita dividir otros niveles mediante TYPE_SECTION_REQUIRES_SPLITTING. Cada sección cubre 64 x 64 bloques, 16 chunks y 4096 columnas. El repo almacena por UUID, x, z; no distingue nivel de detalle. El protocolo actual debe conservarse en v1.
- Lod, DataPoint, IdMapping, Beacon y FullDataSourceResponseMessage son el camino existente de codificación/envío; LZMA2 por defecto. DataPoint contiene altura, comienzo Y, luz e índice de material/bioma. Validar orden, coordenadas verticales relativas a minY y propiedades en pruebas de ida y vuelta.
- Lod.encodeColumnGenerationStep() rellena todas las columnas con LIGHT en un buffer estático. No debe reutilizarse así para datos sintéticos: distinguir por columna el estado de generación, comprobar la fusión en DH 3.3 y evitar que una aproximación impida el refresco de datos reales. Turbo usa FEATURES para LODs rápidos y NOISE para previsualizaciones.
- WorldHandler escucha eventos y touchLod/updateTouchedLods actualizan secciones; mantener ese mecanismo y garantizar regeneración híbrida cuando un chunk real aparece. Eliminar carreras entre generación y eventos usando revisiones.
- queueBuilder ya intenta compartir solicitudes, pero verificar deduplicación atómica, cancelación y excepciones. El límite global de solicitudes y workers debe ser finito.

## Arquitectura propuesta

```text
DH cliente -> LodHandler -> getLod -> repositorio
                             |
                      falta / versión obsoleta
                             |
                   HybridLodProvider (nuevo)
                   /                         \
         chunks existentes                chunks ausentes
     snapshots sin generación         Turbo ColumnBuilder
                   \                         /
                    columnas por sección
                        |         |
                  origen REAL / TURBO por chunk
                        |
             encoder DHS + caché + respuesta DH
```

1. Fork del código fuente original de DHS, no parche binario de producción. Conservar identidad DHSupport, claves de nivel, canales de mensajes y datos; documentar migración reversible. GPL-3.0-only para distribución del fork combinado, conservar avisos GPL/MIT y atribución a Jckf, equipo de DH y Pocky.
2. Extraer generación de Turbo de su módulo common. La rama 26.3 usa NMS (SurfaceSampler recibe RegistryAccess, NoiseGeneratorSettings, BiomeSource, seed; construye RandomState propio; ThreadLocal de muestreo). ColumnBuilder es el punto de adaptación: build(minX,minZ,spacing,width,preview,Sink) entrega bioma y capas con BlockState, skyLight, bottom y top. LodTileWriter depende del API de DH y se sustituye por un adaptador DHS. Portar dependencias de Config, WorldgenApi, NoiseBinder y Platform necesarias, no los loaders, networking de semilla, mixins de cliente ni refiner original.
3. Capturar contexto de generación por mundo (generador real, registros, settings, bioma, límites Y, seed y estructuras permitidas) en ciclo de vida apropiado, usando NMS del servidor compilado con paperweight userdev y adaptador por versión. Validar NoiseBasedChunkGenerator y comparar con muestras reales; deshabilitar Turbo en mundos no compatibles. No usar settings vanilla si el mundo utiliza otros.
4. En DhSupport.generateLod, bifurcar antes de loadOrGenerateChunkAsync; para cada chunk existente cargar snapshot sin generación y en el hilo propietario cuando corresponda. Para ausentes calcular columnas mediante Turbo. Tratar estados desconocidos/errores como desconocidos, no como ausentes. Indexar existencia de chunks sin escanear todo el mundo al arranque, con API segura y caché por región. En secciones mixtas los datos reales tienen prioridad.
5. Crear TurboDhsEncoder que transforme las capas de ColumnBuilder en IdMapping y DataPoint, construya Lod con sus 4096 columnas y codifique pasos de generación por columna. Respetar material_map, líquidos, biome keys, estados, orden y luz; no inventar balizas ni datos de jugadores en terreno sintético. Pruebas de cliente DH sin Turbo obligatorias.
6. Guardar origen REAL/TURBO por chunk y revisión de configuración/algoritmo en caché o tabla auxiliar; conservar el formato de la tabla principal compatible con el fork o migrar explícitamente. Una actualización de mundo/terreno real invalida los LODs sintéticos correspondientes y nunca los degrada. Revalidar antes del commit de una sección por si apareció un chunk mientras se calculaba. Limitar bytes, memoria, TTL y concurrencia. No borrar la base existente por defecto.
7. Generación pura en pool acotado propio, contextos de ruido por hilo. No acceder a ServerLevel vivo, POI, light engine, chunk map, entidades, Bukkit mutable o estructuras con efectos laterales desde ese pool. Acceso a snapshots y estado mutable vía schedulers adecuados; auditar VirtualLevel y replay de features. Cerrar workers y cancelar futuras tareas al deshabilitar/world unload.
8. Fallback seguro: por defecto solo datos existentes si Turbo falla o no es compatible; generación real de chunks por DH deshabilitada. No usar ExactChunks inicialmente ni generar por defecto para compensar una excepción. La generación normal cuando un jugador explora no cambia.
9. Priorizar solicitudes cercanas, antigüedad, dirección/velocidad (capturadas con entity scheduler), equidad por jugador; pausar con MSPT regional alto o carga de CPU/cola. Empezar con 1–2 workers configurables y backpressure; ajustar con métricas. No hacer depender ticks de futures de generación.
10. La función HorizonFill del mod cambia la planificación y el quadtree del cliente, principalmente en singleplayer. El cliente estándar y DHS detailLevel=6 no obtienen automáticamente ese horizonte completo en segundos. Primero respetar el protocolo; estudiar soporte de secciones gruesas y refinamiento posterior en v2 solo si el cliente estándar lo acepta sin cambios.

## Etapas y criterios de aceptación

- v0.1.0: Overworld noise-based, superficie, biomas, agua, snapshots reales y secciones mixtas. Cero chunks jugables creados por peticiones Turbo. Validar codificación, límites y regeneración al explorar.
- v0.2.0: Vegetación/estructuras mediante virtualización, validación con datapacks reales. Auditar estructuras porque pueden acceder a estado del mundo o facilitar localización de recursos.
- v0.3.0: ProfileTerrain para Nether y End; Incendium/Nullscape/Stellarity y dimensiones adicionales se habilitan individualmente tras verificar sus generadores y reglas.
- v1.0.0: perfilado, protección de carga, caché, compatibilidad cliente, migración/rollback y prueba de duración en staging; probar reinicio y unload seguro, no prometer hot reload hasta comprobarlo.

Benchmark con misma semilla, datapacks, versión, distancia, CPU y caché fría. Comparar DHS original con Turbo usando bases separadas; registrar LODs/s, CPU-segundos/sección, latencia p50/p95, MSPT regional p95/p99, RAM, tamaño SQLite, bytes de archivos .mca y cantidad de chunks nuevos. Usar un mundo de pruebas; generar chunks de referencia solo en una copia para medir alturas, biomas, vegetación y estructuras. Probar zonas negativas, fronteras, dimensiones, cambios en construcciones, exploración concurrente y múltiples jugadores. Meta preliminar >=3x en generación de superficie; no garantía. Turbo publica ~7x en su propio benchmark, no transferible sin medir.

## Pendiente inmediato

Obtener fuentes/commit exacto de DHS, versión/build de Folia del servidor, JDK y dev bundle correspondientes; fijar commit de Turbo y preparar un build reproducible. No subir el JAR del servidor, datos de mundos, semilla ni configs privadas a este repositorio público. No desplegar en producción hasta verificar los criterios.
