package selfdidactic;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** Keep this class free of Clojure and JavaFX dependencies: CLI mode stays headless. */
public final class Launcher {
    private Launcher() {}

    public static void mark(String event) {
        if ("1".equals(System.getenv("SWITCHFIELD_STARTUP_TIMING"))) {
            System.err.printf("[startup] %s %dms%n", event,
                    ManagementFactory.getRuntimeMXBean().getUptime());
        }
    }

    private static boolean gitAvailable() throws InterruptedException {
        try {
            Process process = new ProcessBuilder("git", "--version")
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly().waitFor();
                System.err.println("Error: Git startup check timed out. Switchfield was not started.");
                return false;
            }
            if (process.exitValue() != 0) {
                System.err.println("Error: Git could not be started. Switchfield was not started.");
                return false;
            }
            return true;
        } catch (IOException error) {
            System.err.println("Error: Git could not be found or started on PATH. Install Git and make sure git is on PATH before starting Switchfield.");
            return false;
        }
    }

    static int runClojure(String[] args, Object splash, BooleanSupplier cancelled) throws Throwable {
        mark("clojure-start");
        ClassLoader loader = Launcher.class.getClassLoader();
        Class<?> api = Class.forName("clojure.java.api.Clojure", true, loader);
        Class<?> fn = Class.forName("clojure.lang.IFn", true, loader);
        Method var = api.getMethod("var", Object.class, Object.class);
        Object require = var.invoke(null, "clojure.core", "require");
        Object symbol = api.getMethod("read", String.class).invoke(null, "selfdidactic.cli");
        mark("clojure-ready");
        fn.getMethod("invoke", Object.class).invoke(require, symbol);
        mark("cli-ready");
        if (cancelled.getAsBoolean()) return 0;
        Object run = var.invoke(null, "selfdidactic.cli", "run-cli!");
        return ((Number) fn.getMethod("invoke", Object.class, Object.class)
                .invoke(run, Arrays.asList(args), splash)).intValue();
    }

    static Throwable cause(Throwable error) {
        while (error instanceof InvocationTargetException && error.getCause() != null) {
            error = error.getCause();
        }
        return error;
    }

    /** The portable JAR has no desktop launcher class, so no arguments mean --headless there. */
    static boolean desktopAvailable() {
        try {
            Class.forName("selfdidactic.DesktopStartup", false, Launcher.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException | LinkageError absent) {
            return false;
        }
    }
    static String[] effectiveArgs(String[] args, boolean desktopAvailable) {
        return args.length == 0 && !desktopAvailable ? new String[] {"--headless"} : args;
    }
    public static void main(String[] args) {
        mark("launcher");
        boolean desktop = args.length == 0 && desktopAvailable();
        args = effectiveArgs(args, desktop);
        int code;
        try {
            if (!gitAvailable()) {
                System.exit(1);
                return;
            }
            mark("git-ready");
            if (desktop) {
                // Resolve only for desktop mode, so --headless and CLI commands do not load JavaFX.
                code = ((Number) Class.forName("selfdidactic.DesktopStartup")
                        .getMethod("run").invoke(null)).intValue();
            } else {
                code = runClojure(args, null, () -> false);
            }
        } catch (Throwable error) {
            Throwable cause = cause(error);
            if (desktop) {
                System.err.println("Error: Unable to open the desktop UI: " + (cause.getMessage() == null ? cause : cause.getMessage())
                        + ". Use --headless to start the headless web server.");
            } else {
                cause.printStackTrace(System.err);
            }
            code = 1;
        }
        if (code != 0) System.exit(code);
    }
}
