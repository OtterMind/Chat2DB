package ai.chat2db.community.start;

import ai.chat2db.community.tools.util.ConfigUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import java.io.File;
import java.io.PrintStream;
import java.lang.reflect.Field;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class ApplicationStartupLoggingTest {

    private final Map<String, String> savedProperties = new HashMap<>();
    private final PrintStream originalOut = System.out;

    @AfterEach
    void restoreProperties() {
        System.setOut(originalOut);
        savedProperties.forEach((key, value) -> {
            if (value == null) {
                System.clearProperty(key);
            } else {
                System.setProperty(key, value);
            }
        });
        savedProperties.clear();
    }

    @Test
    void applicationClassDoesNotInitializeSlf4jLoggerDuringClassLoading() throws Exception {
        Field logField = Application.class.getDeclaredField("log");
        logField.setAccessible(true);
        assertNull(logField.get(null));
    }

    @Test
    void bootstrapLoggingSetsLogPathAndConfigForServerAndDesktopModes() {
        capture("chat2db.runtime.mode");
        capture("chat2db.mode");
        capture("chat2db.persistence.mode");
        capture("chat2db.log.path");
        capture("logging.config");

        System.clearProperty("chat2db.runtime.mode");
        System.clearProperty("chat2db.mode");
        System.clearProperty("chat2db.persistence.mode");
        System.clearProperty("chat2db.log.path");
        System.clearProperty("logging.config");

        Application.bootstrapLogging();
        assertEquals("community", System.getProperty("chat2db.runtime.mode"));
        assertEquals(ConfigUtils.getEnvBasePath() + File.separator + "logs", System.getProperty("chat2db.log.path"));
        assertEquals("classpath:logback-spring.xml", System.getProperty("logging.config"));
        assertNotNull(Application.class.getResource("/logback-spring.xml"));

        System.setProperty("chat2db.mode", "desktop");
        Application.bootstrapLogging();
        assertEquals("classpath:logback-desktop-local.xml", System.getProperty("logging.config"));
        assertNotNull(Application.class.getResource("/logback-desktop-local.xml"));
        assertNotNull(Application.class.getResource("/logback-desktop.xml"));
    }

    private void capture(String key) {
        savedProperties.put(key, System.getProperty(key));
    }
}
