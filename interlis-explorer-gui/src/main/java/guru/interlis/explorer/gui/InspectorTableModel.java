package guru.interlis.explorer.gui;

import guru.interlis.explorer.DuckDbStore.StoredObject;
import guru.interlis.explorer.ExplorerQueries.Occurrence;
import guru.interlis.explorer.ObjectInspection;
import guru.interlis.explorer.ObjectInspection.Entry;
import guru.interlis.explorer.ObjectRelationships;
import guru.interlis.model.CoordinateType;
import guru.interlis.model.GeometryType;
import guru.interlis.model.StructureValueType;
import guru.interlis.model.SymbolRef;
import guru.interlis.model.TypeDescriptor;
import guru.interlis.model.TypeRef;
import guru.interlis.transfer.AttributeSlot;
import guru.interlis.transfer.TransferGeometry;
import guru.interlis.transfer.TransferPlan;
import guru.interlis.transfer.TransferValue;
import guru.interlis.transfer.TransferValue.Reference;

import javax.swing.table.AbstractTableModel;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

final class InspectorTableModel extends AbstractTableModel {
    private record Row(Entry entry, String label, String summary, int depth) {}

    private final List<Row> rows = new ArrayList<>();
    private TransferPlan plan;
    private ObjectInspection inspection;
    private long selectedPosition;

    void show(TransferPlan plan, StoredObject selected, ObjectRelationships relationships) {
        inspection = new ObjectInspection(selected, plan, relationships);
        this.plan = plan;
        selectedPosition = selected.position();
        rows.clear();
        inspection.attributes().forEach(entry -> rows.add(row(entry, 0)));
        var links = inspection.links();
        if (!links.isEmpty() || inspection.linksLimited()) {
            rows.add(new Row(null, "Beziehungen", links.size() + (inspection.linksLimited() ? " shown (limit)" : ""), 0));
            links.forEach(entry -> rows.add(new Row(entry, entry.label(), "", 0)));
        }
        fireTableDataChanged();
    }

    void clear() {
        plan = null;
        inspection = null;
        rows.clear();
        fireTableDataChanged();
    }

    @Override
    public int getRowCount() {
        return rows.size();
    }

    @Override
    public int getColumnCount() {
        return 2;
    }

    @Override
    public String getColumnName(int column) {
        return column == 0 ? "Attribute" : "Value";
    }

    @Override
    public String getValueAt(int row, int column) {
        var entry = rows.get(row);
        return column == 0 ? entry.label() : entry.summary();
    }

    int depth(int row) {
        return rows.get(row).depth();
    }

    boolean expandable(int row) {
        var entry = rows.get(row).entry();
        return entry != null && entry.hasChildren();
    }

    OptionalLong target(int row) {
        if (row < 0 || row >= rows.size()) {
            return OptionalLong.empty();
        }
        var entry = rows.get(row).entry();
        return entry == null ? OptionalLong.empty() : entry.targetPosition();
    }

    Optional<String> pathTo(int row) {
        return Optional.ofNullable(rows.get(row).entry()).map(Entry::path);
    }

    /** Resolves a stored value path before expanding any inspector rows. */
    int revealOccurrence(Occurrence occurrence) {
        if (inspection == null) {
            return -1;
        }
        return inspection.pathTo(occurrence).map(this::reveal).orElse(-1);
    }

    int reveal(String path) {
        for (int row = 0; row < rows.size(); row++) {
            var entry = rows.get(row).entry();
            if (entry != null) {
                if (path.equals(entry.path())) {
                    return row;
                }
                if (path.startsWith(entry.path() + '/') && !expanded(row)) {
                    toggle(row);
                }
            }
        }
        return -1;
    }

    boolean expanded(int row) {
        return row + 1 < rows.size() && depth(row + 1) > depth(row);
    }

    void toggle(int row) {
        if (row < 0 || row >= rows.size() || !expandable(row)) {
            return;
        }

        int firstChild = row + 1;
        int parentDepth = depth(row);
        if (expanded(row)) {
            int end = firstChild + 1;
            while (end < rows.size() && depth(end) > parentDepth) {
                end++;
            }
            rows.subList(firstChild, end).clear();
            fireTableRowsDeleted(firstChild, end - 1);
        } else {
            var entry = rows.get(row).entry();
            boolean ownLink = parentDepth == 0 && entry.occurrence()
                    .filter(source -> source.sourcePosition() == selectedPosition && source.valuePath().isEmpty()).isPresent();
            var children = entry.children().stream()
                    // A standalone link's attributes already appear in the top-level attribute rows.
                    .filter(child -> !ownLink || !(child.slot().orElse(null) instanceof AttributeSlot))
                    .map(child -> row(child, parentDepth + 1)).toList();
            if (!children.isEmpty()) {
                rows.addAll(firstChild, children);
                fireTableRowsInserted(firstChild, firstChild + children.size() - 1);
            }
        }
        fireTableRowsUpdated(row, row);
    }

    private Row row(Entry entry, int depth) {
        var summary = entry.implicitParticipant().map(ExplorerDataset::objectLabel)
                .orElseGet(() -> displayValue(entry));
        return new Row(entry, entry.label(), summary, depth);
    }

    private String displayValue(Entry entry) {
        return switch (entry.value().orElse(null)) {
            case null -> "Absent";
            case TransferValue.Undefined ignored -> "Undefined";
            case TransferValue.Malformed ignored -> "Invalid value";
            case TransferValue.Text text -> text.value();
            case TransferValue.BooleanValue flag -> flag.value() ? "TRUE" : "FALSE";
            case TransferValue.Enumeration enumeration -> String.join(".", enumeration.path());
            case TransferValue.NumberValue number -> number.lexeme();
            case TransferValue.Oid oid -> oid.lexeme();
            case TransferValue.ClassName name -> name.name().toString();
            case TransferValue.AttributePath path -> path.name().toString();
            case TransferValue.Binary binary -> "BINARY (" + binary.size() + " bytes)";
            case TransferValue.XmlFragment ignored -> "XML";
            case TransferValue.Structured structure -> plan.object(structure.type()).orElseThrow().name().declared().toString();
            case TransferValue.Repeated repeated -> repeated.kind()
                    + entry.elementType().map(type -> " OF " + typeName(type)).orElse("")
                    + " (" + repeated.values().size() + ")";
            case TransferValue.Reference reference -> ExplorerDataset.displayReference(reference);
            case TransferGeometry.Coordinate ignored -> "COORD";
            case TransferGeometry.MultiCoordinate ignored -> "MULTICOORD";
            case TransferGeometry ignored -> typeName(entry.type().orElseThrow());
        };
    }

    private String typeName(TypeRef type) {
        return typeName(plan.type(type).known().orElseThrow());
    }

    private String typeName(TypeDescriptor type) {
        return switch (type) {
            case CoordinateType coordinate -> coordinate.multiCoordinate() ? "MULTICOORD" : "COORD";
            case GeometryType geometry -> geometry.geometryKind().name();
            case StructureValueType structure -> structure.target()
                    .map(id -> plan.object(new SymbolRef(plan.snapshotId(), id)).orElseThrow())
                    .map(descriptor -> descriptor.name().declared().toString()).orElse("ANYSTRUCTURE");
            default -> type.kind().name();
        };
    }
}
