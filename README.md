# PocketCraft

Videoschnitt mit **PocketScript 3.0**, **FilmCraft-Color-Grading** (3D-LUTs, Color Wheels, Live-Scopes), **hybriden Hintergrund-Ersatz** (On-Device KI, Chroma-Key & **Studio-Matting mit SAM 2.1 + MatAnyone**), **Higgsfield MCP** (OAuth 2.0) und **SSH Remote-Render** (PC, MacBook, Hostinger).
Läuft auf **Android**, **macOS** und **Linux**.

```
all (9:16)                                  # Format setzen (Inline-Kommentare funktionieren!)
0-1,2 fade in                               # Weich aus Schwarz einblenden
0-5,9 zoom 0 -> 1 ease-out                  # animierter Zoom mit Easing von 10% auf 100%
0-4 rotate y 0 -> 360 ease                  # 3D-Drehung um die eigene senkrechte Achse
6,9-8,9 caption: Gitarren-Jam.white.karaoke.hlgold.top
if caption white: crop 20%, zoom 1,3        # gilt exakt, solange der Untertitel läuft
style hook = .gold.big.impact.top.pop       # wiederverwendbarer Stil
0-3 text: HOOK!.@hook                       # Stil per .@name anwenden
bpm 120
for b in beats(4..8): $b-{$b + 0,2} flash   # Lichtblitz im Takt (auch break/continue)
let abstand = 4                             # Variable
for t in 0..12 step $abstand                # Schleife
  $t-{$t + 2} emoji: 🔥.spinaxis.bounce     # Emoji dreht sich & federt
end
def titel(text, farbe): 0-3 text: $text.$farbe.big.top
titel(Mein Urlaub, gold)                    # eigene Funktion (auch return in Blöcken)
last 5 zoom in at top-right                 # smarte Zeitbereiche: last, end-.., cut1-cut2, 0-50%, +3
end-2..end audio fade out                   # Audio & Video sanft ausblenden
```

Für KI-gestützten Videoschnitt gibt es den fertigen System-Prompt in [POCKETSCRIPT_KI_PROMPT.md](POCKETSCRIPT_KI_PROMPT.md) (auch direkt in der App per **🤖 KI** / **🤖 KI-Prompt** kopierbar).

Zum Ausprobieren: Video laden und `demo` tippen – PocketCraft baut daraus einen Clip, der jede Funktion
in einem eigenen Kapitel zeigt.

Die vollständige Anleitung steckt in der App (📄-Knopf oder Befehl `pdf`).

## Aufbau

| Ordner | Inhalt |
|---|---|
| `shared/` | Gemeinsamer Code: Projektmodell, Engine, Color Grading, Compositor, Higgsfield/SSH, PocketScript, Oberfläche (Compose) |
| `app/` | Android-App (Player, Export über Media3, ML Kit Segmentierung, OAuth Deep-Link) |
| `desktop/` | Desktop-App & Headless-CLI für macOS / Linux (Player & Export über FFmpeg, MatAnyone-/rembg-Worker) |
| `scripts/` | Persistenter Studio-Matting-Worker (`pocketcraft_matanyone_worker.py`) & Mac-/Linux-SSH-Setup (`setup_mac_ssh_worker.sh`) |

`shared/` ist kein eigenes Modul – der Ordner wird von `:app` und `:desktop` jeweils mitkompiliert.
Was sich zwischen den Plattformen unterscheidet, steht in `shared/…/platform/PlatformHooks.kt`.

## Bauen

```bash
./gradlew :app:assembleDebug          # Android-APK
./gradlew :desktop:run                # Desktop-App starten
./gradlew :desktop:test               # Tests (PocketScript, Oberfläche)
./gradlew :desktop:packageDmg         # macOS-Paket (auf einem Mac)
./gradlew :desktop:packageDeb         # Linux-Paket (auf Linux)
```

- Pakete enthalten FFmpeg für genau das System, auf dem gebaut wird (z.B. Apple Silicon, Linux x86_64).
- Zum Paketieren braucht es ein vollständiges JDK mit `jpackage`. Falls Gradle mit einem JDK ohne
  `jpackage` läuft: `-Ppocketcraft.packagingJdk=/pfad/zum/jdk` anhängen.
- `gradle.properties` verweist für Gradle selbst auf das JDK von Android Studio (macOS). Auf anderen
  Rechnern überschreiben: `-Dorg.gradle.java.home=/usr/lib/jvm/java-21-openjdk-amd64`.
- Ohne Android SDK wird `:app` automatisch übersprungen, sodass ein Linux-Server die Desktop-Pakete bauen kann.

## Desktop ohne Fenster & SSH-Studio-Worker

```bash
PocketCraft --video urlaub.mp4 --script schnitt.pocket --out fertig.mp4
PocketCraft --video urlaub.mp4 --run "all (1:1); 0-3 set caption: Hallo.gold" --out fertig.mp4
PocketCraft --project job/project.json --out job/output.mp4
PocketCraft --video gitarre.mp4 --bg-image sterne.jpg --bg-mode studio --lut kodak2383 --out fertig.mp4
PocketCraft --export-pdf PocketScript_Anleitung.pdf
```

Für **Studio-Qualität (SAM 2.1 + MatAnyone)** auf dem eigenen MacBook (Apple Silicon MPS) oder Linux-PC/Server:

```bash
./scripts/setup_mac_ssh_worker.sh
```

Richtet `~/.pocketcraft/` (`bin/pocketcraft`, `lib/pocketcraft-desktop.jar`, `matanyone_venv`, `scripts/`, `models/`) ein und bereitet die SSH-Key-Anmeldung vor (auf macOS zusätzlich *Systemeinstellungen → Allgemein → Teilen → Entfernte Anmeldung* aktivieren).
