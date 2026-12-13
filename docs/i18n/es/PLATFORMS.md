# Plataformas e instalación

HentaiPark nació como una aplicación exclusiva para teléfonos Android. **La versión para teléfonos Android sigue siendo la única que recomiendo para el uso diario.** Es la única cuya interfaz y manejo he probado y afinado en dispositivos reales. La versión para tabletas Android y todos los demás clientes siguen en fase de prototipo.

<a id="android"></a>

## Teléfonos Android

El APK requiere Android 7.0 o posterior. En la mayoría de los teléfonos corresponde `arm64-v8a`.

## Tabletas Android

Se usan los mismos APK que en los teléfonos. Elige el de la arquitectura de tu dispositivo. La interfaz y los controles de la tableta siguen en pruebas.

<a id="ios"></a>

## iPhone

Se necesita iOS 15 o posterior. Firma el IPA antes de instalarlo; los archivos `unsigned` requieren una nueva firma. La instalación depende del perfil de aprovisionamiento. Al actualizar, conserva el identificador del paquete y la identidad de firma para mantener el acceso a los datos y al llavero. No se pueden instalar actualizaciones desde la aplicación.

iOS puede suspender descargas, grabaciones y traducciones en segundo plano. Mantén la aplicación abierta durante tareas largas. El sistema programa las comprobaciones de suscripciones y puede detenerlas si fuerzas el cierre. El HLS sin conexión conserva la lista y los segmentos. Los juegos HTML requieren iOS 17 para aislar las partidas. Flash no es compatible y los marcos de otro origen pueden no recibir las teclas virtuales. El bloqueo oculta la vista previa del selector de aplicaciones. No hay bloqueo general de capturas, cambio de página con las teclas de volumen ni selección manual de la frecuencia de refresco. Algunas verificaciones no se pueden completar en iOS; la reproducción y las descargas dependen de los formatos admitidos.

## iPad

En iPadOS 15 o posterior se puede probar el mismo IPA que en iPhone. Consulta el [apartado de iPhone](#ios) para la firma y las limitaciones de las tareas en segundo plano y los formatos multimedia.

## macOS

El ZIP universal de vista previa para macOS 12 o posterior admite Apple silicon e Intel. Cuenta con firma ad hoc y aún no tiene la certificación de Apple.

## Windows

En Windows, elige el instalador o el ZIP portátil para x64 o ARM64 según tu dispositivo. Descomprime el ZIP portátil para ejecutarlo. Los archivos marcados como `unsigned` no están firmados. Las copias de Windows incluyen anotaciones, recursos de la taberna y conversaciones. Las sesiones de los sitios son opcionales. Conserva el original y comprueba los pasajes y conversaciones restaurados.

## Linux

La versión preliminar GTK permite explorar, leer y descargar. Usa GStreamer para la reproducción y WebKitGTK para iniciar sesión. Solo se ha probado un `.deb` compilado localmente en Ubuntu 26.04 x86_64. Quedan por verificar otras distribuciones, arquitecturas y la paridad funcional de escritorio. Consulta la [guía de compilación y limitaciones](../../linux/DEVELOPMENT.md).

## Web

Puedes [alojarla en tu servidor](../../../clients/web/DEPLOYMENT.md) para una persona. El acceso remoto requiere una credencial de la instancia. Se recomienda HTTPS. En una red privada de confianza también se puede usar HTTP. Los clientes no se sincronizan automáticamente. Web admite JSON y `.parkbak`. Las secciones compartidas de .parkbak incluyen colecciones, historial, progreso, notas, suscripciones, recursos y conversaciones de la taberna, ajustes comunes y sesiones opcionales. Consulta los elementos omitidos en el informe. Comprueba los favoritos y el progreso tras la importación y guarda por separado los archivos descargados.
