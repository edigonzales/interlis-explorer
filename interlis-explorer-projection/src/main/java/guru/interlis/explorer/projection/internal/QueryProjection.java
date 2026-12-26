package guru.interlis.explorer.projection.internal;

import guru.interlis.execution.CancellationToken;
import guru.interlis.model.*;
import guru.interlis.transfer.*;
import guru.interlis.transfer.TransferValue.*;
import java.util.List;

/** Shared derivation of role occurrences and WKB for both storage adapters. */
public abstract class QueryProjection<E extends Exception> extends ValueProjection<E> {
    private long associationId;

    protected QueryProjection(TransferPlan plan, StoreCodec codec, CancellationToken cancellation) {
        super(plan, codec, cancellation);
    }

    protected abstract void writeAssociation(long id, String type, long object, String path, String fields) throws E;
    protected abstract void writeRole(long id, String slot, Long target, String path, String order,
                                      String key, boolean invalid, String malformed) throws E;
    protected abstract void writeGeometry(long object, String path, String crs, byte[] wkb, String error) throws E;

    @Override protected void embeddedAssociation(long object, String path, SymbolRef slot, TransferValue value) throws E {
        var declaration = plan.symbol(slot).known().orElseThrow();
        var declared = plan.object(new SymbolRef(plan.snapshotId(), declaration.owner().orElseThrow())).orElseThrow();
        if (value instanceof Structured data) {
            var actual = plan.object(data.type()).orElseThrow();
            if (actual.kind() == SymbolKind.ASSOCIATION) {
                association(object, path, actual, data, plan.embeddedAssociation(actual.symbol()).orElseThrow().owner(), null);
            }
        } else if (value instanceof Reference || value instanceof InvalidReference) {
            association(object, path, declared, null, plan.embeddedAssociation(declared.symbol()).orElseThrow().owner(), value);
        } else if (value instanceof Repeated repeated) {
            for (int index = 0; index < repeated.values().size(); index++) {
                embeddedAssociation(object, path + '/' + index, slot, repeated.values().get(index));
            }
        }
    }

    @Override protected void association(long object, String path, ObjectDescriptor type, Structured data,
                             RoleSlot embeddedOwner, TransferValue bareReference) throws E {
        long id = ++associationId;
        String fields = data == null ? "{}" : codec.fields(data).toString();
        writeAssociation(id, type.name().declared().toString(), object, path, fields);
        var ends = roles(type);
        for (var end : ends) {
            String slot = codec.slotName(end.symbol());
            if (end.equals(embeddedOwner)) {
                role(id, slot, object, null, null);
            } else if (bareReference != null) {
                role(id, slot, null, path, bareReference);
            } else if (data != null) {
                String fieldPath = path + '/' + slot;
                addExplicitRoles(id, slot, fieldPath, data.value(end.symbol()).orElse(null));
            }
        }
    }

    private void addExplicitRoles(long association, String slot, String path, TransferValue value) throws E {
        if (value instanceof Reference || value instanceof InvalidReference) {
            role(association, slot, null, path, value);
        } else if (value instanceof Repeated repeated) {
            for (int index = 0; index < repeated.values().size(); index++) {
                addExplicitRoles(association, slot, path + '/' + index, repeated.values().get(index));
            }
        }
    }

    private static List<RoleSlot> roles(ObjectDescriptor association) {
        return association.slots().stream().filter(RoleSlot.class::isInstance).map(RoleSlot.class::cast).toList();
    }

    private void role(long id, String slot, Long implicitTarget, String referencePath, TransferValue value)
            throws E {
        Reference ref = value instanceof Reference r ? r : null;
        writeRole(id, slot, implicitTarget, referencePath,
                ref == null ? null : ref.orderPosition().map(Object::toString).orElse(null),
                ref == null ? null : ref.target().value(),
                value instanceof Malformed || ref != null && ref.invalidOrderPosition().isPresent(),
                value instanceof InvalidReference ? codec.value(value).toString() : null);
    }

    @Override protected void invalidGeometry(long object, String path) throws E {
        writeGeometry(object, path, null, null, "Malformed geometry");
    }

    @Override protected void geometry(long object, String path, TypeRef type, TransferGeometry value) throws E {
        var coordinates = coordinates(type, null);
        byte[] wkb = null;
        String failure = null;
        try {
            wkb = GeometryProjection.encode(value, coordinates.tolerance());
        } catch (IllegalArgumentException exception) {
            failure = java.util.Objects.requireNonNullElse(exception.getMessage(), "Geometry projection failed");
        }
        writeGeometry(object, path, coordinates.crs(), wkb, failure);
    }

    private record Coordinates(String crs, double tolerance) {}

    private Coordinates coordinates(TypeRef type, String crs) {
        var descriptor = type == null ? null : plan.type(type).known().orElse(null);
        if (descriptor instanceof DomainReferenceType reference) {
            return coordinates(domain(reference.targetDomain()), crs);
        }
        if (descriptor instanceof GeometryType geometry && geometry.vertexDomain().isPresent()) {
            return coordinates(domain(geometry.vertexDomain().orElseThrow()), crs);
        }
        if (descriptor instanceof CoordinateType coordinate) {
            String resolved = crs == null ? normalizedCrs(coordinate.referenceSystem().orElse(null)) : crs;
            double tolerance = coordinate.axes().getFirst().minimum().map(bound -> {
                var precision = bound.precision();
                int places = precision.fractionalDigits() - precision.exponent();
                return places <= 0 ? 0.5 : Math.pow(10, -places);
            }).orElse(0.001);
            return new Coordinates(resolved, tolerance);
        }
        return new Coordinates(crs, 0.001);
    }

    private Coordinates coordinates(DomainSymbol domain, String crs) {
        if (domain == null) {
            return new Coordinates(crs, 0.001);
        }
        String effectiveCrs = crs;
        if (effectiveCrs == null) {
            for (var candidate = domain; candidate != null && effectiveCrs == null;
                 candidate = candidate.baseDomain().map(this::domain).orElse(null)) {
                var meta = candidate.header().metaAttributes().values().get("CRS");
                if (meta != null) {
                    effectiveCrs = normalizedCrs(meta.text());
                }
            }
        }
        return coordinates(ref(domain.typeId()), effectiveCrs);
    }

    private static String normalizedCrs(String value) {
        if (value == null) {
            return null;
        }
        String crs = value.strip().toUpperCase(java.util.Locale.ROOT);
        return crs.matches("EPSG:[0-9]+") ? crs : null;
    }

}
