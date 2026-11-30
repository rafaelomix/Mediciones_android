# Mediciones – app Android

App Android que abre la web de mediciones (https://mediciones.navartek.com) y
se conecta al **Leica DISTO por Bluetooth nativo**. Toda la pantalla es la web
de siempre: si cambias la web, la app se actualiza sola.

Además de la web, la app añade:
- Bluetooth nativo con el DISTO: lee todos sus canales (distancia y, si el
  aparato los envía, inclinación y ángulo horizontal para los planos 3D).
- Mantiene la pantalla encendida mientras el DISTO está conectado.
- Cámara y galería para las fotos.
- Los DXF, ZIP, CSV y fotos se guardan en **Descargas/Mediciones** y se pueden
  compartir (WhatsApp, correo, Drive...).
- Imprimir / guardar en PDF el informe.
- Menú ⋮ > "Dirección del servidor" por si cambias la dirección de la web.

## Compilarla en GitHub (sin instalar nada en el ordenador)

1. En github.com crea un repositorio nuevo, **privado**, por ejemplo `mediciones-android`.
2. Pulsa "uploading an existing file" y arrastra **todo el contenido** de esta
   carpeta (incluida la carpeta `.github`). Pulsa "Commit changes".
   - Si al arrastrar no se sube `.github`: en el repositorio pulsa
     Add file > Create new file, escribe como nombre
     `.github/workflows/compilar.yml` y pega dentro el contenido de ese archivo.
3. Ve a la pestaña **Actions**: verás "Compilar APK" en marcha (tarda unos 5 min).
4. Cuando acabe en verde, ve a **Releases** (columna derecha de la página del
   repositorio) y descarga `Mediciones-N.apk` desde el móvil.
5. Ábrelo en el móvil. Android pedirá permitir "instalar apps desconocidas"
   para el navegador o el gestor de archivos: acéptalo e instala.

Cada vez que subas un cambio, GitHub compila una versión nueva con número
mayor y se instala encima de la anterior sin perder nada (todas van firmadas
con la misma clave `app/firma.jks`; no la borres ni la cambies).

## Usarla con el DISTO

1. Enciende el DISTO y su Bluetooth (en el S910: modo **App**, no Teclado).
2. En la app pulsa el botón **DISTO** de arriba > Conectar por Bluetooth.
   La primera vez pedirá permiso de "Dispositivos cercanos": acéptalo.
3. Elige tu DISTO en la lista. El botón se pone verde: cada medida llega sola.

### Comprobar si llegan los ángulos (planos 3D)
Con el DISTO conectado, haz una medida P2P y entra en el botón DISTO >
"Ángulos para planos 3D". Verás lo que llega por cada canal (0101 es la
distancia). Si ves valores que cambian con la inclinación y el giro, indica
qué canal es V y cuál Hz y pulsa Guardar. Mándame una captura si tienes dudas.

## Si falla la compilación
Entra en Actions > la ejecución en rojo > "Compilar", copia las últimas líneas
del error y pásamelas.
