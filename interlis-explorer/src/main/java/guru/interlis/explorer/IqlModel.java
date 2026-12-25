package guru.interlis.explorer;

import guru.interlis.model.Cardinality;
import guru.interlis.model.CardinalityUpper;
import guru.interlis.model.CollectionType;
import guru.interlis.model.ComparisonOperator;
import guru.interlis.model.DomainReferenceType;
import guru.interlis.model.DomainSymbol;
import guru.interlis.model.EnumerationType;
import guru.interlis.model.GeometryType;
import guru.interlis.model.CoordinateType;
import guru.interlis.model.NumericType;
import guru.interlis.model.PathIndex;
import guru.interlis.model.Origin;
import guru.interlis.model.QualifiedName;
import guru.interlis.model.ReferenceType;
import guru.interlis.model.RelationDecision;
import guru.interlis.model.StructureValueType;
import guru.interlis.model.Symbol;
import guru.interlis.model.SymbolId;
import guru.interlis.model.SymbolKind;
import guru.interlis.model.SymbolRef;
import guru.interlis.model.TypeDescriptor;
import guru.interlis.model.TypeId;
import guru.interlis.model.TypeRef;
import guru.interlis.model.UnitSymbol;
import guru.interlis.model.ViewSymbol;
import guru.interlis.model.query.TypeRelations;
import guru.interlis.transfer.AttributeSlot;
import guru.interlis.transfer.ObjectDescriptor;
import guru.interlis.transfer.RoleSlot;
import guru.interlis.transfer.TransferPlan;
import guru.interlis.transfer.TransferSlot;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

final class IqlModel {
    record Role(ObjectDescriptor association, RoleSlot source, RoleSlot target, Cardinality cardinality, boolean link) implements Member {
        static Role endpoint(ObjectDescriptor association, RoleSlot slot) {
            return new Role(association, null, slot, Cardinality.of(0, 1), false);
        }

        boolean ordered() { return target != null && target.role().ordered(); }

        boolean multiple() {
            return !(cardinality.upper() instanceof CardinalityUpper.Finite finite)
                    || finite.value().compareTo(BigInteger.ONE) > 0;
        }

        boolean many() {
            return multiple() || source == null && (!(target.role().cardinality().upper() instanceof CardinalityUpper.Finite finite)
                    || finite.value().compareTo(BigInteger.ONE) > 0);
        }
    }

    sealed interface Step permits Member, Parent {}
    enum Parent implements Step { INSTANCE }

    sealed interface Member extends Step permits Attribute, Role {
        default TransferSlot transferSlot() {
            if (this instanceof Attribute a) return a.slot();
            var role = (Role) this;
            return role.target() == null ? role.source() : role.target();
        }

        default String name() { return shortName(transferSlot()); }
    }
    record Attribute(AttributeSlot slot, TypeDescriptor type) implements Member {}

    List<Member> members(ObjectDescriptor owner) {
        var result = new ArrayList<Member>();
        for (var slot : owner.slots()) {
            if (slot instanceof AttributeSlot a && !a.attribute().transientAttribute()) {
                result.add(new Attribute(a, type(a)));
            } else if (slot instanceof RoleSlot r) {
                result.add(Role.endpoint(owner, r));
            }
        }
        if (owner.kind() == SymbolKind.CLASS) result.addAll(roles(owner));
        return result;
    }

    Optional<ObjectDescriptor> elementTarget(Member member) {
        if (member instanceof Role role && role.multiple()) return collectionTarget(role);
        if (member instanceof Attribute a && a.type() instanceof CollectionType collection) {
            return target(type(collection.elementType()));
        }
        return target(member);
    }

    boolean booleanFilter(Member member, String name) {
        if (member == null || !(member instanceof Role role && role.multiple()
                || member instanceof Attribute a && a.type() instanceof CollectionType)) return false;
        return elementTarget(member).flatMap(t -> attribute(t, name))
                .map(a -> type(a) instanceof guru.interlis.model.BooleanType).orElse(false);
    }

    Optional<Member> member(ObjectDescriptor owner, String name) {
        if (name.startsWith("\\")) {
            var links = relationships.links(owner, name.substring(1));
            return links.size() == 1 ? Optional.of(links.getFirst()) : Optional.empty();
        }
        var attribute = attribute(owner, name);
        var roles = roles(owner).stream().filter(role -> shortName(role.target()).equals(name)).toList();
        if (attribute.isPresent() && roles.isEmpty()) {
            var slot = attribute.orElseThrow();
            return Optional.of(new Attribute(slot, type(slot)));
        }
        return roles.size() == 1 && attribute.isEmpty() ? Optional.of(roles.getFirst()) : Optional.empty();
    }

    Optional<ObjectDescriptor> collectionTarget(Role role) {
        return role.multiple() ? roleTarget(role) : Optional.empty();
    }

    Optional<ObjectDescriptor> roleTarget(Role role) {
        return role.link() ? Optional.of(role.association()) : commonTarget(role.target().role().targetRoots());
    }

    Optional<ObjectDescriptor> target(Member member) {
        return switch (member) {
            case Attribute a -> target(a.type());
            case Role r -> r.multiple() ? Optional.empty() : roleTarget(r);
        };
    }

    private final TransferPlan plan;
    private final TypeRelations types;
    final IqlRelationships relationships;
    private final Map<SymbolRef, Optional<IqlView>> views = new HashMap<>();
    private final List<QualifiedName> unsupported = new ArrayList<>();

    IqlView view(ObjectDescriptor type) {
        return type.kind() == SymbolKind.VIEW ? views.get(type.symbol()).orElseThrow() : null;
    }

    ObjectDescriptor base(ObjectDescriptor type) {
        return type.kind() == SymbolKind.VIEW ? view(type).base() : type;
    }

    boolean unsupportedView(String name) {
        return unsupported.stream().anyMatch(v -> candidate(v, name));
    }

    private final List<String> context;

    IqlModel(TransferPlan plan, IqlSyntax.Path using) {
        this.plan = plan;
        context = using == null ? List.of() : using.segments().stream().map(IqlSyntax.Token::text).toList();
        types = new TypeRelations(plan.schema().semanticGraph());
        relationships = new IqlRelationships(this);
    }

    List<String> modelNames() {
        return plan.models().stream().map(t -> t.name().declared().toString()).toList();
    }

    List<String> topicNames(String model) {
        return plan.topics().stream().map(t -> t.name().declared())
                .filter(n -> n.segments().getFirst().equals(model)).map(QualifiedName::last).toList();
    }

    void requireContext(IqlSyntax.Path using, String text) {
        var models = modelNames();
        if (!models.contains(context.getFirst())) {
            throw IqlDiagnostics.unknownContext(text, using.first(), "model", models);
        }
        if (context.size() == 2) {
            var topics = topicNames(context.getFirst());
            if (!topics.contains(context.getLast())) {
                throw IqlDiagnostics.unknownContext(text, using.last(), "topic in " + context.getFirst(), topics);
            }
        }
    }

    // Use the declaration, including for views whose execution descriptor belongs to the base class.
    TransferPlan plan() { return plan; }

    boolean includes(QualifiedName name) {
        var parts = name.segments();
        int length = Math.min(context.size(), parts.size());
        return context.subList(0, length).equals(parts.subList(0, length));
    }

    boolean visible(QualifiedName name) {
        var parts = name.segments();
        return parts.size() > context.size() && includes(name);
    }

    static List<AttributeSlot> attributes(ObjectDescriptor owner) {
        return owner.slots().stream().filter(AttributeSlot.class::isInstance).map(AttributeSlot.class::cast)
                .filter(slot -> !slot.attribute().transientAttribute()).toList();
    }

    String symbolName(SymbolId id) {
        return plan.schema().semanticGraph().symbol(id).map(s -> s.bindingName().orElse(s.name().value()))
                .orElse("unknown");
    }

    record Declaration<T extends Symbol>(QualifiedName name, T symbol) {}

    <T extends Symbol> List<Declaration<T>> declarations(Class<T> kind) {
        var result = new ArrayList<Declaration<T>>();
        var graph = plan.schema().semanticGraph();
        var names = new java.util.HashSet<>(modelNames());
        graph.qualifiedNames().forEach((name, ids) -> {
            if (!names.contains(name.segments().getFirst())) return;
            for (var id : ids) {
                var symbol = graph.symbol(id).orElseThrow();
                if (kind.isInstance(symbol)) result.add(new Declaration<>(name, kind.cast(symbol)));
            }
        });
        result.sort(java.util.Comparator.comparing(d -> d.name().toString()));
        return List.copyOf(result);
    }

    TypeDescriptor domainType(DomainSymbol domain) {
        return type(plan.schema().queries().effectiveType(ref(domain.id())).known().orElseThrow().effectiveType());
    }

    record EnumDomain(QualifiedName name, EnumerationType type) {}

    List<EnumDomain> enumerationDomains() {
        var result = new ArrayList<EnumDomain>();
        for (var entry : declarations(DomainSymbol.class)) {
            if (domainType(entry.symbol()) instanceof EnumerationType type) {
                result.add(new EnumDomain(entry.name(), type));
            }
        }
        return result;
    }

    TypeDescriptor elementType(Attribute attribute) {
        return attribute.type() instanceof CollectionType c ? type(c.elementType()) : attribute.type();
    }

    List<ObjectDescriptor> describable(String name) {
        return sources(name, true);
    }

    List<ObjectDescriptor> classValues(String name) {
        return resolve(plan.objects().stream()
                .filter(type -> type.kind() == SymbolKind.CLASS || type.kind() == SymbolKind.STRUCTURE).toList(),
                name, type -> type.name().declared());
    }

    List<ObjectDescriptor> sources() { return matchingSources(null); }

    // An explicit topic supplies its own segment, even under USING Model.OtherTopic.
    String topicRelative(QualifiedName name) {
        var parts = name.segments();
        if (parts.size() != 3 || !context.isEmpty() && !context.getFirst().equals(parts.getFirst())) return null;
        return parts.get(1) + "." + parts.getLast();
    }

    private boolean candidate(QualifiedName name, String requested) {
        if (requested == null) return true;
        if (requested.indexOf('.') < 0) return name.last().equals(requested) && visible(name);
        return requested.endsWith(name.last())
                && (requested.equals(name.toString()) || requested.equals(topicRelative(name)));
    }

    // Rank across the entire admissible namespace. A model-level structure can
    // shadow the topic-relative name of a class in DESCRIBE but not in FROM.
    <T> List<T> resolve(List<T> declarations, String requested, Function<T, QualifiedName> name) {
        if (requested == null) return declarations;
        var matches = declarations.stream().filter(t -> candidate(name.apply(t), requested)).toList();
        if (matches.size() < 2 || requested.indexOf('.') < 0) return matches;
        var exact = matches.stream().filter(t -> name.apply(t).toString().equals(requested)).toList();
        return exact.isEmpty() ? matches : exact;
    }

    private java.util.stream.Stream<ObjectDescriptor> objects() {
        return plan.objects().stream().filter(type -> type.topic().isPresent()
                && (type.kind() == SymbolKind.CLASS || type.kind() == SymbolKind.ASSOCIATION));
    }

    List<ObjectDescriptor> matchingSources(String requested) {
        return sources(requested, false);
    }

    // Resolving one class must not bind every view in a large model closure.
    private List<ObjectDescriptor> sources(String requested, boolean structures) {
        var result = new ArrayList<ObjectDescriptor>();
        objects().filter(type -> candidate(type.name().declared(), requested)).forEach(result::add);
        var graph = plan.schema().semanticGraph();
        graph.qualifiedNames().forEach((name, ids) -> {
            if (!candidate(name, requested)) return;
            for (var id : ids) {
                if (!(graph.symbol(id).orElseThrow() instanceof ViewSymbol view)) continue;
                var bound = bindView(name, view);
                bound.ifPresent(v -> result.add(v.shape()));
            }
        });
        if (structures) {
            for (var object : plan.objects()) {
                if (object.kind() == SymbolKind.STRUCTURE) result.add(object);
            }
        }
        return resolve(List.copyOf(result), requested, type -> type.name().declared());
    }

    Optional<IqlView> bindView(QualifiedName name, ViewSymbol view) {
        return views.computeIfAbsent(ref(view.id()), key -> {
            var descriptor = IqlView.bind(plan, this, name, view);
            if (descriptor.isEmpty()) unsupported.add(name);
            return descriptor;
        });
    }

    List<ObjectDescriptor> relatedSources(ObjectDescriptor type) {
        var owner = type == null ? null : base(type);
        return objects().filter(candidate -> owner == null || derives(candidate, owner.symbol())
                || derives(owner, candidate.symbol())).toList();
    }

    static boolean selectable(EnumerationType type, int index) {
        return type.treeValues() || leaf(type, index);
    }

    static boolean leaf(EnumerationType type, int index) {
        var values = type.values();
        return index + 1 == values.size()
                || !values.get(index + 1).path().startsWith(values.get(index).path() + ".");
    }

    static boolean validEnumerationValue(EnumerationType type, String name) {
        for (int i = 0; i < type.values().size(); i++) {
            if (type.values().get(i).path().equals(name)) return selectable(type, i);
        }
        return false;
    }

    // The effective enumeration is in preorder. A branch is followed immediately
    // by its first child, even when that child was added by a domain extension.
    static List<String> branchValues(EnumerationType type, String node) {
        var result = new ArrayList<String>();
        var values = type.values();
        for (int i = 0; i < values.size(); i++) {
            var path = values.get(i).path();
            if (!path.equals(node) && !path.startsWith(node + ".")) continue;
            if (selectable(type, i)) {
                result.add(path);
            }
        }
        return List.copyOf(result);
    }

    List<ObjectDescriptor> descendants(ObjectDescriptor base) {
        return plan.objects().stream().filter(type -> derives(type, base.symbol())).toList();
    }

    boolean derives(ObjectDescriptor type, SymbolRef base) {
        while (type != null) {
            if (type.symbol().equals(base)) return true;
            type = type.baseType().flatMap(plan::object).orElse(null);
        }
        return false;
    }

    Optional<AttributeSlot> attribute(ObjectDescriptor owner, String name) {
        return owner.slots().stream().filter(AttributeSlot.class::isInstance).map(AttributeSlot.class::cast)
                .filter(slot -> !slot.attribute().transientAttribute() && shortName(slot).equals(name)).findFirst();
    }

    List<Role> roles(ObjectDescriptor owner) {
        return relationships.roles(owner);
    }

    List<RoleSlot> roleSlots(ObjectDescriptor association) {
        return association.slots().stream().filter(RoleSlot.class::isInstance).map(RoleSlot.class::cast).toList();
    }

    Optional<ObjectDescriptor> commonTarget(List<SymbolId> roots) {
        if (roots.isEmpty()) return Optional.empty();
        List<ObjectDescriptor> types = roots.stream().map(this::ref).map(plan::object).flatMap(Optional::stream).toList();
        if (types.size() != roots.size()) return Optional.empty();
        ObjectDescriptor base = types.getFirst();
        while (base != null) {
            SymbolRef candidate = base.symbol();
            if (types.stream().allMatch(type -> derives(type, candidate))) return Optional.of(base);
            base = base.baseType().flatMap(plan::object).orElse(null);
        }
        return Optional.empty();
    }

    List<ObjectDescriptor> allowedTargets(List<SymbolId> roots) {
        return plan.objects().stream().filter(type -> roots.stream().anyMatch(root -> derives(type, ref(root)))).toList();
    }

    Optional<ObjectDescriptor> target(TypeDescriptor type) {
        return switch (type) {
            case StructureValueType structure -> commonTarget(structure.targetRoots());
            case ReferenceType reference -> commonTarget(reference.targetRoots());
            default -> Optional.empty();
        };
    }

    TypeDescriptor type(TypeId typeId) {
        return type(plan.type(new TypeRef(plan.snapshotId(), typeId)).known().orElseThrow());
    }

    TypeDescriptor type(AttributeSlot attribute) {
        return type(plan.type(attribute.effectiveType()).known().orElseThrow());
    }

    static boolean isSurface(TypeDescriptor type) {
        return type instanceof GeometryType geometry && switch (geometry.geometryKind()) {
            case AREA, SURFACE, MULTIAREA, MULTISURFACE -> true;
            case POLYLINE, MULTIPOLYLINE -> false;
        };
    }

    String coordinateSystem(Attribute attribute, CoordinateType coordinate) {
        var declared = plan.type(attribute.slot().declaredType()).known().orElse(null);
        if (declared instanceof DomainReferenceType reference) {
            var graph = plan.schema().semanticGraph();
            var symbol = graph.symbol(reference.targetDomain()).orElse(null);
            while (symbol instanceof DomainSymbol domain) {
                var meta = domain.header().metaAttributes().values().get("CRS");
                if (meta != null) return meta.text().strip().toUpperCase(java.util.Locale.ROOT);
                symbol = domain.baseDomain().flatMap(graph::symbol).orElse(null);
            }
        }
        return coordinate.referenceSystem().orElse(null);
    }

    static NumericType axis(CoordinateType coordinate, PathIndex index, IqlSyntax.Token token) {
        var position = index.position().orElse(java.math.BigInteger.ZERO);
        if (coordinate.multiCoordinate() || position.signum() <= 0 || position.bitLength() > 2
                || position.intValue() > coordinate.dimensions()) {
            throw token.error("Expected a single COORD and a numeric axis from 1 to " + coordinate.dimensions());
        }
        return new NumericType(new TypeId(coordinate.id().value() + "[" + position + "]"),
                coordinate.origin(), coordinate.axes().get(position.intValue() - 1));
    }

    Map<String, SymbolId> units() {
        var result = new java.util.TreeMap<String, SymbolId>();
        var graph = plan.schema().semanticGraph();
        graph.qualifiedNames().forEach((name, ids) -> {
            for (var id : ids) {
                if (graph.symbol(id).orElseThrow() instanceof UnitSymbol unit) {
                    var parts = name.segments();
                    var shortName = unit.bindingName().orElse(parts.getLast());
                    var prefix = String.join(".", parts.subList(0, parts.size() - 1));
                    result.put(prefix + "." + shortName, id);
                }
            }
        });
        for (var symbol : graph.symbols()) {
            if (symbol instanceof UnitSymbol && symbol.origin() instanceof Origin.PredefinedOrigin builtin) {
                result.put(builtin.key(), symbol.id());
            }
        }
        return result;
    }

    boolean preferredUnit(QualifiedName name) {
        return !context.isEmpty() && name.segments().size() == 2 && name.segments().getFirst().equals(context.getFirst());
    }

    SymbolId unit(IqlSyntax.Path path) {
        var units = units();
        String name = path.name();
        if (units.containsKey(name)) return units.get(name);
        if (path.segments().size() == 2) {
            var matches = units.entrySet().stream()
                    .filter(e -> name.equals(topicRelative(new QualifiedName(List.of(e.getKey().split("[.]"))))))
                    .map(Map.Entry::getValue).distinct().toList();
            if (matches.size() == 1) return matches.getFirst();
            if (!matches.isEmpty()) throw path.last().error("Ambiguous unit " + name);
        }
        if (path.segments().size() == 1) {
            var local = contextUnit(units, name);
            if (local != null) return local;
            var matches = units.entrySet().stream().filter(e -> e.getKey().endsWith("." + name))
                    .map(Map.Entry::getValue).distinct().toList();
            if (matches.size() == 1) return matches.getFirst();
            if (!matches.isEmpty()) throw path.last().error("Ambiguous unit " + name);
        }
        throw path.last().error("Unknown unit " + name);
    }

    SymbolId contextUnit(Map<String, SymbolId> units, String name) {
        return context.isEmpty() ? null : units.get(context.getFirst() + "." + name);
    }

    boolean metricUnit(SymbolId id, boolean area) {
        var symbol = plan.schema().semanticGraph().symbol(id).orElseThrow();
        if (!area) return symbol.origin() instanceof Origin.PredefinedOrigin builtin
                && builtin.key().equals("INTERLIS.m");
        return symbol instanceof UnitSymbol unit && unit.components().size() == 2
                && unit.components().stream().allMatch(c -> c.operator() == UnitSymbol.Operator.MULTIPLY
                        && metricUnit(c.unit(), false));
    }

    EnumerationType ordering(EnumerationType left, EnumerationType right, IqlSyntax.Token operator) {
        if (!left.ordered() || !right.ordered() || left.circular() || right.circular()
                || types.areComparable(new TypeRef(plan.snapshotId(), left.id()),
                        new TypeRef(plan.snapshotId(), right.id()), ComparisonOperator.ORDERING)
                    .known().filter(r -> r.decision() == RelationDecision.ALLOWED).isEmpty()) {
            throw operator.error("Ordering requires related ORDERED, non-circular enumerations");
        }
        var larger = left.values().size() >= right.values().size() ? left : right;
        var smaller = larger == left ? right : left;
        int i = 0;
        for (var node : larger.values()) {
            if (i < smaller.values().size() && node.path().equals(smaller.values().get(i).path())) i++;
        }
        if (i != smaller.values().size()) throw operator.error("No common effective enumeration order");
        return larger;
    }

    boolean relatedEnumTrees(EnumerationType left, EnumerationType right) {
        return relatedEnumerations(enumDomain(left), enumDomain(right));
    }

    private EnumerationType enumDomain(EnumerationType type) {
        if (!type.treeValues()) return type;
        return (EnumerationType) plan.type(new TypeRef(plan.snapshotId(), type.baseType().orElseThrow()))
                .known().orElseThrow();
    }

    boolean relatedEnumerations(EnumerationType left, EnumerationType right) {
        return types.areComparable(new TypeRef(plan.snapshotId(), left.id()),
                        new TypeRef(plan.snapshotId(), right.id()), ComparisonOperator.EQUALITY)
                .known().filter(relation -> relation.decision() == RelationDecision.ALLOWED).isPresent();
    }

    boolean hasDeclaredUnitConversion(SymbolId left, SymbolId right) {
        return types.compareUnits(ref(left), ref(right)).known()
                .filter(relation -> relation.decision() == RelationDecision.ALLOWED).isPresent();
    }

    private TypeDescriptor type(TypeDescriptor type) {
        while (type instanceof DomainReferenceType reference) {
            var effective = plan.schema().queries().effectiveType(ref(reference.targetDomain())).known().orElseThrow();
            type = plan.type(new TypeRef(plan.snapshotId(), effective.effectiveType())).known().orElseThrow();
        }
        return type;
    }

    private SymbolRef ref(SymbolId symbol) { return new SymbolRef(plan.snapshotId(), symbol); }

    static String shortName(TransferSlot slot) { return slot.name().declared().segments().getLast(); }
}
