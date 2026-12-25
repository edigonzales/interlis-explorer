package guru.interlis.dbeaver.datasource;

import guru.interlis.execution.CancellationToken;
import guru.interlis.explorer.QueryOptions;
import guru.interlis.explorer.host.ExplorerSession;
import guru.interlis.model.QualifiedName;
import guru.interlis.model.SymbolKind;
import guru.interlis.transfer.RoleSlot;
import org.jkiss.dbeaver.model.DBPObjectWithOrdinalPosition;
import org.jkiss.dbeaver.model.DBPOverloadedObject;
import org.jkiss.dbeaver.model.struct.DBSObject;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

/** Navigator metadata built before publication, in TransferPlan order. */
public final class NavigatorEntry implements DBSObject, DBPObjectWithOrdinalPosition, DBPOverloadedObject {
    private final DBSObject parent;
    private final String name;
    private final String label;
    private final String description;
    private final int position;
    private final QualifiedName queryClass;
    private List<NavigatorEntry> entries = List.of();

    private NavigatorEntry(DBSObject parent, String name, String label, String description, int position,
                           QualifiedName queryClass) {
        this.parent = parent;
        this.name = name;
        this.label = label;
        this.description = description;
        this.position = position;
        this.queryClass = queryClass;
    }

    static List<NavigatorEntry> read(InterlisDataSource source, ExplorerSession session, CancellationToken cancellation)
            throws SQLException {
        var counts = new HashMap<String, Long>();
        try (var rows = session.store().query("""
                SELECT qualified_name, direct_count FROM (SHOW CLASSES WITH COUNTS)
                """, QueryOptions.defaults(), cancellation)) {
            while (rows.next()) counts.put(rows.getString(0), rows.getDecimal(1).longValueExact());
            if (rows.truncated()) throw new SQLException("Incomplete INTERLIS class counts");
        }
        var plan = session.plan();
        var models = new ArrayList<NavigatorEntry>();
        for (var model : plan.models()) {
            cancellation.throwIfCancellationRequested();
            var modelName = model.name().declared();
            var modelEntry = new NavigatorEntry(source, modelName.last(), modelName.last(),
                    "INTERLIS model " + modelName, models.size(), null);
            var topics = new ArrayList<NavigatorEntry>();
            for (var topicRef : model.topics()) {
                var topic = plan.topic(topicRef).orElseThrow();
                var topicName = topic.name().declared();
                var topicEntry = new NavigatorEntry(modelEntry, topicName.last(), topicName.last(),
                        "Topic " + topicName, topics.size(), null);
                var types = new ArrayList<NavigatorEntry>();
                for (var typeRef : topic.objectTypes()) {
                    cancellation.throwIfCancellationRequested();
                    var type = plan.object(typeRef).orElseThrow();
                    if (type.kind() == SymbolKind.STRUCTURE) continue;
                    var typeName = type.name().declared();
                    boolean isClass = type.kind() == SymbolKind.CLASS;
                    String label = isClass ? typeName.last() + " (" + counts.getOrDefault(typeName.toString(), 0L) + ")"
                            : typeName.last();
                    var typeEntry = new NavigatorEntry(topicEntry, typeName.last(), label,
                             (isClass ? "Class " : "Association ") + typeName, types.size(), isClass ? typeName : null);
                    var slots = new ArrayList<NavigatorEntry>();
                    for (var slot : type.slots()) {
                        var slotName = slot.name().declared();
                        String kind = slot instanceof RoleSlot ? "Role " : "Attribute ";
                        slots.add(new NavigatorEntry(typeEntry, slotName.last(), slotName.last(),
                                kind + slotName, slots.size(), null));
                    }
                    typeEntry.entries = List.copyOf(slots);
                    types.add(typeEntry);
                }
                topicEntry.entries = List.copyOf(types);
                topics.add(topicEntry);
            }
            modelEntry.entries = List.copyOf(topics);
            models.add(modelEntry);
        }
        return List.copyOf(models);
    }

    /** Immutable entries of an active delivery; empty after disconnection. */
    public List<NavigatorEntry> getEntries() {
        return getDataSource().isClosed() ? List.of() : entries;
    }

    /** Declared, fully qualified IQL source name for a class node, otherwise null. */
    public QualifiedName queryClass() { return queryClass; }

    @Override public String getName() { return name; }
    @Override public String getOverloadedName() { return label; }
    @Override public String getDescription() { return description; }
    @Override public int getOrdinalPosition() { return position; }
    @Override public DBSObject getParentObject() { return parent; }
    @Override public InterlisDataSource getDataSource() { return (InterlisDataSource) parent.getDataSource(); }
    @Override public boolean isPersisted() { return true; }
}
