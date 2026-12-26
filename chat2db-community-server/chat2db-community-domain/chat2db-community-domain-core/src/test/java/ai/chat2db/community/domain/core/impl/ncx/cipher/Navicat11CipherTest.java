package ai.chat2db.community.domain.core.impl.ncx.cipher;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

class Navicat11CipherTest {

    @Test
    void encryptAndDecryptRoundTrip() {
        Navicat11Cipher cipher = new Navicat11Cipher();
        String plaintext = "s3cr3t-p@ssw0rd";
        String encrypted = cipher.encryptString(plaintext);
        assertNotNull(encrypted);
        assertEquals(plaintext, cipher.decryptString(encrypted));
    }

    @Test
    void concurrentEncryptAndDecryptDoNotInterfere() throws Exception {
        Navicat11Cipher cipher = new Navicat11Cipher();
        int threads = 8;
        int iterations = 40;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Callable<Void>> tasks = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                final int id = t;
                tasks.add(() -> {
                    for (int i = 0; i < iterations; i++) {
                        String plaintext = "user-" + id + "-pass-" + i + "-1234567890";
                        String encrypted = cipher.encryptString(plaintext);
                        assertEquals(plaintext, cipher.decryptString(encrypted));
                    }
                    return null;
                });
            }
            List<Future<Void>> futures = pool.invokeAll(tasks);
            for (Future<Void> future : futures) {
                future.get();
            }
        } finally {
            pool.shutdownNow();
        }
    }
}
