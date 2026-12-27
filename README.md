# LogitFiles

Explorador de archivos Android oscuro, ligero y muy rápido, con núcleo en
Rust para comprimir, listar y extraer ZIP en streaming (sin cargar archivos
enteros en RAM; abrir un ZIP lee solo su índice y sus cabeceras).

**Descarga:** el APK de la última versión está en
[Releases](../../releases), abajo del todo, listo para instalar.
Android 10 o superior, solo arm64. Pesa menos de 1 MB.

## Qué hace

- Pestañas Interno / Descargas / Documentos / Imágenes y tarjeta micro SD
  si está puesta, buscador, ordenar, ocultos, selección múltiple.
- Copiar, mover, borrar, renombrar, crear carpeta/archivo, compartir,
  propiedades y abrir con otras apps. Se ofrece al abrir cualquier archivo,
  así que puede ser el explorador predeterminado.
- ZIP rápido con niveles Rápido / Normal / Máximo y progreso cancelable.
  Tocar un `.zip` lo abre como una carpeta sin extraer nada. Protección
  zip-slip al extraer y nunca sobrescribe en silencio.
- Icono real de cada APK, miniaturas de imágenes, vídeos y audios con
  caché en segundo plano: la lista nunca espera.
- Documentos recibidos de otras apps se guardan con su nombre original.
- Modo root de solo lectura para navegar desde `/` y copiar/comprimir fuera.
- Android/data y Android/obb por vía directa, Shizuku/Sui oficial
  (con operaciones de escritura dentro de la carpeta concedida) o concesión
  de carpeta del sistema (SAF).

Solo ZIP: no abre 7z ni RAR. Borrar es definitivo, no hay papelera.
Necesita el permiso de acceso a todos los archivos la primera vez.

## Compilar

Requiere JDK, Android SDK/NDK y Rust con el target
`aarch64-linux-android`. Ajusta las rutas de `build-apk.sh` y de
`rust/.cargo/config.toml` a tu entorno y exporta la contraseña de tu
propia clave de firma:

```bash
export LOGITFILES_STOREPASS="tu-contraseña"
bash build-apk.sh
```

La clave de firma no se publica: cada quien firma con la suya.
Tests del núcleo: `cd rust && cargo test`. Los de copiar, mover y borrar se
ejecutan en el PC, sin Android: instrucciones en `FileOpsTest.java`.

## Atribuciones

Shizuku-API (Apache-2.0): https://github.com/RikkaApps/Shizuku-API
