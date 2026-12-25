package guru.interlis.explorer.host;

import guru.interlis.execution.CancellationToken;
import guru.interlis.explorer.DuckDbStore;
import guru.interlis.model.QualifiedName;
import guru.interlis.repository.FetchPolicy;
import guru.interlis.repository.HostRepositories;
import guru.interlis.repository.ModelSourceLocations;
import guru.interlis.repository.RepositoryConfig;
import guru.interlis.transfer.TransferPlan;
import guru.interlis.xtf.XtfHeaderProbe;
import guru.interlis.xtf23.Xtf23Reader;
import guru.interlis.xtf24.Xtf24Limits;
import guru.interlis.xtf24.Xtf24ReadProfile;
import guru.interlis.xtf24.Xtf24Reader;

import java.io.Closeable;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Owns the read-only store and temporary files for one imported delivery. Use the
 * store from one caller at a time and close its cursors before closing the session.
 */
public final class ExplorerSession implements AutoCloseable {
    private final TransferPlan plan;
    private final DuckDbStore store;
    private final Path directory;
    private final Set<QualifiedName> storedObjectTypes;

    private ExplorerSession(TransferPlan plan, DuckDbStore store, Path directory,
                            Set<QualifiedName> storedObjectTypes) {
        this.plan = plan;
        this.store = store;
        this.directory = directory;
        this.storedObjectTypes = Set.copyOf(storedObjectTypes);
    }

    /**
     * Resolves the local sources and header models using the supplied repository services
     * and policy, then imports XTF 2.3 or 2.4 FULL for inspection. All arguments and list
     * elements must be nonnull. The caller retains ownership of the input files and
     * repository services. Spatial installation, if enabled, may access the network.
     *
     * @throws IOException if input, model resolution, compilation or transfer planning fails
     * @throws SQLException if the store cannot be created, populated or read
     * @throws guru.interlis.execution.OperationCancelledException if cancellation is observed
     * @throws RuntimeException if transfer decoding or the import profile rejects the delivery
     */
    public static ExplorerSession open(Path xtf, List<Path> models, HostRepositories.Access repositories,
                                        RepositoryConfig configured, boolean spatial, CancellationToken cancellation)
            throws IOException, SQLException {
        return open(xtf, models, List.of(), repositories, configured, spatial, cancellation);
    }

    /**
     * Opens a delivery with additional local model search directories. Explicit files are
     * compiler roots; directory entries are candidates for header models and missing imports.
     * Directories are searched non-recursively in the supplied order. See the other
     * {@code open} overload for ownership and cancellation.
     *
     * @throws ModelFailure if resolution, compilation or transfer planning fails
     * @throws NoSuchFileException if an explicit input path is missing
     * @throws IOException if input or model sources cannot be read
     * @throws SQLException if the store cannot be created, populated or read
     */
    public static ExplorerSession open(Path xtf, List<Path> models, List<Path> modelDirectories,
                                        HostRepositories.Access repositories, RepositoryConfig configured,
                                        boolean spatial, CancellationToken cancellation)
            throws IOException, SQLException {
        return open(xtf, models, modelDirectories,
                new ExplorerModels(repositories, configured, repositories.closureService(), true), spatial, cancellation);
    }

    /**
     * Opens XTF 2.3 or 2.4 FULL using the ordered model sources in {@code configured}.
     * A local model directory without an index is searched non-recursively. Pass the
     * transfer's parent as a model source to search beside the transfer. Explicit
     * model files remain compiler roots. An offline fetch policy permits local model
     * files and verified cached HTTP content. Arguments and list elements must be non-null.
     * Ownership, cancellation and errors are as for {@link #open(Path, List, HostRepositories.Access,
     * RepositoryConfig, boolean, CancellationToken)}.
     */
    public static ExplorerSession openWithModelSources(Path xtf, List<Path> models, HostRepositories.Access repositories,
                                                      RepositoryConfig configured, boolean spatial,
                                                      CancellationToken cancellation) throws IOException, SQLException {
        var policy = configured.fetchPolicy();
        var loader = ModelSourceLocations.withLooseDirectories(repositories.loader(), policy, ignored -> {});
        // The decorator applies offline policy to HTTP only; live local files remain available.
        var search = policy.offline() ? new RepositoryConfig(configured.sources(),
                new FetchPolicy(false, policy.maxBytes(), policy.connectTimeout(), policy.readTimeout(),
                        policy.requestTimeout())) : configured;
        return open(xtf, models, List.of(),
                new ExplorerModels(repositories, search, repositories.closureService(loader), false), spatial, cancellation);
    }

    private static ExplorerSession open(Path xtf, List<Path> models, List<Path> modelDirectories,
                                        ExplorerModels modelResolution, boolean spatial, CancellationToken cancellation)
            throws IOException, SQLException {
        models = List.copyOf(models);
        modelDirectories = List.copyOf(modelDirectories);
        cancellation.throwIfCancellationRequested();
        var limits = Xtf24Limits.defaults();
        XtfHeaderProbe.Header header;
        try (var input = Files.newInputStream(xtf)) {
            header = XtfHeaderProbe.inspect(input, limits.maxIdentifierCodeUnits(), cancellation);
        } catch (XtfHeaderProbe.InvalidHeader failure) {
            throw new IOException("Cannot read XTF model declarations: " + failure.getMessage(), failure);
        }
        var plan = modelResolution.compile(models, modelDirectories, header, cancellation);
        cancellation.throwIfCancellationRequested();
        var directory = Files.createTempDirectory("interlis-explorer-");
        var database = directory.resolve("transfer.duckdb");
        DuckDbStore opened = null;
        try {
            var source = Optional.of(ExplorerModels.sourceId(xtf));
            try (var store = spatial ? DuckDbStore.openWithSpatial(database, plan) : DuckDbStore.open(database, plan);
                 var input = Files.newInputStream(xtf);
                 var reader = switch (header.encoding()) {
                     case XTF23 -> new Xtf23Reader(plan, input, source);
                     case XTF24 -> new Xtf24Reader(plan, input, source, limits, Xtf24ReadProfile.DMAV_1_1);
                 }) {
                store.importTransfer(reader, cancellation, DuckDbStore.ImportMode.INSPECT);
            }
            cancellation.throwIfCancellationRequested();
            opened = DuckDbStore.openReadOnly(database, plan);
            var objectTypes = opened.storedObjectTypes();
            cancellation.throwIfCancellationRequested();
            return new ExplorerSession(plan, opened, directory, objectTypes);
        } catch (IOException | SQLException | RuntimeException | Error failure) {
            try {
                release(opened, directory);
            } catch (IOException | SQLException | RuntimeException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    /** Failure to obtain a usable transfer model; the message includes the host diagnostics. */
    public static final class ModelFailure extends IOException {
        ModelFailure(String message) {
            super(message);
        }

        ModelFailure(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** Returns the immutable plan and schema, which remain usable after closing. */
    public TransferPlan plan() {
        return plan;
    }

    /** Borrows the nonnull read-only store until the session closes; do not close it separately. */
    public DuckDbStore store() {
        return store;
    }

    /** Returns the temporary directory owned by the session. Do not modify or reuse it. */
    public Path directory() {
        return directory;
    }

    /** Returns an immutable, unordered set of declared types that occur in the store. */
    public Set<QualifiedName> storedObjectTypes() {
        return storedObjectTypes;
    }

    /** Closes the store and removes its temporary directory. */
    @Override
    public void close() throws IOException, SQLException {
        release(store, directory);
    }

    @SuppressWarnings("try")
    private static void release(DuckDbStore store, Path directory) throws IOException, SQLException {
        try (Closeable cleanup = () -> deleteDirectory(directory); store) {
            // Resource closing order releases the database first.
        }
    }

    private static void deleteDirectory(Path directory) throws IOException {
        List<Path> paths;
        try (var files = Files.walk(directory)) {
            paths = files.sorted(Comparator.reverseOrder()).toList();
        } catch (NoSuchFileException absent) {
            return;
        }
        for (var path : paths) {
            Files.deleteIfExists(path);
        }
    }
}
