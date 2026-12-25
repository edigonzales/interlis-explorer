package guru.interlis.explorer;

import guru.interlis.explorer.DuckDbStore.StoredObject;
import guru.interlis.explorer.ExplorerQueries.Occurrence;
import guru.interlis.explorer.ObjectRelationships.Association;
import guru.interlis.model.CollectionKind;
import guru.interlis.model.CollectionType;
import guru.interlis.model.TypeRef;
import guru.interlis.model.query.TypeRelations;
import guru.interlis.transfer.AttributeSlot;
import guru.interlis.transfer.RoleSlot;
import guru.interlis.transfer.TransferPlan;
import guru.interlis.transfer.TransferSlot;
import guru.interlis.transfer.TransferValue;
import guru.interlis.transfer.TransferValue.Reference;
import guru.interlis.transfer.TransferValue.Repeated;
import guru.interlis.transfer.TransferValue.Structured;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.Supplier;

/** Immutable hierarchy for one stored object and its already loaded relationships. */
public final class ObjectInspection {
    /** An immutable node. Paths are unique within an inspection and stable when reloading
     * the same object in the same store. They consist of slash-separated steps, with a
     * parent path forming the prefix of its descendants. All accessors return nonnull results. */
    public static final class Entry {
        private final String path;
        private final String label;
        private final Occurrence occurrence;
        private final TransferSlot slot;
        private final TransferValue value;
        private final TypeRef type;
        private final TypeRef elementType;
        private final StoredObject implicitParticipant;
        private final Long target;
        private final Supplier<List<Entry>> children;

        private Entry(String path, String label, Occurrence occurrence, TransferSlot slot, TransferValue value,
                      TypeRef type, TypeRef elementType, StoredObject implicitParticipant, Long target,
                      Supplier<List<Entry>> children) {
            this.path = path;
            this.label = label;
            this.occurrence = occurrence;
            this.slot = slot;
            this.value = value;
            this.type = type;
            this.elementType = elementType;
            this.implicitParticipant = implicitParticipant;
            this.target = target;
            this.children = children;
        }

        public String path() { return path; }

        /** Short declared name, one-based LIST position, or empty label for a BAG element. */
        public String label() { return label; }

        /** Exact source and {@link Occurrence#valuePath()} when backed by a stored value.
         * Absent fields and implicit roles have no stored value. */
        public Optional<Occurrence> occurrence() { return Optional.ofNullable(occurrence); }

        /** Effective slot, including {@link RoleSlot} metadata for association ends. */
        public Optional<TransferSlot> slot() { return Optional.ofNullable(slot); }

        /** Original typed value, including undefined and malformed values. For a link entry this
         * is its structured payload, with the explicit role represented as a field for bare links. */
        public Optional<TransferValue> value() { return Optional.ofNullable(value); }

        /** Effective attribute or collection element type, in the inspection's plan snapshot. */
        public Optional<TypeRef> type() { return Optional.ofNullable(type); }

        /** Effective element type of a repeated attribute value, if known. */
        public Optional<TypeRef> elementType() { return Optional.ofNullable(elementType); }

        /** Already loaded carrier of an implicit embedded role, if this entry is such a role. */
        public Optional<StoredObject> implicitParticipant() { return Optional.ofNullable(implicitParticipant); }

        /** Unique identity match in the same store; this does not imply model compatibility. */
        public OptionalLong targetPosition() { return target == null ? OptionalLong.empty() : OptionalLong.of(target); }

        public boolean hasChildren() { return children != null; }

        /** Computes only this node's immediate children in an immutable, ordered list.
         * Repeated calls may return new entry instances. No store or target is read. */
        public List<Entry> children() { return children == null ? List.of() : children.get(); }
    }

    private final TransferPlan plan;
    private final TypeRelations types;
    private final List<Entry> attributes;
    private final List<Entry> links;
    private final boolean linksLimited;

    /**
     * Uses nonnull inputs from the same store and plan snapshot. No store is accessed.
     * The inspection and its entries remain usable after the store is closed.
     */
    public ObjectInspection(StoredObject selected, TransferPlan plan, ObjectRelationships relationships) {
        this.plan = Objects.requireNonNull(plan);
        types = new TypeRelations(plan.schema().semanticGraph());
        attributes = attributes(selected.object().data(), "", new Occurrence(selected.position(), ""),
                relationships.targets());
        var entries = new ArrayList<Entry>();
        for (var association : relationships.associations()) {
            entries.add(link(association, entries.size()));
        }
        links = List.copyOf(entries);
        linksLimited = relationships.limited();
    }

    /** Immutable root attribute entries in effective model order, including absent attributes. */
    public List<Entry> attributes() { return attributes; }

    /** Immutable link entries in the order returned by the relationship read. */
    public List<Entry> links() { return links; }

    /** Whether the relationship read truncated the link list, even if no link was loaded. */
    public boolean linksLimited() { return linksLimited; }

    /** Maps a stored occurrence to an entry path. Root attributes take precedence over their
     * copy in a selected standalone link. A bare embedded reference selects the link entry.
     * An unavailable occurrence (including a truncated link) returns empty. */
    public Optional<String> pathTo(Occurrence occurrence) {
        Objects.requireNonNull(occurrence);
        return find(attributes, occurrence).or(() -> find(links, occurrence));
    }

    private static Optional<String> find(List<Entry> entries, Occurrence occurrence) {
        for (var entry : entries) {
            var source = entry.occurrence;
            if (source == null || source.sourcePosition() != occurrence.sourcePosition()) {
                continue;
            }
            if (source.valuePath().equals(occurrence.valuePath())) {
                return Optional.of(entry.path());
            }
            if (occurrence.valuePath().startsWith(source.valuePath() + '/')) {
                var child = find(entry.children(), occurrence);
                if (child.isPresent()) {
                    return child;
                }
            }
        }
        return Optional.empty();
    }

    private List<Entry> attributes(Structured data, String path, Occurrence source, Map<Reference, Long> targets) {
        var entries = new ArrayList<Entry>();
        for (var slot : plan.object(data.type()).orElseThrow().slots()) {
            if (slot instanceof AttributeSlot attribute) {
                entries.add(member(data, path, source, attribute, targets));
            }
        }
        return List.copyOf(entries);
    }

    private Entry link(Association association, int index) {
        var occurrence = association.valuePath().map(path -> new Occurrence(association.source().position(), path))
                .orElse(null);
        String path = occurrence == null ? "links/unlocated/" + index
                : "links/" + occurrence.sourcePosition() + occurrence.valuePath();
        return new Entry(path, association.type().name().declared().last(), occurrence, null, association.data(),
                null, null, null, null, association.type().slots().isEmpty() ? null
                : () -> linkMembers(association, path, occurrence));
    }

    private List<Entry> linkMembers(Association association, String path, Occurrence occurrence) {
        var entries = new ArrayList<Entry>();
        for (var slot : association.type().slots()) {
            if (slot.equals(association.embeddedOwner())) {
                entries.add(new Entry(path + '/' + slot.name().declared(), slot.name().declared().last(),
                        null, slot, null, null, null, association.source(), association.source().position(), null));
            } else if (association.bareReference()) {
                entries.add(value(path + '/' + slot.name().declared(), slot.name().declared().last(),
                        occurrence, slot, null, association.data().value(slot.symbol()).orElse(null), association.targets()));
            } else {
                entries.add(member(association.data(), path, occurrence, slot, association.targets()));
            }
        }
        return List.copyOf(entries);
    }

    private Entry member(Structured data, String path, Occurrence source, TransferSlot slot, Map<Reference, Long> targets) {
        String step = slot.name().declared().toString();
        TypeRef type = slot instanceof AttributeSlot attribute ? attribute.effectiveType() : null;
        return value(path + '/' + step, slot.name().declared().last(), append(source, step),
                slot, type, data.value(slot.symbol()).orElse(null), targets);
    }

    private Entry value(String path, String label, Occurrence source, TransferSlot slot, TypeRef type, TransferValue value,
                        Map<Reference, Long> targets) {
        TypeRef elementType = value instanceof Repeated && type != null ? collectionElement(type) : null;
        Supplier<List<Entry>> children = switch (value) {
            case Structured data when plan.object(data.type()).orElseThrow().slots().stream()
                    .anyMatch(AttributeSlot.class::isInstance) -> () -> attributes(data, path, source, targets);
            case Repeated repeated when !repeated.values().isEmpty() ->
                    () -> elements(repeated, path, source, slot, elementType, targets);
            case null, default -> null;
        };
        return new Entry(path, label, value == null ? null : source, slot, value, type, elementType, null,
                value instanceof Reference reference ? targets.get(reference) : null, children);
    }

    private List<Entry> elements(Repeated repeated, String path, Occurrence source, TransferSlot slot,
                                 TypeRef elementType, Map<Reference, Long> targets) {
        var entries = new ArrayList<Entry>(repeated.values().size());
        for (int index = 0; index < repeated.values().size(); index++) {
            String step = Integer.toString(index);
            String label = repeated.kind() == CollectionKind.LIST ? Integer.toString(index + 1) : "";
            entries.add(value(path + '/' + step, label, append(source, step), slot, elementType,
                    repeated.values().get(index), targets));
        }
        return List.copyOf(entries);
    }

    private TypeRef collectionElement(TypeRef type) {
        var collection = (CollectionType) plan.type(type).known().orElseThrow();
        var element = new TypeRef(plan.snapshotId(), collection.elementType());
        return types.resolveAliases(element).known()
                .map(resolved -> new TypeRef(plan.snapshotId(), resolved.effectiveType())).orElse(element);
    }

    private static Occurrence append(Occurrence source, String step) {
        return source == null ? null : new Occurrence(source.sourcePosition(), source.valuePath() + '/' + step);
    }
}
