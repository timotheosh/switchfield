# Desktop startup measurements

The Java entry point displays the supplied artwork before loading Clojure or Switchfield's CLI. Clojure adopts that same window, keeps the existing project-selection and save behavior, and dismisses the artwork when the project UI or picker is ready. CLI arguments, including `--ui`, take the headless path.

Measured on the development Linux machine with Java 21, cached dependencies, and the existing JavaFX 21.0.13.1 dependency, on 22 December 2026:

| Entry path | Image visible | Project UI ready |
| --- | ---: | ---: |
| Packaged JAR, median of three launches | 1.02 s | 6.92 s |
| Source entry through Clojure CLI, median of three launches | 1.84 s | 20.58 s |
| Source entry with no compiled launcher classes, one launch | 4.04 s | 23.68 s |

These are elapsed wall times from starting the command. Native test drivers close the UI once it is ready. Measurements use disposable Git projects and preferences. The source probe invokes the actual `selfdidactic.switchfield/-main` through Clojure CLI; a separate initial classpath warmup was excluded from the medians. These are local observations, not startup-time guarantees.

The image appears much earlier; the expensive application loading still happens. A sequential namespace-load probe found:

| Load | Source | Existing packaged JAR |
| --- | ---: | ---: |
| Clojure runtime before the probe | 0.88 s | 0.73 s |
| Runner and transitive dependencies | 15.58 s | 2.88 s |
| All measured namespace loads, including desktop | 17.29 s | 3.73 s |

A separate source probe isolated **14.64 s in `datalevin.core`**, followed by 0.02 s in Switchfield's state namespace and 0.27 s in the runner after those dependencies were already loaded. This accounts for most of the original wait before artwork appeared. Requiring these namespaces includes source compilation, class loading, and library initialization; this probe does not separate those costs. The build continues to compile CLI/runner namespaces ahead of time for the JAR. Runner and database behavior have not been changed.

## Reproduce

For the packaged entry point:

```sh
SWITCHFIELD_STARTUP_TIMING=1 java -jar target/net.clojars.selfdidactic/switchfield-0.1.0-SNAPSHOT.jar
```

For the normal source entry point:

```sh
SWITCHFIELD_STARTUP_TIMING=1 clojure -M:run
```

Events include `launcher`, `fx-ready`, `splash-visible`, `clojure-start`, `clojure-ready`, `cli-ready`, `desktop-ready`, `project-selection-ready`, `ui-ready` or `picker-ready`, and `splash-dismissed`. They report JVM uptime in milliseconds. Source mode also emits `source-entry` and `java-classes-ready`; the Clojure CLI itself starts the JVM before the lightweight source entry point runs. First-run dependency resolution and Java compilation can add time before the image. No artificial minimum splash duration is added: the Java launcher waits for the first rendered JavaFX pulse before starting Clojure.

To inspect namespace-load costs without opening a window:

```sh
clojure -J--add-opens=java.base/java.nio=ALL-UNNAMED \
  -J--add-opens=java.base/sun.nio.ch=ALL-UNNAMED -M dev/startup_profile.clj
```

For the same probe against a built JAR, use its classpath rather than the source paths:

```sh
java --add-opens=java.base/java.nio=ALL-UNNAMED \
  --add-opens=java.base/sun.nio.ch=ALL-UNNAMED \
  -cp target/net.clojars.selfdidactic/switchfield-0.1.0-SNAPSHOT.jar \
  clojure.main dev/startup_profile.clj
```
