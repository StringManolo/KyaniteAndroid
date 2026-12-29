🇺🇸 [English](README.md) | 🇪🇸 Español | 🇷🇺 [Русский](README.ru.md) | 🇨🇳 [简体中文](README.zh-CN.md)

# KyaniteAndroid

Una alternativa a Termux para usuarios avanzados: [**Kyanite**](https://github.com/StringManolo/Kyanite), un pequeño rootfs con seguridad de memoria, escrito en Rust, que incluye `kpkg` y Brush, funcionando en Android. Está construido a partir de [KotlinApkTemplate](https://github.com/StringManolo/KotlinApkTemplate) y compilado íntegramente mediante GitHub Actions. Es un fork de [DebianLiveCD4Android](https://github.com/StringManolo/DebianLiveCD4Android).

<p align="center">
  <img src="KyaniteDemoGIF.gif" width="320" alt="Kyanite demo">
</p>

🌐 **[Sitio web oficial](https://stringmanolo.github.io/KyaniteAndroid/)** · Introducción para usuarios, capturas de pantalla, características y guía de descarga.

📱 **[Descargar Kyanite para Android](https://github.com/StringManolo/KyaniteAndroid/releases/latest/download/Kyanite.apk)**

- Kyanite funciona mediante **proot** (nuestro fork, [proot-firewall](https://github.com/StringManolo/proot-firewall)), no dentro de un prefijo al estilo de Termux.
- El rootfs de Kyanite es el archivo firmado `kyanite-rootfs-aarch64.tar.xz` de las releases de Kyanite, incluido dentro del APK (unos 8 MB). CI verifica su SHA-256 y su firma Ed25519 antes de empaquetarlo (véase Build).
- El software instalado posteriormente procede de `kpkg` / `apt` dentro de Kyanite; la aplicación no depende del contenido del rootfs.
- La emulación de terminal reutiliza `terminal-emulator` / `terminal-view` de Termux, con una barra adicional de teclas especiales (ESC, TAB, CTRL, ALT, HOME, END, PGUP, PGDN y flechas; tocar un modificador lo activa una vez, mantenerlo pulsado lo bloquea).
- `targetSdk 28` de forma intencionada: los targets más recientes no pueden ejecutar binarios desde el directorio de datos de la aplicación (W^X).
- Un **firewall** integrado (2.0, en vista previa): preguntas por conexión, nombres DNS, inspección HTTP/HTTPS y puertos para tus servidores. Véase [Firewall](#firewall-vista-previa-20).
- Un **escritorio** (GUI) integrado y experimental: Openbox, paneles, una tienda de aplicaciones, un gestor de archivos y sonido, sin necesidad de Termux:X11. Véase [Escritorio](#escritorio-gui-experimental).
- Kyanite multiusuario: usuarios y grupos de Linux, `sudo` y un asistente de primer uso que crea el usuario inicial.
- Compilaciones para móviles ARM de 64 bits (`Kyanite.apk`) y de 32 bits (`kyanite_v7.apk`). Disponible en inglés, español, ruso y chino simplificado.

## Primer inicio, entornos y modos (botón ⚙, siempre disponible)

En el primer inicio de una instalación nueva, el Kyanite incluido se instala como sistema y se inicia en modo **System + Normal**. Esto ocurre una sola vez: si más tarde eliminas ese sistema, no se vuelve a instalar nada. Si ya habías configurado la aplicación, se respeta tu elección.

| | **Normal** | **Efímero** | **VM** |
|---|---|---|---|
| **System** | proot sobre tu Kyanite instalado | proot sobre una copia temporal, eliminada al salir | QEMU, sistema instalado transferido a la RAM del invitado |
| **LiveCD** | proot sobre una extracción persistente | extracción nueva en cada inicio, eliminada al salir | QEMU, imagen incluida transferida a la RAM del invitado |

**Usuarios:** Kyanite tiene usuarios y grupos de Linux (`useradd`, `usermod`, `userdel`, `groupadd`, `groupdel`, `passwd`, `chpasswd`), `sudo` y `visudo`, y un asistente de primer uso (`kyanite-firstrun`) que crea el usuario inicial. PRoot no proporciona aislamiento impuesto por el kernel, por lo que los usuarios y los permisos de archivos ofrecen compatibilidad multiusuario pero **no** son una frontera de seguridad entre procesos del mismo entorno.

**Los modos nunca interfieren con el almacenamiento de los demás.**

- Cada **System** reside en `files/systems/<id>/` y solo se modifica mediante System + Normal cuando está seleccionado. Los sistemas se crean, importan o descargan explícitamente desde Ajustes > Systems; salvo el del primer inicio, no se instala nada automáticamente.
- La persistencia de **LiveCD** (`files/systems/livecd/`) solo se modifica mediante LiveCD + Normal.
- **Efímero** utiliza `files/eph/*` y lo elimina al salir (y en el siguiente inicio si la aplicación fue terminada).
- **VM** no escribe nada en disco. System + Efímero/VM solo lee el System instalado y se niega a ejecutarse si no está instalado (nunca lo instala).
- El único acceso cruzado explícito: una sesión LiveCD en modo proot puede montar el System instalado en `/mnt/system` (lectura y escritura, opcional en ajustes), como un LiveCD que monta el disco duro para repararlo o hacer una copia de seguridad. No está disponible en modo VM.

**Efímero utiliza disco, no RAM**: el almacenamiento flash (F2FS y nivelación de desgaste) puede conservar restos de datos.

**VM es el único modo sin rastros en disco**: `qemu-system-aarch64` en modo TCG (sin KVM para las aplicaciones) arranca un pequeño initramfs que recibe el rootfs a través de un puerto virtio-console y lo carga en un tmpfs. Es mucho más lento que proot; puedes elegir la RAM y el número de núcleos en los ajustes.

El modo VM es opcional durante la compilación (`with-vm` en el workflow). Si no está disponible, la pantalla de ajustes explica qué falta y muestra un bloque de diagnóstico.

## Firewall (vista previa 2.0)

El firewall funciona en sesiones **System** y **LiveCD** bajo proot, no en modo VM. Está desactivado por defecto. Los ajustes están en Ajustes > Firewall y la mayoría se aplican al iniciar la siguiente sesión.

### Conexiones y reglas

- **Preguntar antes de cada conexión de red:** los programas esperan mientras respondes. Puedes permitir o denegar una vez, o guardar una regla. Si ninguna regla coincide, la aplicación pregunta, permite o deniega, según elijas.
- **Reglas por entorno**, por programa, dirección IP o rango, dominio y puerto, organizadas en grupos. Gana la primera regla que coincide. Se pueden importar y exportar como JSON.
- **Nombres (DNS local):** muestra el dominio junto a cada dirección y permite que las reglas usen dominios. No se ven las consultas hechas por HTTPS (DoH) ni por otro puerto.
- **Registro de conexiones:** opcional, cifrado por defecto.
- Las conexiones locales (`127.0.0.1`, `::1`) se permiten sin preguntar por defecto.

Para mostrar la pregunta sobre otras aplicaciones, permite **Mostrar sobre otras aplicaciones**.

### Inspección HTTP y HTTPS

Opcional. Un proxy dentro de la aplicación lee HTTPS con una autoridad de certificación que crea Kyanite. Se añade al paquete de certificados de la sesión, lo que cubre herramientas como `curl`, `wget`, `git`, `apt`, `pip` y Node. No cubre los programas con su propia lista de certificados (Go, Java, Firefox) ni los que fijan certificados: sus conexiones se rechazan.

Las reglas de contenido usan expresiones regulares sobre la URL, la ruta, las cabeceras o el cuerpo, y pueden anotar, bloquear, reemplazar o establecer una cabecera. También puedes retener mensajes y editarlos en directo. Solo se entiende HTTP/1.x.

**Los cuerpos guardados en el registro pueden contener contraseñas y datos personales.** Esa opción está desactivada por defecto.

### Puertos para tus servidores

Kyanite puede escuchar en un puerto público y reenviar a un servidor que se ejecuta dentro de un entorno, aplicando reglas de contenido, listas de acceso y TLS opcional. Véase [Tráfico entrante y edición en directo](docs/INCOMING.md).

### Comando `kyanite-firewall`

Cuando está activado, el comando está disponible dentro del entorno para leer el registro y gestionar reglas desde scripts. Es de solo lectura salvo que permitas cambios, y cada cambio pide confirmación por defecto. **Cualquier programa del entorno puede usarlo**, así que mantén la confirmación activada. Ejecuta `kyanite-firewall help`.

## Escritorio (GUI, experimental)

Un escritorio gráfico integrado en la aplicación: **sin Termux y sin un Termux:X11 aparte**. Actívalo en **Ajustes > Escritorio**. Se ejecuta junto a tu sesión de terminal (System o LiveCD bajo proot, no en modo VM). La primera vez que se activa la GUI, se descomprimen sus archivos y se instalan Openbox, curl y urxvt en el sistema (puede tardar unos minutos). Cómo funciona y el mapa del código: [Kyanite Desktop en la aplicación](docs/DESKTOP.md). El escritorio en sí es el proyecto [KyaniteDesktop](https://github.com/StringManolo/KyaniteDesktop).

![Los nueve temas del escritorio](assets/desktop-themes.jpg)

<p align="center">
  <img src="assets/desktop-phone.jpg" width="80%" alt="En un móvil en vertical, con KyaniteKeyboard">
</p>

- **Tres formas de mostrarlo:** *Normal* (usa la ventana actual de Kyanite hasta que se desactiva la GUI), *Ventana* (su propia ventana flotante) o *Pantalla completa* (su propia ventana a pantalla completa).
- **Temas y paneles:** nueve temas (`dojo`, `kyanite`, `panel`, `samurai`, `washi`, `sargadelos`, `cies`, `bandeira` y `meigas`). Cada uno tiene su propia distribución de paneles (menús, lanzadores, lista de ventanas, escritorios virtuales y reloj), aspecto de la tienda y fondo, y se adapta a pantallas en vertical. Escalado del 100 % al 250 % y un terminal opcional al iniciar.
- **Fondos de pantalla:** cambio automático (cada 1 a 60 minutos) en modo desenfocado, rellenar o ajustar.
- **Kyanite Store:** instala aplicaciones con un clic, sin terminal visible. Tiene buscador, botón de desinstalar y una cola de instalación (una operación de paquetes a la vez). Aplicaciones: SciTE, Visual Studio Code, Firefox ESR, Chromium, Google Chrome, Thunderbird, Geany, LibreOffice, GIMP, Burp Suite Community, Spotify y GitKraken.
- **Iconos y lanzadores:** iconos de los lanzadores, carpetas y archivos de tu carpeta de escritorio, «Add to desktop» para cualquier aplicación y lanzadores anclados al panel.
- **Gestor de archivos:** integrado, con cortar, copiar, pegar, renombrar, nueva carpeta y archivo, papelera con restauración, archivos ocultos y atajos de teclado.
- **Clic derecho en la pantalla táctil:** pulsa con dos dedos a la vez sobre el elemento.
- **Teclado en pantalla completa:** en modo Pantalla completa, pulsa Atrás para abrir el teclado en pantalla.
- **Cambiar el modo de ventana:** para salir de la pantalla completa o cambiar a otro modo, usa la notificación de la aplicación para abrir los ajustes y ve a Ajustes > Escritorio > Cómo se abre.
- **Entrada táctil:** panel táctil, pantalla táctil (un toque hace clic donde tocas) o toque directo para programas X.
- **Sonido:** PulseAudio se ejecuta junto al escritorio, de modo que programas como Chromium, Firefox y Spotify pueden reproducir sonido. Se activa o desactiva en Ajustes > Escritorio > Sonido.
- **Terminal:** urxvt, con color y opacidad configurables. La transparencia real es opcional y gasta más batería.
- **Portapapeles:** copiar, pegar, copiar todo y seleccionar texto con gestos de varios dedos, atajos de teclado físico o una notificación opcional. Por defecto, un toque con cuatro dedos abre el menú.
- **KyaniteKeyboard:** un teclado aparte y opcional que no pide permisos. Se instala desde **Ajustes > Teclado**; su tema puede seguir al del escritorio.
- **Herramientas:** reiniciar el escritorio. Para ver los diagnósticos, pulsa ocho veces la pestaña de entorno en Ajustes. Edita `~/.config/kyanite/desktop.conf` dentro de Kyanite para más opciones.

Limitaciones: el escritorio es experimental. No hay aceleración por GPU (las aplicaciones usan renderizado por software, por lo que los gráficos pesados y WebGL pueden ir lentos). La opción GUI puede desmarcarse al cerrar completamente y volver a abrir la aplicación; por ahora es intencionado, para poder seguir usando la aplicación si la GUI falla. Vuelve a activarla en Ajustes > Escritorio.

## Ventana y apariencia

- **Pantalla completa** o **ventana flotante** (requiere el permiso «Mostrar sobre otras aplicaciones»). La ventana flotante se puede arrastrar a cualquier lugar (incluso parcialmente fuera de la pantalla), redimensionar libremente (esquina ◢), rotar (↻: 90°, mantener pulsado para 15°), fijar (PIN bloquea posición, tamaño y rotación, y se recuerda), hacer transparente (control deslizante ◐) y minimizar (—). Al minimizarla, la ventana desaparece y la notificación ofrece las opciones *Restaurar*, *Ajustes* y *Salir*. Toca el terminal para mostrar el teclado; toca fuera para liberarlo. Las rotaciones que no son múltiplos de 90° dejan esquinas transparentes que siguen capturando toques (limitación de Android).
- **Apariencia** (se aplica al instante, sin reiniciar): esquema de colores (Dark, Solarized, Dracula, Nord, Gruvbox, Matrix, Light), tamaño de fuente y negrita. El gesto de pellizcar para ampliar también cambia el tamaño de fuente.

## Ajustes (pestañas)

- **Firewall**: véase [Firewall](#firewall-vista-previa-20).
- **Escritorio**: véase [Escritorio](#escritorio-gui-experimental).
- **Entorno**: System / LiveCD, modo (VM es **experimental**), RAM y núcleos de VM, modo de ventana, bloqueo de activación (desactivado por defecto), acceso opcional al almacenamiento compartido (`/sdcard`, `~/storage/shared`; requiere el permiso de Android, similar a `termux-setup-storage`, pero se solicita bajo demanda).
- **Systems**: varios sistemas simultáneamente; crear desde el Kyanite incluido, importar (tar, tar.gz, tar.xz, `.kya`), descargar (última release de Kyanite, catálogo de Alpine, Ubuntu Base y Arch Linux ARM con verificación de checksum cuando el proyecto original lo proporciona, o cualquier URL con SHA-256 opcional), renombrar, duplicar, eliminar (opcionalmente con sobrescritura aleatoria), exportar (tar.gz / tar.xz / `.kya`), crear snapshots y restaurarlos.
- **Apariencia**: idioma (inglés, español, ruso, chino simplificado), 28 esquemas de colores (incluidos algunos inspirados en Vim), paleta completamente personalizable, tamaño de fuente y negrita.
- **Seguridad**:
  - Bloqueo mediante PIN (+ tiempo de bloqueo automático, + PIN de coacción, + bloqueo tras PIN incorrectos).
  - Compresión y cifrado AES-256-GCM **en reposo**: un sistema que no está en uso se almacena como archivo comprimido y solo se descomprime mientras hay una sesión activa. La clave se genera mediante la aplicación (Android Keystore) o se deriva de una frase de contraseña. Se puede volver a proteger con otra clave, rotar (volviendo a cifrarlo todo) o eliminar en cualquier momento.
  - Privacidad: bloquear capturas de pantalla / ocultar en Recientes, ocultar el contenido de las notificaciones, bloquear el portapapeles, borrarlo al salir y finalizar la sesión cuando se apaga la pantalla.
  - **Borrado programado**: después de N horas sin abrir la aplicación, en una fecha determinada, tras N PIN incorrectos, al introducir el PIN de coacción o cuando se activa la depuración USB. Primero destruye la clave (borrado criptográfico), sobrescribe los archivos con datos CSPRNG, los elimina y puede llenar el espacio libre con archivos aleatorios (antiforense). Las condiciones se comprueban aproximadamente cada 30 minutos.
- **Red**: interruptor general. Desactivado = una VPN local sin salida bloquea todo el tráfico de la aplicación (y de todos sus procesos internos), la VM no recibe interfaz de red y la aplicación no descarga archivos ni abre el navegador.
- **Actualizaciones**: ninguna / manual (abre la página de releases) / automática (por defecto, cada 8 horas: comprobar, descargar y ofrecer la instalación).

### Notas sobre VM

El invitado arranca un kernel Alpine `linux-virt` arm64 bajo QEMU TCG (emulación por software, sin KVM), ya que Kyanite todavía no tiene un kernel propio. En un teléfono, espera aproximadamente entre 10 y 40 segundos hasta llegar al prompt, incluso con un rootfs pequeño como Kyanite; la transferencia del rootfs solo tarda unos segundos.

Si la consola se queda durante minutos en un mensaje `[kya]`, algo ha fallado. El shell de rescate o el último mensaje indican qué paso ha causado el problema.

Escribir `exit` en el shell del invitado (PID 1) apaga la VM y finaliza la sesión.

## Robustez

La aplicación nunca se cierra por sí sola. Si una sesión termina (escribes `exit`, una VM se apaga o falla un inicio), la aplicación permanece abierta mostrando los botones Reiniciar / Ajustes. Después de una sesión fallida o demasiado corta, no vuelve a iniciarse automáticamente (sin bucles de fallos).

Los sistemas se vuelven a empaquetar (comprimidos / cifrados) antes de detener el servicio, y el árbol de archivos sin procesar se invalida antes de eliminarlo. Así, una salida interrumpida nunca puede dejar un sistema parcialmente eliminado que siga considerándose válido. Si queda un árbol residual, se vuelve a empaquetar en el siguiente inicio.

## Limitaciones importantes

- proot no es una frontera de seguridad (utiliza el modo VM si necesitas aislamiento).
- La sobrescritura en almacenamiento flash es un intento de mejor esfuerzo; el borrado criptográfico es la garantía sólida.
- Android nunca permite instalaciones silenciosas: cualquier actualización requiere tu confirmación y debe estar firmada con la misma clave.

## Build

Haz push a GitHub. `.github/actions/prepare-assets`:

1. Descarga proot y el cliente `kyanite-firewall` desde las releases de [proot-firewall](https://github.com/StringManolo/proot-firewall) (comprobando su `SHA256SUMS`); para aarch64 con VM activada, descarga QEMU desde el repositorio apt de Termux.
2. Construye el kernel y el initramfs de VM (`bash/build_vm_assets.py`) a partir de `linux-virt` de Alpine y `busybox-static` (`VM_KERNEL=debian` cambia al kernel de Debian; `ALPINE_BRANCH` fija una rama de Alpine).
3. Obtiene el rootfs de Kyanite (`bash/fetch-rootfs.sh`): descarga la release, comprueba su SHA-256, verifica la firma Ed25519 con la clave fijada en `bash/kyanite-release.pub` y vuelve a comprimirlo con `xz -6` para que la aplicación pueda descomprimirlo utilizando un heap pequeño. Utiliza la entrada `kyanite-tag` de la acción (o `KYANITE_TAG`) para fijar una release, por ejemplo `v0.1.1`; por defecto se utiliza la última. Una release sin firma válida hace fallar la compilación (`KYANITE_ALLOW_UNSIGNED=1` permite omitir esta comprobación).
4. Salvo que `with-gui` sea `false`, incluye el escritorio (`bash/fetch-gui.sh`): el servidor X (precompilado, en `third_party/termux-x11`, comprobado con su `SHA256SUMS`), la biblioteca nativa `libkyanite-desktop.so` y el paquete de la GUI desde una release de [KyaniteDesktop](https://github.com/StringManolo/KyaniteDesktop) (la entrada `desktop-tag` fija una; por defecto la última) y, para el sonido, PulseAudio de Termux empaquetado por `bash/pack_audio_engine.sh`.

Después, Gradle construye el APK. Los hashes y las URL se suben como artefacto `provenance`.

Se construyen dos APK: `Kyanite.apk` (arm64-v8a) y `kyanite_v7.apk` (armeabi-v7a, sin modo VM); ambos incluyen el escritorio. La entrada `proot-tag` fija una release de proot-firewall.

Android 12 y versiones posteriores pueden terminar procesos secundarios («phantom process killer»); desactívalo si las sesiones se interrumpen en segundo plano.
