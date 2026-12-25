package guru.interlis.dbeaver.inspector;

import guru.interlis.explorer.DuckDbStore.StoredObject;
import guru.interlis.explorer.ObjectInspection.Entry;
import guru.interlis.model.CoordinateType;
import guru.interlis.model.GeometryType;
import guru.interlis.model.StructureValueType;
import guru.interlis.model.SymbolRef;
import guru.interlis.model.TypeRef;
import guru.interlis.transfer.TransferGeometry;
import guru.interlis.transfer.TransferIdentity.TransferId;
import guru.interlis.transfer.TransferPlan;
import guru.interlis.transfer.TransferValue;
import org.jkiss.dbeaver.model.DBConstants;

final class InspectorLabels {
    private InspectorLabels() {}

    static String identity(StoredObject object) {
        var id = object.object().identity();
        return id.tid().map(tid -> "TID " + tid.value())
                .or(() -> id.oid().map(oid -> "OID " + oid.value()))
                .orElseGet(() -> "Object " + object.position());
    }

    static String value(Entry entry, TransferPlan plan) {
        if (entry.implicitParticipant().isPresent()) return identity(entry.implicitParticipant().orElseThrow());
        return switch (entry.value().orElse(null)) {
            case null -> DBConstants.NULL_VALUE_LABEL;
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
            case TransferValue.Structured structure ->
                    plan.object(structure.type()).orElseThrow().name().declared().toString();
            case TransferValue.Repeated repeated -> repeated.kind()
                    + entry.elementType().map(type -> " OF " + typeName(plan, type)).orElse("")
                    + " (" + repeated.values().size() + ")";
            case TransferValue.Reference reference -> {
                var target = reference.target();
                String label = (target instanceof TransferId ? "TID " : "OID ") + target.value();
                yield reference.targetBasket().map(basket -> label + " (BID " + basket.value() + ")").orElse(label);
            }
            case TransferGeometry.Coordinate ignored -> "COORD";
            case TransferGeometry.MultiCoordinate ignored -> "MULTICOORD";
            case TransferGeometry ignored -> entry.type().map(type -> typeName(plan, type)).orElse("Geometry");
        };
    }

    static boolean isMissing(Entry entry) {
        return entry.value().isEmpty() && entry.implicitParticipant().isEmpty();
    }

    private static String typeName(TransferPlan plan, TypeRef type) {
        var descriptor = plan.type(type).known().orElseThrow();
        return switch (descriptor) {
            case CoordinateType coordinate -> coordinate.multiCoordinate() ? "MULTICOORD" : "COORD";
            case GeometryType geometry -> geometry.geometryKind().name();
            case StructureValueType structure -> structure.target()
                    .map(id -> plan.object(new SymbolRef(plan.snapshotId(), id)).orElseThrow().name().declared().toString())
                    .orElse("ANYSTRUCTURE");
            default -> descriptor.kind().name();
        };
    }
}
