package guru.interlis.dbeaver.datasource;

import guru.interlis.execution.CancellationToken;
import guru.interlis.execution.OperationCancelledException;
import guru.interlis.explorer.host.ExplorerSession;
import guru.interlis.repository.HostRepositories;
import guru.interlis.repository.RepositoryCacheConfiguration;
import guru.interlis.transfer.TransferPlan;
import org.jkiss.dbeaver.DBException;
import org.jkiss.dbeaver.Log;
import org.jkiss.dbeaver.model.DBPDataSourceContainer;
import org.jkiss.dbeaver.model.DBPDataSourceInfo;
import org.jkiss.dbeaver.model.exec.DBCExecutionContext;
import org.jkiss.dbeaver.model.runtime.DBRProgressMonitor;
import org.jkiss.dbeaver.model.impl.AbstractSimpleDataSource;
import org.jkiss.dbeaver.model.impl.sql.BasicSQLDialect;
import org.jkiss.dbeaver.model.struct.DBSObject;

import java.io.IOException;
import java.nio.file.FileSystemException;
import java.sql.SQLException;
import java.util.List;

/** One delivery and one Store lifetime for a DBeaver connection attempt. */
public final class InterlisDataSource extends AbstractSimpleDataSource<InterlisMetadataContext> {
    private static final Log LOG = Log.getLog(InterlisDataSource.class);
    private final Object storeAccess = new Object();
    private volatile boolean closed;
    private volatile List<NavigatorEntry> models = List.of();
    private volatile TransferPlan plan;
    // Only accessed with storeAccess held.
    private ExplorerSession session;

    InterlisDataSource(DBPDataSourceContainer container) {
        super(container);
        executionContext = new InterlisMetadataContext(this);
        addExecutionContext(executionContext);
    }

    void open(ConnectionSettings settings, DBRProgressMonitor monitor) throws DBException {
        CancellationToken cancellation = cancellation(monitor);
        synchronized (storeAccess) {
            ExplorerSession opened = null;
            try {
                cancellation.throwIfCancellationRequested();
                var delivery = settings.deliveryPath();
                var base = delivery.getParent();
                var config = settings.repositoryConfig(base);
                monitor.subTask("Resolve models and import XTF");
                try (var repositories = HostRepositories.createObserved(base,
                        RepositoryCacheConfiguration.defaults(java.nio.file.Path.of(System.getProperty("user.home"))),
                        ignored -> {})) {
                    var models = settings.modelPaths(base);
                    opened = ExplorerSession.openWithModelSources(delivery, models, repositories, config, false, cancellation);
                }
                monitor.subTask("Read INTERLIS navigator metadata");
                var entries = NavigatorEntry.read(this, opened, cancellation);
                synchronized (this) {
                    cancellation.throwIfCancellationRequested();
                    session = opened;
                    plan = opened.plan();
                    models = entries;
                }
            } catch (Throwable failure) {
                if (opened != null) {
                    try {
                        opened.close();
                    } catch (IOException | SQLException | RuntimeException cleanup) {
                        failure.addSuppressed(cleanup);
                    }
                }
                if (failure instanceof Error error) throw error;
                String message = switch (failure) {
                    case OperationCancelledException ignored -> "INTERLIS connection cancelled.";
                    case ExplorerSession.ModelFailure ignored -> "Cannot prepare INTERLIS models.";
                    case FileSystemException ignored -> "Cannot access INTERLIS input.";
                    default -> "Cannot import the INTERLIS delivery or read its metadata.";
                };
                if (cancellation.isCancellationRequested()) message = "INTERLIS connection cancelled.";
                throw new DBException(message + " " + failure.getMessage(), failure);
            }
        }
    }

    /**
     * Returns the open data source for this exact DBeaver connection, or null if
     * disconnected. Check again before applying results posted to the UI.
     */
    public static InterlisDataSource current(DBPDataSourceContainer connection) {
        return connection.getDataSource() instanceof InterlisDataSource source && !source.closed ? source : null;
    }

    /** Immutable plan published after import; null before publication or after disconnect. */
    public TransferPlan activePlan() {
        return closed ? null : plan;
    }

    @FunctionalInterface
    public interface SessionWork<T> {
        T run(ExplorerSession session, CancellationToken cancellation) throws SQLException;
    }

    /**
     * Borrows the active session on a worker thread, exclusively for this callback.
     * Close all cursors inside the callback and return only detached results. A
     * disconnect invalidates in-flight results and requests cooperative cancellation.
     */
    public <T> T withSession(DBRProgressMonitor monitor, SessionWork<T> work) throws SQLException {
        CancellationToken cancellation = cancellation(monitor);
        synchronized (storeAccess) {
            cancellation.throwIfCancellationRequested();
            if (session == null) throw new IllegalStateException("INTERLIS delivery is not open");
            T result = work.run(session, cancellation);
            cancellation.throwIfCancellationRequested();
            return result;
        }
    }

    private CancellationToken cancellation(DBRProgressMonitor monitor) {
        return () -> closed || monitor.isCanceled() || Thread.currentThread().isInterrupted();
    }

    boolean isClosed() {
        return closed;
    }

    /** Immutable navigator roots; access does not read the Store. */
    public List<NavigatorEntry> getModels() {
        return closed ? List.of() : models;
    }

    @Override
    public List<NavigatorEntry> getChildren(DBRProgressMonitor monitor) {
        return getModels();
    }

    @Override
    public DBSObject getChild(DBRProgressMonitor monitor, String name) {
        return getModels().stream().filter(model -> model.getName().equals(name)).findFirst().orElse(null);
    }

    @Override
    public Class<NavigatorEntry> getPrimaryChildType(DBRProgressMonitor monitor) {
        return NavigatorEntry.class;
    }

    @Override
    public void cacheStructure(DBRProgressMonitor monitor, int scope) {}

    @Override
    public DBPDataSourceInfo getInfo() {
        return InterlisMetadataContext.INFO;
    }

    @Override
    public BasicSQLDialect getSQLDialect() {
        // Required by the DBeaver connection initializer; no SQL execution context is provided.
        return BasicSQLDialect.INSTANCE;
    }

    @Override
    public void initialize(DBRProgressMonitor monitor) {}

    @Override
    public InterlisMetadataContext openIsolatedContext(DBRProgressMonitor monitor, String purpose,
                                                       DBCExecutionContext copyFrom) throws DBException {
        throw new DBException("INTERLIS deliveries do not provide SQL connections.");
    }

    @Override
    public void shutdown(DBRProgressMonitor monitor) {
        synchronized (this) {
            closed = true;
            plan = null;
            models = List.of();
        }
        synchronized (storeAccess) {
            var opened = session;
            session = null;
            if (opened != null) {
                try {
                    opened.close();
                } catch (IOException | SQLException | RuntimeException failure) {
                    LOG.error("Cannot close INTERLIS delivery " + getName(), failure);
                }
            }
        }
        super.shutdown(monitor);
    }
}
