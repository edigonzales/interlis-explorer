package guru.interlis.dbeaver.inspector;

import guru.interlis.dbeaver.datasource.InterlisDataSource;
import guru.interlis.explorer.DuckDbStore.StoredObject;
import guru.interlis.explorer.ExplorerQueries.Occurrence;
import guru.interlis.explorer.ObjectInspection;
import guru.interlis.explorer.ObjectInspection.Entry;
import guru.interlis.transfer.TransferPlan;
import org.jkiss.dbeaver.model.runtime.DBRProgressMonitor;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

record InspectionRequest(InterlisDataSource source, Occurrence occurrence) {
    private static final int LINK_LIMIT = 100;

    boolean isConnected() {
        return InterlisDataSource.current(source.getContainer()) == source;
    }

    Optional<Result> load(DBRProgressMonitor monitor) throws SQLException {
        return source.withSession(monitor, (session, cancellation) -> {
            var store = session.store();
            var object = store.objectAt(occurrence.sourcePosition());
            if (object.isEmpty()) return Optional.empty();
            cancellation.throwIfCancellationRequested();
            var relationships = store.relationships(object.get(), LINK_LIMIT);
            cancellation.throwIfCancellationRequested();
            var plan = session.plan();
            var inspection = new ObjectInspection(object.get(), plan, relationships);
            var roots = new ArrayList<>(inspection.attributes());
            roots.addAll(inspection.links());
            var reveal = inspection.pathTo(occurrence).map(path -> entryPath(roots, path)).orElse(List.of());
            return Optional.of(new Result(object.get(), plan, List.copyOf(roots), reveal, inspection.linksLimited()));
        });
    }

    private static List<Entry> entryPath(List<Entry> entries, String path) {
        var ancestors = new ArrayList<Entry>();
        while (!entries.isEmpty()) {
            var match = entries.stream().filter(entry ->
                    path.equals(entry.path()) || path.startsWith(entry.path() + '/'))
                    .max(Comparator.comparingInt(entry -> entry.path().length()));
            if (match.isEmpty()) break;
            var entry = match.get();
            ancestors.add(entry);
            if (path.equals(entry.path())) return List.copyOf(ancestors);
            entries = entry.children();
        }
        return List.of();
    }

    record Result(StoredObject object, TransferPlan plan, List<Entry> roots,
                  List<Entry> reveal, boolean linksLimited) {
        List<Entry> pathTo(String path) {
            return entryPath(roots, path);
        }
    }
}
