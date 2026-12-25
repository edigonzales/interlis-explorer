package guru.interlis.dbeaver.datasource;

import org.jkiss.dbeaver.DBException;
import org.jkiss.dbeaver.model.exec.DBCException;
import org.jkiss.dbeaver.model.exec.DBCExecutionContext;
import org.jkiss.dbeaver.model.exec.DBCExecutionContextDefaults;
import org.jkiss.dbeaver.model.exec.DBCExecutionPurpose;
import org.jkiss.dbeaver.model.exec.DBCInvalidatePhase;
import org.jkiss.dbeaver.model.exec.DBCStatement;
import org.jkiss.dbeaver.model.exec.DBCStatementType;
import org.jkiss.dbeaver.model.impl.AbstractDataSourceInfo;
import org.jkiss.dbeaver.model.impl.AbstractExecutionContext;
import org.jkiss.dbeaver.model.impl.AbstractSession;
import org.jkiss.dbeaver.model.runtime.DBRProgressMonitor;
import org.osgi.framework.Version;

import java.util.Map;

/** DBeaver opens a metadata session during connection initialization. */
public final class InterlisMetadataContext implements DBCExecutionContext {
    static final AbstractDataSourceInfo INFO = new AbstractDataSourceInfo() {
        @Override public boolean isReadOnlyData() { return true; }
        @Override public boolean isReadOnlyMetaData() { return true; }
        @Override public boolean supportsResultSetOrdering() { return false; }
        @Override public String getDatabaseProductName() { return "INTERLIS"; }
        @Override public String getDatabaseProductVersion() { return "XTF 2.3 / 2.4"; }
        @Override public Version getDatabaseVersion() { return Version.emptyVersion; }
        @Override public String getDriverName() { return "INTERLIS XTF"; }
        @Override public String getDriverVersion() { return ""; }
        @Override public String getSchemaTerm() { return "Topic"; }
        @Override public String getProcedureTerm() { return ""; }
        @Override public String getCatalogTerm() { return "Model"; }
    };

    private final InterlisDataSource dataSource;
    private final long id = AbstractExecutionContext.generateContextId();

    InterlisMetadataContext(InterlisDataSource source) {
        dataSource = source;
    }

    @Override public long getContextId() { return id; }
    @Override public String getContextName() { return "INTERLIS metadata"; }
    @Override public InterlisDataSource getDataSource() { return dataSource; }
    @Override public InterlisDataSource getOwnerInstance() { return dataSource; }
    @Override public DBCExecutionContextDefaults getContextDefaults() { return null; }
    @Override public Map<String, ?> getContextAttributes() { return dataSource.getContextAttributes(); }
    @Override public <T> T getContextAttribute(String key) { return dataSource.getContextAttribute(key); }
    @Override public <T> void setContextAttribute(String key, T value) { dataSource.setContextAttribute(key, value); }
    @Override public void removeContextAttribute(String key) { dataSource.removeContextAttribute(key); }

    @Override
    public boolean isConnected() {
        return !dataSource.isClosed();
    }

    @Override
    public AbstractSession openSession(DBRProgressMonitor monitor, DBCExecutionPurpose purpose, String task) {
        return new AbstractSession(monitor, purpose, task) {
            @Override
            public InterlisMetadataContext getExecutionContext() {
                return InterlisMetadataContext.this;
            }

            @Override
            public InterlisDataSource getDataSource() {
                return dataSource;
            }

            @Override
            public DBCStatement prepareStatement(DBCStatementType type, String text, boolean scrollable,
                                                 boolean updatable, boolean generatedKeys) throws DBCException {
                throw new DBCException("INTERLIS deliveries do not support SQL execution.");
            }

            @Override
            public void cancelBlock(DBRProgressMonitor progress, Thread thread) {
                // This DBeaver metadata session never starts Store work.
            }
        };
    }

    @Override
    public void checkContextAlive(DBRProgressMonitor monitor) throws DBException {
        if (!isConnected()) throw new DBException("The INTERLIS delivery has been disconnected.");
    }

    @Override
    public void invalidateContext(DBRProgressMonitor monitor, DBCInvalidatePhase phase) throws DBException {
        checkContextAlive(monitor);
    }

    @Override
    public boolean isQMLoggingEnabled() {
        return false;
    }

    @Override
    public void close() {}
}
