package dev.twme.worldeditsync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import org.junit.Test;
import org.yaml.snakeyaml.Yaml;

/** Every platform finds the plugin through a filtered resource, not through generated code. */
public class PluginDescriptorTest {

    @Test
    public void descriptorsShareTheVersionAndPointToExistingClasses() throws Exception {
        Object version = load("plugin.yml").get("version");
        for (String name : new String[] {"plugin.yml", "bungee.yml", "velocity-plugin.json"}) {
            Map<String, Object> descriptor = load(name);
            assertEquals(name, version, descriptor.get("version"));
            assertNotNull(Class.forName(
                    (String) descriptor.get("main"), false, getClass().getClassLoader()));
        }
    }

    private Map<String, Object> load(String name) throws Exception {
        try (InputStream input = getClass().getResourceAsStream("/" + name)) {
            String text = new String(input.readAllBytes(), StandardCharsets.UTF_8);
            assertFalse(name + " contains an unresolved placeholder", text.contains("${"));
            return new Yaml().load(text); // JSON is valid YAML
        }
    }
}
