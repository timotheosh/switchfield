package selfdidactic;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import javafx.application.Platform;
import javafx.scene.Node;
import javafx.scene.web.WebView;
import javafx.stage.Stage;
import javafx.stage.Window;
import javafx.stage.WindowEvent;

/** Exercise the actual Java entry point, without loading Clojure in the test driver. */
public final class DesktopLauncherProbe {
    private static final AtomicBoolean uiSeen = new AtomicBoolean();
    private static final AtomicBoolean cancelSeen = new AtomicBoolean();
    private static volatile boolean cancelMode;
    private static long splashSeenAt;
    private static final AtomicReference<Stage> splash = new AtomicReference<>();
    private static final AtomicReference<Throwable> failure = new AtomicReference<>();

    public static void startDriver() {
        Thread driver = new Thread(() -> {
            long deadline = System.nanoTime() + 90_000_000_000L;
            while (!uiSeen.get() && !cancelSeen.get() && failure.get() == null && System.nanoTime() < deadline) {
                try {
                    Platform.runLater(() -> {
                        try {
                            int splashes = 0;
                            for (Window window : Window.getWindows().toArray(new Window[0])) {
                                if (window.getScene() == null) continue;
                                Node root = window.getScene().getRoot();
                                int[] sizes = {16, 32, 48, 64, 128, 256};
                                var icons = ((Stage) window).getIcons();
                                if (icons.size() != sizes.length) throw new AssertionError("Missing window icons");
                                for (int i = 0; i < sizes.length; i++) {
                                    if (icons.get(i).isError() || icons.get(i).getWidth() != sizes[i]
                                            || icons.get(i).getHeight() != sizes[i]) {
                                        throw new AssertionError("Invalid window icon");
                                    }
                                }
                                if (root.lookup("#startup-loading") != null) {
                                    splashes++;
                                    if (splash.get() == null) splash.set((Stage) window);
                                    else if (splash.get() != window) throw new AssertionError("Splash was recreated");
                                    if (splashSeenAt == 0) splashSeenAt = System.nanoTime();
                                    if (cancelMode && System.nanoTime() - splashSeenAt > 50_000_000L
                                            && cancelSeen.compareAndSet(false, true)) {
                                        window.fireEvent(new WindowEvent(window, WindowEvent.WINDOW_CLOSE_REQUEST));
                                    }
                                }
                                if (root instanceof WebView && Boolean.TRUE.equals(((WebView) root).getEngine()
                                        .executeScript("!!document.querySelector('nav.tabs') && !!window.switchfieldDesktopHost"))) {
                                    if (splash.get() == null) throw new AssertionError("UI appeared without early splash");
                                    if (splash.get().isShowing()) return; // Native readiness callback is still completing.
                                    if (uiSeen.compareAndSet(false, true)) {
                                        window.fireEvent(new WindowEvent(window, WindowEvent.WINDOW_CLOSE_REQUEST));
                                    }
                                }
                            }
                            if (splashes > 1) throw new AssertionError("Duplicate startup windows");
                        } catch (Throwable error) {
                            failure.set(error);
                            for (Window window : Window.getWindows().toArray(new Window[0])) window.hide();
                        }
                    });
                } catch (IllegalStateException notStarted) {
                    // Launcher has not started JavaFX yet.
                }
                try { Thread.sleep(25); }
                catch (InterruptedException done) { return; }
            }
        }, "launcher-test-driver");
        driver.setDaemon(true);
        driver.start();
    }

    public static void verifyAndExit() {
        if (failure.get() != null) throw new AssertionError("Launcher UI failed", failure.get());
        if (cancelMode) {
            if (!cancelSeen.get() || uiSeen.get()) throw new AssertionError("Cancelled startup opened a project");
            System.out.println("LAUNCHER_CANCEL_OK");
        } else {
            if (!uiSeen.get()) throw new AssertionError("Launcher never reached a ready project UI");
            System.out.println("LAUNCHER_PROBE_OK");
        }
        System.exit(0);
    }

    public static void main(String[] args) {
        cancelMode = args.length > 0 && "cancel".equals(args[0]);
        startDriver();
        Launcher.main(new String[0]);
        verifyAndExit();
    }
}
