package guru.interlis.explorer;

import guru.interlis.explorer.projection.internal.StoreCodec;

import guru.interlis.explorer.DuckDbStore.StoredObject;
import guru.interlis.model.SymbolKind;
import guru.interlis.model.SymbolRef;
import guru.interlis.transfer.ObjectDescriptor;
import guru.interlis.transfer.RoleSlot;
import guru.interlis.transfer.TransferPlan;
import guru.interlis.transfer.TransferValue.Reference;
import guru.interlis.transfer.TransferValue.Structured;
import guru.interlis.transfer.TransferValue;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;

/** Immutable identity matches and link occurrences in transfer order. Targets are database-local positions.
 * A key match does not imply model compatibility. The limit concerns links, not the selected object's keys. */
public record ObjectRelationships(Map<Reference, Long> targets, List<Association> associations, boolean limited) {
    public ObjectRelationships {
        targets = Map.copyOf(targets);
        associations = List.copyOf(associations);
    }

    /** Original participant or link, effective association and its payload. The embedded owner is null
     * for a standalone link. Targets include all uniquely matched references on the source occurrence.
     * The stored value path is empty for a standalone link and absent for a caller-supplied link
     * with no known path. A bare reference is stored at the link path itself. */
    public record Association(StoredObject source, ObjectDescriptor type, Structured data,
                              RoleSlot embeddedOwner, Map<Reference, Long> targets,
                              Optional<String> valuePath, boolean bareReference) {
        public Association {
            targets = Map.copyOf(targets);
            Objects.requireNonNull(valuePath);
        }

        public Association(StoredObject source, ObjectDescriptor type, Structured data,
                           RoleSlot embeddedOwner, Map<Reference, Long> targets) {
            this(source, type, data, embeddedOwner, targets,
                    embeddedOwner == null ? Optional.of("") : Optional.empty(), false);
        }
    }

    static ObjectRelationships read(TransferPlan plan, StoreCodec codec, DuckDbStore store, StoredObject selected, int limit)
            throws SQLException {
        if (limit < 0) throw new IllegalArgumentException("Negative relationship limit");
        var selectedTargets = targets(store, selected.position());
        var sources = new TreeMap<Long, StoredObject>();
        sources.put(selected.position(), selected);
        var incoming = store.incomingRoleSources(selected.position(), limit == Integer.MAX_VALUE ? limit : limit + 1);
        for (var source : incoming) {
            sources.put(source.position(), source);
        }
        var associations = new ArrayList<Association>();
        for (var source : sources.values()) {
            boolean own = source.position() == selected.position();
            var targets = own ? selectedTargets : targets(store, source.position());
            for (var association : associations(plan, codec, source, targets)) {
                if (own || refersTo(association, selected.position())) {
                    if (associations.size() == limit) {
                        return new ObjectRelationships(selectedTargets, associations, true);
                    }
                    associations.add(association);
                }
            }
        }
        return new ObjectRelationships(selectedTargets, associations,
                incoming.size() > limit);
    }

    private static Map<Reference, Long> targets(DuckDbStore store, long source) throws SQLException {
        var result = new HashMap<Reference, Long>();
        for (var link : store.referencePositions(source)) {
            link.targetPosition().ifPresent(target -> result.put(link.reference(), target));
        }
        return Map.copyOf(result);
    }

    private static List<Association> associations(TransferPlan plan, StoreCodec codec, StoredObject source,
                                                  Map<Reference, Long> targets) {
        var data = source.object().data();
        var type = plan.object(data.type()).orElseThrow();
        if (type.kind() == SymbolKind.ASSOCIATION) {
            return List.of(new Association(source, type, data, null, targets));
        }

        var relations = new ArrayList<Association>();
        for (var field : data.values().entrySet()) {
            var declaration = plan.symbol(field.getKey()).known().orElseThrow();
            if (declaration.kind() != SymbolKind.ROLE) {
                continue;
            }
            var owner = new SymbolRef(plan.snapshotId(), declaration.owner().orElseThrow());
            addEmbedded(plan, source, targets, relations, owner, "/" + codec.slotName(field.getKey()), field.getValue());
        }
        return relations;
    }

    private static void addEmbedded(TransferPlan plan, StoredObject source, Map<Reference, Long> targets,
                                    List<Association> relations, SymbolRef owner, String path, TransferValue value) {
        if (value instanceof TransferValue.Repeated list) {
            for (int index = 0; index < list.values().size(); index++) {
                addEmbedded(plan, source, targets, relations, owner, path + '/' + index, list.values().get(index));
            }
        } else if (value instanceof Structured || value instanceof Reference || value instanceof TransferValue.InvalidReference) {
            var actual = value instanceof Structured payload ? payload.type() : owner;
            var placement = plan.embeddedAssociation(actual).orElseThrow();
            var data = value instanceof Structured payload ? payload
                    : new Structured(actual, Map.of(placement.opposite().symbol(), value));
            relations.add(new Association(source, placement.association(), data, placement.owner(), targets,
                    Optional.of(path), !(value instanceof Structured)));
        }
    }

    private static boolean refersTo(Association association, long target) {
        for (var slot : association.type().slots()) {
            if (slot instanceof RoleSlot && association.data().value(slot.symbol()).orElse(null) instanceof Reference reference
                    && Long.valueOf(target).equals(association.targets().get(reference))) {
                return true;
            }
        }
        return false;
    }
}
