package dev.twme.worldeditsync.paper.update;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.bukkit.plugin.java.JavaPlugin;

import dev.twme.worldeditsync.paper.util.SchedulerUtil;

public class UpdateChecker {

    private static final String SPIGOT_RESOURCE_ID = "121682";
    private static final String API_URL = "https://api.spigotmc.org/legacy/update.php?resource="
            + SPIGOT_RESOURCE_ID;
    private static final int TIMEOUT_MS = 10_000;
    private static final int MAX_RESPONSE_BYTES = 64;
    private static final Pattern VERSION = Pattern.compile("\\d{1,9}(\\.\\d{1,9})*");

    private final JavaPlugin plugin;

    public UpdateChecker(JavaPlugin plugin) {
        this.plugin = plugin;
    }

    public void checkAsync() {
        SchedulerUtil.runAsync(plugin, () -> {
            HttpURLConnection connection = null;
            try {
                connection = (HttpURLConnection) URI.create(API_URL).toURL().openConnection();
                connection.setConnectTimeout(TIMEOUT_MS);
                connection.setReadTimeout(TIMEOUT_MS);
                connection.setRequestMethod("GET");
                int status = connection.getResponseCode();
                if (status < 200 || status >= 300) {
                    throw new IOException("Update service returned HTTP " + status);
                }
                byte[] response;
                try (InputStream input = connection.getInputStream()) {
                    response = input.readNBytes(MAX_RESPONSE_BYTES + 1);
                }
                if (response.length == 0 || response.length > MAX_RESPONSE_BYTES) {
                    throw new IOException("Update service returned an invalid response");
                }

                String latestVersion = new String(response, StandardCharsets.UTF_8).trim();
                String currentVersion = plugin.getDescription().getVersion();
                if (isNewer(latestVersion, currentVersion)) {
                    plugin.getLogger().info("A new version is available: " + latestVersion
                            + " (current: " + currentVersion + ")");
                    plugin.getLogger().info("Download: https://www.spigotmc.org/resources/"
                            + SPIGOT_RESOURCE_ID);
                }
            } catch (IOException e) {
                plugin.getLogger().fine("Could not check for updates: " + e.getMessage());
            } finally {
                if (connection != null) {
                    connection.disconnect();
                }
            }
        });
    }

    /** Compares dotted numeric versions and ignores any suffix, such as in {@code 0.2.0-SNAPSHOT}. */
    static boolean isNewer(String candidate, String current) {
        int[] left = numbers(candidate);
        int[] right = numbers(current);
        for (int i = 0; i < Math.max(left.length, right.length); i++) {
            int difference = Integer.compare(i < left.length ? left[i] : 0, i < right.length ? right[i] : 0);
            if (difference != 0) {
                return difference > 0;
            }
        }
        return false;
    }

    private static int[] numbers(String version) {
        Matcher matcher = VERSION.matcher(version);
        return matcher.find()
                ? Arrays.stream(matcher.group().split("\\.")).mapToInt(Integer::parseInt).toArray()
                : new int[0];
    }
}
