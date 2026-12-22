package selfdidactic;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javafx.animation.AnimationTimer;
import javafx.application.Platform;
import javafx.scene.Scene;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.layout.StackPane;
import javafx.stage.Stage;
import javafx.stage.StageStyle;

/** Show the artwork before loading any Clojure code; hand the same Stage to the UI. */
public final class DesktopStartup {
    private static final AtomicBoolean CANCELLED = new AtomicBoolean();
    private DesktopStartup() {}

    private static List<Image> loadIcons() throws Exception {
        List<Image> icons = new ArrayList<>();
        for (int size : new int[] {16, 32, 48, 64, 128, 256}) {
            String path = "/icons/switchfield-" + size + ".png";
            try (InputStream stream = DesktopStartup.class.getResourceAsStream(path)) {
                if (stream == null) throw new IllegalStateException("Missing " + path);
                Image image = new Image(stream);
                if (image.isError()) throw new IllegalStateException("Unable to load " + path, image.getException());
                icons.add(image);
            }
        }
        return icons;
    }

    public static int run() throws Throwable {
        CountDownLatch finished = new CountDownLatch(1);
        AtomicInteger code = new AtomicInteger(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AtomicBoolean workerStarted = new AtomicBoolean();
        try {
            Platform.startup(() -> {
                Platform.setImplicitExit(false);
                Launcher.mark("fx-ready");
                try {
                    Image image;
                    try (InputStream stream = DesktopStartup.class.getResourceAsStream("/switchfield.png")) {
                        if (stream == null) throw new IllegalStateException("Missing switchfield.png");
                        image = new Image(stream);
                        if (image.isError()) throw new IllegalStateException("Unable to load artwork", image.getException());
                    }
                    ImageView view = new ImageView(image);
                    view.setId("startup-image");
                    view.setPreserveRatio(true);
                    view.setFitWidth(480);
                    view.setFitHeight(480);
                    StackPane box = new StackPane(view);
                    box.setId("startup-loading");
                    box.setStyle("-fx-background-color: white;");
                    Stage splash = new Stage(StageStyle.UNDECORATED);
                    splash.getIcons().setAll(loadIcons());
                    splash.setTitle("Starting Switchfield");
                    splash.setScene(new Scene(box, 480, 480));
                    splash.setResizable(false);
                    splash.setAlwaysOnTop(true);
                    splash.setOnHidden(event -> {
                        CANCELLED.set(true);
                        if (!workerStarted.get()) {
                            code.set(0);
                            finished.countDown();
                        }
                    });
                    splash.show();
                    splash.centerOnScreen();
                    Launcher.mark("splash-shown");
                    // Wait for the first rendered pulse, not an artificial minimum duration.
                    new AnimationTimer() {
                        private int pulses;
                        @Override public void handle(long now) {
                            if (CANCELLED.get()) { stop(); return; }
                            if (++pulses < 2) return;
                            stop();
                            Launcher.mark("splash-visible");
                            workerStarted.set(true);
                            Thread worker = new Thread(() -> {
                                try { code.set(Launcher.runClojure(new String[0], splash, CANCELLED::get)); }
                                catch (Throwable error) { failure.set(Launcher.cause(error)); }
                                finally { finished.countDown(); }
                            }, "switchfield-runtime");
                            worker.setDaemon(true);
                            worker.start();
                        }
                    }.start();
                } catch (Throwable error) {
                    failure.set(error);
                    finished.countDown();
                }
            });
            finished.await();
            if (failure.get() != null) throw failure.get();
            return code.get();
        } finally {
            Platform.exit();
        }
    }
}
