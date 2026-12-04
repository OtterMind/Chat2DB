package ai.chat2db.community.jcef.utils;

import org.cef.browser.CefBrowser;
import org.cef.handler.CefRequestHandler.TerminationStatus;
import org.junit.jupiter.api.Test;

import javax.swing.SwingUtilities;
import java.lang.reflect.Proxy;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class RenderProcessRecoveryCoordinatorTest {
    @Test
    void reloadsAfterTerminationAndLimitsRepeatedAttempts() throws Exception {
        AtomicLong clock = new AtomicLong();
        AtomicInteger reloads = new AtomicInteger();
        RenderProcessRecoveryCoordinator recovery = new RenderProcessRecoveryCoordinator(clock::get);
        CefBrowser browser = (CefBrowser) Proxy.newProxyInstance(CefBrowser.class.getClassLoader(),
                new Class<?>[]{CefBrowser.class}, (proxy, method, args) -> {
                    if ("reload".equals(method.getName())) {
                        reloads.incrementAndGet();
                    }
                    return null;
                });

        ApplicationExitCoordinator.markFrontendReady();
        recovery.onRenderProcessTerminated(browser, TerminationStatus.TS_PROCESS_CRASHED);
        assertFalse(ApplicationExitCoordinator.isFrontendReady());
        SwingUtilities.invokeAndWait(() -> {});
        recovery.onRenderProcessTerminated(browser, TerminationStatus.TS_PROCESS_WAS_KILLED);
        SwingUtilities.invokeAndWait(() -> {});
        assertEquals(1, reloads.get());

        clock.addAndGet(TimeUnit.SECONDS.toNanos(30));
        recovery.onRenderProcessTerminated(browser, TerminationStatus.TS_ABNORMAL_TERMINATION);
        SwingUtilities.invokeAndWait(() -> {});
        assertEquals(2, reloads.get());
    }
}
