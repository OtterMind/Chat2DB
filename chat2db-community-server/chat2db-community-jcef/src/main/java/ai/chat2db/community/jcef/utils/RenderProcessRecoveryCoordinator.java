package ai.chat2db.community.jcef.utils;

import lombok.extern.slf4j.Slf4j;
import org.cef.browser.CefBrowser;
import org.cef.handler.CefRequestHandlerAdapter;

import javax.swing.SwingUtilities;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

@Slf4j
public final class RenderProcessRecoveryCoordinator extends CefRequestHandlerAdapter {
    private static final long RECOVERY_INTERVAL = TimeUnit.SECONDS.toNanos(30);
    private final LongSupplier clock;
    private boolean attempted;
    private boolean pending;
    private long lastAttempt;

    public RenderProcessRecoveryCoordinator() {
        this(System::nanoTime);
    }

    RenderProcessRecoveryCoordinator(LongSupplier clock) {
        this.clock = clock;
    }

    @Override
    public synchronized void onRenderProcessTerminated(CefBrowser browser, TerminationStatus status) {
        ApplicationExitCoordinator.markFrontendUnavailable();
        if (pending || (attempted && clock.getAsLong() - lastAttempt < RECOVERY_INTERVAL)) {
            log.warn("Renderer terminated ({}), suppressing repeated reload", status);
            return;
        }
        log.warn("Renderer terminated ({}), reloading browser", status);
        pending = true;
        SwingUtilities.invokeLater(() -> {
            try {
                browser.reload();
            } catch (RuntimeException exception) {
                log.error("Failed to reload browser after renderer termination", exception);
            } finally {
                synchronized (this) {
                    lastAttempt = clock.getAsLong();
                    attempted = true;
                    pending = false;
                }
            }
        });
    }
}
