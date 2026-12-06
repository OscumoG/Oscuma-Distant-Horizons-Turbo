# Oscuma DH Turbo 0.2.0-rc.1 — instalación y uso

Este candidato corresponde a Minecraft **26.3**, Java **25** y Distant Horizons
**3.4.0**, protocolo 17. El cliente utiliza el mod original de DH. El nombre
interno del plugin sigue siendo **DHSupport** para conservar la configuración,
las claves de servidor y mundo y la base de datos existente.

Los resultados y el alcance de las pruebas se describen en el
[README](../README.md), la [verificación del protocolo](../testbed/PROTOCOL-3.4.md)
y el [registro del servidor objetivo](compatibility-target.md).

## Sustituir el plugin

1. Detén el servidor y conserva una copia del JAR anterior y de la carpeta
   `plugins/DHSupport`.
2. Sustituye el JAR anterior por
   `Oscuma-Distant-Horizons-Turbo-0.2.0-rc.1.jar`. Debe quedar una sola
   implementación de DHSupport en `plugins`.
3. Conserva `plugins/DHSupport/config.yml`, `data.sqlite` y las claves de los
   mundos. La actualización del protocolo no requiere borrar ni migrar esa
   base de datos.
4. Integra los ajustes de abajo en el YAML existente y arranca el servidor.
   Cambia los nombres del ejemplo por los nombres reales de tus mundos.
5. Conecta un cliente de Minecraft 26.3 con DH 3.4.0 y consulta `/dhs status`.

El JAR `OscumaTurboSmoke.jar` pertenece exclusivamente al entorno automático de
prueba. No forma parte de la instalación del servidor.

Si usas el paquete descargable, `SHA256SUMS` identifica sus archivos y el
registro de validación identifica el commit que produjo el candidato. Puedes
comprobar el JAR con `sha256sum` en Linux o `Get-FileHash -Algorithm SHA256` en
PowerShell y comparar el resultado con ese registro.

## Activación por mundo

El archivo distribuido mantiene Turbo desactivado por defecto. Este ejemplo lo
activa únicamente en los tres mundos indicados y conserva límites de trabajo
moderados:

```yaml
generate_new_chunks: false
turbo_enabled: false
turbo_workers: 2
turbo_pending: 16

turbo_load_guard: true
turbo_cpu_limit_percent: 90
turbo_mspt_reduce: 40
turbo_mspt_pause: 50

turbo_disk_cache: true
turbo_disk_cache_entries: 4096
turbo_disk_cache_mib: 128
turbo_disk_cache_hours: 24

turbo_vegetation: approximate
turbo_structures: false

worlds:
  world:
    turbo_enabled: true
  world_nether:
    turbo_enabled: true
  world_the_end:
    turbo_enabled: true
```

Integra estas entradas en las secciones que ya existen; un YAML con dos claves
`worlds` puede ignorar parte de la configuración. Mantén también los ajustes
existentes de distancia, límites de solicitudes y permisos.

Para activar la reproducción virtual de vegetación y estructuras en un mundo,
añade `turbo_vegetation: replay` y `turbo_structures: true` a su sección. La
vegetación admite `off`, `approximate` y `replay`. El modo `replay` recurre a la
aproximación cuando una característica necesita acceso no compatible al mundo
real; las estructuras no compatibles se omiten. La configuración puede variar
por mundo.

Después de cambiar ajustes de Turbo, ejecuta `/dhs reload`. Esto renueva sus
trabajadores, contextos y cachés. Una sustitución del JAR requiere detener y
arrancar el servidor. Los cambios de claves de servidor o mundo tienen su
propio flujo de reconexión del cliente; no los cambies para activar Turbo.

## Qué comprobar

| Comprobación | Comportamiento esperado |
| --- | --- |
| `/dhs status` | Muestra la presión medida y el límite actual de trabajo de Turbo. |
| Terreno lejano sin explorar | Se generan datos LOD sin crear sus chunks de Minecraft. |
| Terreno ya generado | Se usan instantáneas reales, tomadas en su región. |
| Cambios y generación posterior | Invalidan los datos sintéticos y permiten su sustitución por datos reales. |
| Presión de ticks | Desde 40 MSPT reduce trabajo nuevo; desde 50 lo pausa. La recuperación es gradual. |
| Reinicio con caché activada | Reutiliza entradas válidas después de verificar identidad de generación y estado de los chunks. |

La medida de MSPT combina la región global con una muestra rotativa y limitada
de regiones de jugadores. No mide simultáneamente todas las regiones. Las
solicitudes aplazadas pueden reintentarse; las lecturas que aciertan en la caché
de memoria siguen disponibles.

La caché persistente está en `plugins/DHSupport/turbo-cache`, separada de
`data.sqlite`. Es prescindible y tiene límites de tamaño, entradas y caducidad.
Un archivo corrupto o una identidad de generación distinta provocan un nuevo
cálculo. Si un plugin cambia registros o plantillas en memoria sin emitir un
evento de recarga de recursos, recarga también Turbo para renovar la identidad.

## Alcance

Se admiten los entornos estándar Overworld, Nether y End con un generador de
ruido compatible y sin un generador Bukkit personalizado. Nether conserva sus
perfiles verticales y cavernas; End conserva islas y vacío. Los datos sintéticos
son una representación visual y no prometen reproducir todos los cambios que
otros plugins introduzcan durante la generación real.

La validación de Canvas identifica por separado la revisión de código
reconstruida y el binario instalado. Consulta el registro del servidor objetivo
para conocer exactamente qué artefactos y pruebas se ejecutaron.

## Volver a la versión anterior

Detén el servidor, restaura el JAR anterior y arráncalo con la carpeta
`plugins/DHSupport` conservada. La caché sintética separada no forma parte de la
base de datos original. Mantener las mismas claves evita crear identidades de
mundo distintas en los clientes.
