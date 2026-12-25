package guru.interlis.dbeaver.datasource;

import org.jkiss.dbeaver.DBException;
import org.jkiss.dbeaver.model.DBPDataSourceContainer;
import org.jkiss.dbeaver.model.connection.DBPConnectionConfiguration;
import org.jkiss.dbeaver.model.connection.DBPDriver;
import org.jkiss.dbeaver.model.impl.AbstractDataSourceProvider;
import org.jkiss.dbeaver.model.runtime.DBRProgressMonitor;

public final class InterlisProvider extends AbstractDataSourceProvider<InterlisDataSource> {
    public InterlisProvider() {
        super(InterlisDataSource.class);
    }

    @Override
    public long getFeatures() {
        return FEATURE_NONE;
    }

    @Override
    public String getConnectionURL(DBPDriver driver, DBPConnectionConfiguration configuration) {
        return ConnectionSettings.read(configuration).delivery();
    }

    @Override
    public InterlisDataSource openDataSource(DBRProgressMonitor monitor, DBPDataSourceContainer container)
            throws DBException {
        // DBeaver runs the provider in its ConnectJob (or the connection test worker).
        var dataSource = new InterlisDataSource(container);
        dataSource.open(ConnectionSettings.read(container.getActualConnectionConfiguration()), monitor);
        return dataSource;
    }
}
