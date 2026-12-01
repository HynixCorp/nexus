package us.jcedeno.nexus.core.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.spongepowered.configurate.objectmapping.ObjectMapper;
import org.spongepowered.configurate.yaml.YamlConfigurationLoader;

/** Loads typed YAML records and writes their default values on first run. */
public final class YamlConfigs {
    private YamlConfigs() {}

    /**
     * Loads a typed config using supplied defaults for absent keys.
     * Top-level and nested record types are mapped without plugin-side Configurate annotations.
     * Call during startup or on a worker thread.
     */
    public static synchronized <T> T load(Path path, Class<T> type, T defaults) throws IOException {
        var factory = ObjectMapper.factory();
        var loader = YamlConfigurationLoader.builder().path(path.toAbsolutePath())
            .defaultOptions(options -> options.serializers(serializers ->
                serializers.register(target -> target instanceof Class<?> cls && cls.isRecord(), factory.asTypeSerializer())))
            .build();
        var mapper = factory.get(type);
        var initial = loader.createNode();
        mapper.save(defaults, initial);
        if (Files.notExists(path)) {
            loader.save(initial);
            return defaults;
        }
        var current = loader.load();
        current.mergeFrom(initial);
        return mapper.load(current);
    }
}
