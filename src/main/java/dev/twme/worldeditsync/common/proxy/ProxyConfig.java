package dev.twme.worldeditsync.common.proxy;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.error.YAMLException;

import dev.twme.worldeditsync.common.config.TransferConfig;

/** Proxy-side settings. Unknown keys are ignored, so older full-size configs keep working. */
public final class ProxyConfig {

    private static final String DEFAULT_CONFIG = "/proxy-config.yml";

    private final String token;
    private final TransferConfig transfer;

    public ProxyConfig(String token, TransferConfig transfer) {
        this.token = token;
        this.transfer = transfer;
    }

    /** Loads {@code config.yml}, creating it from the bundled default when it does not exist. */
    public static ProxyConfig load(Path dataDirectory) throws IOException {
        Path file = dataDirectory.resolve("config.yml");
        if (Files.notExists(file)) {
            Files.createDirectories(dataDirectory);
            try (InputStream defaults = ProxyConfig.class.getResourceAsStream(DEFAULT_CONFIG)) {
                if (defaults == null) {
                    throw new IOException("Bundled default configuration is missing");
                }
                Files.copy(defaults, file);
            }
        }
        try (InputStream input = Files.newInputStream(file)) {
            return parse(new Yaml().load(input));
        } catch (YAMLException e) {
            throw new IOException("Invalid YAML in " + file + ": " + e.getMessage(), e);
        }
    }

    private static ProxyConfig parse(Object document) {
        Map<?, ?> root = section(document);
        Object token = root.get("token");
        Map<?, ?> values = section(root.get("transfer"));

        TransferConfig transfer = new TransferConfig();
        transfer.setChunkSize((int) number(values, "chunk-size", transfer.getChunkSize()));
        transfer.setMaxClipboardSize(
                (int) number(values, "max-clipboard-size", transfer.getMaxClipboardSize()));
        transfer.setSessionTimeoutMs(
                number(values, "session-timeout-ms", transfer.getSessionTimeoutMs()));
        transfer.setChunkSendDelayMs(
                number(values, "chunk-send-delay-ms", transfer.getChunkSendDelayMs()));
        transfer.setClipboardTtlMinutes(
                number(values, "clipboard-ttl-minutes", transfer.getClipboardTtlMinutes()));
        transfer.setMemoryLimitBytes(
                number(values, "memory-limit-bytes", transfer.getMemoryLimitBytes()));
        return new ProxyConfig(token == null ? "" : token.toString(), transfer);
    }

    private static Map<?, ?> section(Object value) {
        return value instanceof Map<?, ?> map ? map : Map.of();
    }

    private static long number(Map<?, ?> values, String key, long defaultValue) {
        return values.get(key) instanceof Number number ? number.longValue() : defaultValue;
    }

    public String getToken() {
        return token;
    }

    public TransferConfig getTransfer() {
        return transfer;
    }
}
