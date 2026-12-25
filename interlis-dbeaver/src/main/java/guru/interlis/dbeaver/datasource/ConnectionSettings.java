package guru.interlis.dbeaver.datasource;

import guru.interlis.repository.FetchPolicy;
import guru.interlis.repository.ModelSourceLocations;
import guru.interlis.repository.RepositoryConfig;
import guru.interlis.repository.RepositorySource;
import org.jkiss.dbeaver.model.connection.DBPConnectionConfiguration;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;

/** The persisted values belong to DBeaver's connection configuration. */
record ConnectionSettings(String delivery, String models, String modelSources) {
    private static final String MODELS = "interlis.modelFiles";
    private static final String DIRECTORIES = "interlis.modelDirectories";
    private static final String REPOSITORIES = "interlis.repositories";
    private static final String MODEL_SOURCES = "interlis.modelSources";
    private static final String PUBLIC_REPOSITORY = "interlis.publicRepository";

    static ConnectionSettings read(DBPConnectionConfiguration configuration) {
        var locations = configuration.getProviderProperty(MODEL_SOURCES);
        if (locations == null) {
            var migrated = new ArrayList<>(lines(value(configuration.getProviderProperty(DIRECTORIES))));
            lines(value(configuration.getProviderProperty(REPOSITORIES))).forEach(
                    location -> migrated.add(location.endsWith("/") ? location : location + "/"));
            locations = String.join("\n", migrated);
        }
        return new ConnectionSettings(value(configuration.getDatabaseName()),
                value(configuration.getProviderProperty(MODELS)), locations);
    }

    void save(DBPConnectionConfiguration configuration) {
        configuration.setDatabaseName(delivery.strip());
        configuration.setProviderProperty(MODELS, models.strip());
        configuration.setProviderProperty(MODEL_SOURCES, modelSources.strip());
        configuration.removeProviderProperty(PUBLIC_REPOSITORY);
        configuration.removeProviderProperty(DIRECTORIES);
        configuration.removeProviderProperty(REPOSITORIES);
    }

    Path deliveryPath() {
        if (delivery.isBlank()) throw new IllegalArgumentException("Select an XTF delivery.");
        var path = Path.of(delivery.strip());
        if (!path.isAbsolute() || path.getFileName() == null) {
            throw new IllegalArgumentException("Enter an absolute XTF file path.");
        }
        return path;
    }

    List<Path> modelPaths(Path base) {
        return paths(models, base);
    }

    RepositoryConfig repositoryConfig(Path base) {
        var sources = new LinkedHashSet<RepositorySource>();
        sources.add(ModelSourceLocations.parse(".", base));
        for (var location : lines(modelSources)) {
            sources.add(ModelSourceLocations.parse(location, base));
        }
        var publicSource = ModelSourceLocations.parse(ModelSourceLocations.PUBLIC_REPOSITORY, base);
        sources.remove(publicSource);
        sources.add(publicSource);
        return new RepositoryConfig(List.copyOf(sources), FetchPolicy.defaults());
    }

    private static List<Path> paths(String text, Path base) {
        return lines(text).stream().map(path -> base.resolve(Path.of(path))).toList();
    }

    private static List<String> lines(String text) {
        return text.lines().map(String::strip).filter(line -> !line.isEmpty()).toList();
    }

    private static String value(String text) {
        return Objects.requireNonNullElse(text, "");
    }
}
