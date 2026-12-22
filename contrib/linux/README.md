# Linux desktop icon

This is a desktop entry template, not an installer or package.

Copy `switchfield.desktop` wherever you keep desktop entries (usually
`~/.local/share/applications/`). Edit its `Exec` line to point to your built
Switchfield JAR and its `Icon` line to the absolute path of
[`resources/icons/switchfield.png`](../../resources/icons/switchfield.png).
You can copy that PNG elsewhere; update the path accordingly. Keep quotes
around the JAR path if it contains spaces. `Icon` paths do not use quotes.
Java and Git must be available on the desktop session's `PATH`.

Launching this entry uses the normal no-argument startup. `--ui` continues
to start the headless web server. Window and taskbar icon presentation is
controlled by the desktop environment; Switchfield supplies PNGs at 16,
32, 48, 64, 128 and 256 pixels to JavaFX. The standalone icon is 512 pixels.

The icon is derived from the circuit symbol in the existing loading graphic;
the loading graphic itself is unchanged. The built-in image generation tool
was used to extract the mark with a transparent background, preserving the
circuit and palette and removing the wordmark. Its final cleanup prompt was:

> Clean up this transparent icon for production use. Preserve exactly its circuit topology and palette. Remove ALL stray blue speckles and rough pixel fringes outside the circuit. Every edge must be smooth crisp vector-like antialiasing. Hollow blue circles remain transparent inside. Charcoal rails, blue paths, cyan junctions. No text. No backdrop, glow or shadows. Maintain genuine alpha transparency. Center the entire wide symbol on square canvas with equal top/bottom padding and 7% left/right padding. Do not add or remove circuit nodes.

The final application icon places that mark on a solid `#FFFFFF` rounded-square
tile using ImageMagick compositing. The white tile is fully opaque; only the
corners outside it are transparent. The mark is inset 32 pixels on the 512-pixel
canvas, and the tile's corner radius is 90 pixels. The bundled sizes are
deterministic resizes of this composited master. No artwork is generated or
modified at application startup.
