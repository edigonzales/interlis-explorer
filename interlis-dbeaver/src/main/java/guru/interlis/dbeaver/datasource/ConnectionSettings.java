package guru.interlis.dbeaver.datasource;

import guru.interlis.repository.FetchPolicy;
import guru.interlis.repository.RepositoryBase;
import guru.interlis.repository.RepositoryConfig;
import guru.interlis.repository.RepositorySource;
import guru.interlis.repository.SourceLocator;
import org.jkiss.dbeaver.model.connection.DBPConnectionConfiguration;

import java.net.URI;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

/** The persisted values belong to DBeaver's connection configuration. */
record ConnectionSettings(String delivery, String models, String directories, String repositories) {
    private static final String MODELS = "interlis.modelFiles";
    private static final String DIRECTORIES = "interlis.modelDirectories";
    private static final String REPOSITORIES = "interlis.repositories";

    static ConnectionSettings read(DBPConnectionConfiguration configuration) {
        return new ConnectionSettings(value(configuration.getDatabaseName()),
                value(configuration.getProviderProperty(MODELS)),
                value(configuration.getProviderProperty(DIRECTORIES)),
                value(configuration.getProviderProperty(REPOSITORIES)));
    }

    void save(DBPConnectionConfiguration configuration) {
        configuration.setDatabaseName(delivery.strip());
        configuration.setProviderProperty(MODELS, models.strip());
        configuration.setProviderProperty(DIRECTORIES, directories.strip());
        configuration.setProviderProperty(REPOSITORIES, repositories.strip());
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

    List<Path> searchDirectories(Path base) {
        return paths(directories, base);
    }

    RepositoryConfig repositoryConfig() {
        var sources = lines(repositories).stream().map(ConnectionSettings::repository).toList();
        return new RepositoryConfig(sources, FetchPolicy.defaults());
    }

    private static RepositorySource repository(String value) {
        URI base = URI.create(value.endsWith("/") ? value : value + "/");
        if (!(("https".equalsIgnoreCase(base.getScheme()) || "http".equalsIgnoreCase(base.getScheme()))
                && base.getHost() != null || "file".equalsIgnoreCase(base.getScheme()) && !base.isOpaque())
                || base.getRawUserInfo() != null || base.getRawQuery() != null || base.getRawFragment() != null) {
            throw new IllegalArgumentException("Enter a repository base URL (https:, http: or file:).");
        }
        return new RepositorySource(new RepositoryBase(base), new SourceLocator(base.resolve("ilimodels.xml").toString()));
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
