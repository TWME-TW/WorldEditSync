package dev.twme.worldeditsync.common.proxy;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import dev.twme.worldeditsync.common.Constants;
import dev.twme.worldeditsync.common.config.TransferConfig;

public class ProxyConfigTest {

    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void createsDefaultFileThatMatchesTheBuiltInDefaults() throws Exception {
        Path directory = folder.getRoot().toPath().resolve("worldeditsync");

        ProxyConfig config = ProxyConfig.load(directory);

        assertTrue(Files.exists(directory.resolve("config.yml")));
        assertEquals("", config.getToken());
        TransferConfig defaults = new TransferConfig();
        TransferConfig loaded = config.getTransfer();
        assertEquals(defaults.getChunkSize(), loaded.getChunkSize());
        assertEquals(defaults.getMaxClipboardSize(), loaded.getMaxClipboardSize());
        assertEquals(defaults.getSessionTimeoutMs(), loaded.getSessionTimeoutMs());
        assertEquals(defaults.getChunkSendDelayMs(), loaded.getChunkSendDelayMs());
        assertEquals(defaults.getClipboardTtlMinutes(), loaded.getClipboardTtlMinutes());
        assertEquals(defaults.getMemoryLimitBytes(), loaded.getMemoryLimitBytes());
    }

    @Test
    public void readsConfigsFromEarlierVersionsAndClampsValues() throws Exception {
        write("""
                sync-mode: "proxy"
                token: 12345
                s3:
                  endpoint: "http://localhost:9000"
                transfer:
                  chunk-size: 999999
                  clipboard-ttl-minutes: 5
                  session-timeout-ms: "not a number"
                """);

        ProxyConfig config = ProxyConfig.load(folder.getRoot().toPath());

        assertEquals("12345", config.getToken());
        assertEquals(Constants.MAX_CHUNK_SIZE, config.getTransfer().getChunkSize());
        assertEquals(5L, config.getTransfer().getClipboardTtlMinutes());
        assertEquals(Constants.DEFAULT_SESSION_TIMEOUT_MS,
                config.getTransfer().getSessionTimeoutMs());
    }

    @Test
    public void emptyFileHasNoTokenAndBrokenYamlIsReported() throws Exception {
        write("");
        assertEquals("", ProxyConfig.load(folder.getRoot().toPath()).getToken());

        write("token: \"unterminated");
        assertThrows(IOException.class, () -> ProxyConfig.load(folder.getRoot().toPath()));
    }

    private void write(String content) throws IOException {
        Files.writeString(folder.getRoot().toPath().resolve("config.yml"), content);
    }
}
