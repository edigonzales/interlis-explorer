package guru.interlis.explorer;

import guru.interlis.execution.CancellationToken;
import guru.interlis.explorer.QueryCursor.Kind;
import guru.interlis.model.*;
import guru.interlis.transfer.AttributeSlot;
import guru.interlis.transfer.ObjectDescriptor;
import guru.interlis.transfer.TransferPlan;
import guru.interlis.transfer.TransferSlot;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Logical model listings. No data or physical table names are involved. */
final class IqlCatalog {
    record Column(String name, Kind kind) {}
    record Table(List<Column> columns, List<List<Object>> rows) {
        Table {
            columns = List.copyOf(columns);
            rows = List.copyOf(rows);
        }
    }

    private final IqlModel model;
    private final TransferPlan plan;
    private final int limit;
    private final CancellationToken cancellation;
    private final List<List<Object>> rows = new ArrayList<>();

    private final Map<SymbolId, String> names = new HashMap<>();
    private final IqlDiagnostics diagnostics;

    IqlCatalog(IqlModel model, String text, int limit, CancellationToken cancellation) {
        this.limit = limit;
        diagnostics = new IqlDiagnostics(model, text);
        this.model = model;
        this.plan = model.plan();
        this.cancellation = cancellation;
    }

    private static Column text(String name) { return new Column(name, Kind.TEXT); }
    private static Column number(String name) { return new Column(name, Kind.NUMBER); }
    private static Column flag(String name) { return new Column(name, Kind.BOOLEAN); }

    private void row(Object... cells) {
        cancellation.throwIfCancellationRequested();
        // One lookahead row lets QueryCursor distinguish an exact limit from truncation.
        if (rows.size() <= limit) rows.add(Collections.unmodifiableList(Arrays.asList(cells)));
    }

    IqlCatalogSql.Relation relation(IqlSyntax.Catalog command) {
        if (command.listing() == IqlSyntax.Listing.PROFILE) return profile(command.path());
        var table = describe(command);
        var base = IqlCatalogSql.relation(table, cancellation);
        return command.counts() ? IqlCatalogSql.classCounts(base, model) : base;
    }

    Table describe(IqlSyntax.Catalog command) {
        var columns = switch (command.listing()) {
            case PROFILE -> throw new IllegalStateException("Profiles require a data relation");
            case MODELS -> models();
            case TOPICS -> topics();
            case CLASSES -> objects(SymbolKind.CLASS);
            case STRUCTURES -> objects(SymbolKind.STRUCTURE);
            case ASSOCIATIONS -> objects(SymbolKind.ASSOCIATION);
            case VIEWS -> views();
            case DOMAINS -> domains();
            case DESCRIBE -> describePath(command.path());
            case RELATIONSHIPS -> relationships(command.path());
            case ENUM -> enumeration(command.path());
        };
        return new Table(columns, rows);
    }

    private IqlCatalogPath profileTarget(IqlSyntax.Path path) {
        if (path.segments().size() > path.qualification() + 1) {
            throw path.last().error("PROFILE accepts a class or one direct enumeration attribute");
        }
        var target = IqlCatalogPath.resolve(model, diagnostics, path);
        if (target.owner().kind() != SymbolKind.CLASS) throw path.first().error("PROFILE requires a class");
        if (target.member() != null && (!(target.member() instanceof IqlModel.Attribute attr)
                || !(attr.type() instanceof EnumerationType))) {
            throw path.last().error("Expected a direct enumeration attribute");
        }
        return target;
    }

    List<Column> columns(IqlSyntax.Catalog command) {
        if (command.listing() == IqlSyntax.Listing.PROFILE) {
            return profileTarget(command.path()).member() == null ? IqlProfiles.COLUMNS
                    : IqlCatalogSql.countColumns(enumerationColumns());
        }
        var fields = describe(command).columns();
        return command.counts() ? IqlCatalogSql.countColumns(fields) : fields;
    }

    private IqlCatalogSql.Relation profile(IqlSyntax.Path path) {
        var target = profileTarget(path);
        if (target.member() instanceof IqlModel.Attribute field) {
            var table = new Table(enumeration(path), rows);
            return IqlProfiles.enumeration(model, target.owner(), field, IqlCatalogSql.relation(table, cancellation));
        }
        var attributes = IqlModel.attributes(target.owner());
        for (var slot : attributes) {
            var attr = new IqlModel.Attribute(slot, model.type(slot));
            var element = model.elementType(attr);
            var unit = element instanceof NumericType n ? n.range().unit().map(this::qualified).orElse(null) : null;
            row(attr.name(), typeName(slot, attr.type(), targetName(attr)), unit);
        }
        var table = new Table(IqlProfiles.COLUMNS.subList(0, 3), rows);
        return IqlProfiles.attributes(model, target.owner(), attributes, IqlCatalogSql.relation(table, cancellation), cancellation);
    }

    private EnumerationType enumerationType(IqlSyntax.Path path) {
        String name = path.name();
        // Only an arrow begins an attribute path. Both Model.Domain and Topic.Domain have a dot.
        if (path.qualification() < path.segments().size()) return enumerationAttribute(path);
        var domains = model.enumerationDomains();
        var matches = model.resolve(domains, name, IqlModel.EnumDomain::name);
        if (matches.size() == 1) return matches.getFirst().type();
        throw diagnostics.enumerationDomain(path, matches, domains);
    }

    private EnumerationType enumerationAttribute(IqlSyntax.Path path) {
        var resolved = IqlCatalogPath.resolve(model, diagnostics, path);
        if (resolved.member() instanceof IqlModel.Attribute attr
                && model.elementType(attr) instanceof EnumerationType type) return type;
        throw path.last().error("SHOW ENUM requires an enumeration domain or attribute");
    }

    private List<Column> enumeration(IqlSyntax.Path path) {
        var type = enumerationType(path);
        int ordinal = 0;
        for (int i = 0; i < type.values().size() && rows.size() <= limit; i++) {
            String value = type.values().get(i).path();
            int first = value.indexOf('.');
            int last = value.lastIndexOf('.');
            int depth = 1;
            for (int j = first; j >= 0; j = value.indexOf('.', j + 1)) depth++;
            boolean selectable = IqlModel.selectable(type, i);
            row(value, depth, last < 0 ? null : value.substring(0, last), IqlModel.leaf(type, i),
                    selectable, selectable ? ++ordinal : null, value.substring(last + 1),
                    first < 0 ? value : value.substring(0, first), type.ordered(), type.circular());
        }
        return enumerationColumns();
    }

    private static List<Column> enumerationColumns() {
        return List.of(text("path"), number("depth"), text("parent"), flag("leaf"), flag("selectable"),
                number("ordinal"), text("name"), text("root"), flag("ordered"), flag("circular"));
    }

    private List<Column> describePath(IqlSyntax.Path path) {
        var resolved = IqlCatalogPath.resolve(model, diagnostics, path);
        var target = resolved.target(model);
        if (target == null) describeMember(resolved.owner(), resolved.member());
        else for (var member : model.members(target)) describeMember(target, member);
        return List.of(text("name"), text("kind"), text("type"), text("cardinality"), flag("mandatory"),
                text("unit"), text("target"), text("declared_in"), flag("inherited"), flag("ordered"), flag("navigable"));
    }

    String description(IqlModel.Member member) {
        var target = targetName(member);
        if (member instanceof IqlModel.Attribute attr) return typeName(attr.slot(), attr.type(), target);
        var end = ((IqlModel.Role) member).target().role();
        return "Role → " + targetType(target, end.targetRoots(), "ROLE") + " {" + cardinality(end.cardinality()) + "}";
    }

    private void describeMember(ObjectDescriptor owner, IqlModel.Member member) {
        TransferSlot slot = member.transferSlot();
        String target = targetName(member);
        boolean inherited = owner.kind() != SymbolKind.VIEW && slot.member().origin() == EffectiveMemberOrigin.INHERITED;
        if (member instanceof IqlModel.Role r && r.source() != null) {
            inherited |= !r.source().role().targetRoots().contains(owner.symbol().symbol());
        }
        var parts = slot.name().declared().segments();
        String declared = String.join(".", parts.subList(0, parts.size() - 1));
        if (member instanceof IqlModel.Attribute attr) {
            var attribute = attr.slot();
            var type = attr.type();
            var element = model.elementType(attr);
            String unit = element instanceof NumericType n ? n.range().unit().map(this::qualified).orElse(null) : null;
            boolean ordered = type instanceof CollectionType collection && collection.collectionKind() == CollectionKind.LIST;
            row(member.name(), "ATTRIBUTE", typeName(attribute, type, target), cardinality(attribute.cardinality()),
                    attribute.cardinality().lower().signum() > 0, unit, target, declared, inherited, ordered,
                    navigable(owner, member, target));
        } else {
            var role = (IqlModel.Role) member;
            var end = role.target().role();
            row(member.name(), "ROLE", targetType(target, end.targetRoots(), "ROLE"), cardinality(end.cardinality()),
                    end.cardinality().lower().signum() > 0, null, target, declared, inherited, end.ordered(),
                    navigable(owner, member, target));
        }
    }

    private List<Column> relationships(IqlSyntax.Path path) {
        var owner = IqlCatalogPath.resolve(model, diagnostics, path).target(model);
        if (owner == null) throw path.last().error("Expected an object or structure with relationships");
        for (var member : model.members(owner)) {
            if (member instanceof IqlModel.Role role) {
                var end = role.target().role();
                String target = targetName(role);
                var link = model.relationships.linkFor(owner, role);
                String access = link != null && model.relationships.links(owner, role.name()).size() == 1
                        ? "\\" + role.name() : null;
                row(role.name(), "ROLE", target, role.association().name().declared().toString(),
                        role.source() == null ? null : IqlModel.shortName(role.source()), cardinality(end.cardinality()),
                        role.multiple(), end.ordered(), plan.embeddedAssociation(role.association().symbol()).isPresent(),
                        end.external(), navigable(owner, role, target), access,
                        link == null ? null : model.relationships.qualifiedPath(owner, link),
                        link == null ? null : cardinality(link.cardinality()));
            } else if (member instanceof IqlModel.Attribute attr) {
                var collection = attr.type() instanceof CollectionType c ? c : null;
                if (!(model.elementType(attr) instanceof ReferenceType reference)) continue;
                String target = targetName(attr);
                row(attr.name(), "REFERENCE", target, null, null, cardinality(attr.slot().cardinality()),
                        collection != null, collection != null && collection.collectionKind() == CollectionKind.LIST,
                        null, reference.external(), navigable(owner, attr, target), null, null, null);
            }
        }
        return List.of(text("name"), text("kind"), text("target"), text("association"), text("source_role"),
                text("cardinality"), flag("multiple"), flag("ordered"), flag("embedded"), flag("external"), flag("navigable"),
                text("link_path"), text("qualified_link_path"), text("link_cardinality"));
    }

    private String targetName(IqlModel.Member member) {
        return model.elementTarget(member).map(t -> t.name().declared().toString()).orElse(null);
    }

    private boolean navigable(ObjectDescriptor owner, IqlModel.Member member, String target) {
        return target != null && model.member(owner, member.name()).isPresent();
    }

    private static String cardinality(Cardinality value) {
        if (value.upper() instanceof CardinalityUpper.Finite upper) {
            if (upper.value().equals(value.lower())) return value.lower().toString();
            return value.lower() + ".." + upper.value();
        }
        return value.lower() + "..*";
    }

    private String qualified(SymbolId id) {
        if (names.isEmpty()) {
            plan.schema().semanticGraph().qualifiedNames().forEach((name, ids) ->
                    ids.forEach(symbol -> names.put(symbol, name.toString())));
        }
        return names.computeIfAbsent(id, model::symbolName);
    }

    private String targetType(String common, List<SymbolId> roots, String wildcard) {
        if (common != null) return common;
        if (roots.isEmpty()) return wildcard;
        return String.join(" OR ", roots.stream().map(this::qualified).toList());
    }

    private String typeName(AttributeSlot slot, TypeDescriptor type, String target) {
        if (type instanceof EnumerationType && plan.type(slot.declaredType()).known().orElse(null)
                instanceof DomainReferenceType reference) return qualified(reference.targetDomain());
        return switch (type) {
            case CollectionType collection -> collection.collectionKind() + " OF "
                    + typeName(slot, model.type(collection.elementType()), target);
            case TextType text -> text.textKind().name()
                    + (text.maxLength().isPresent() ? "*" + text.maxLength().getAsInt() : "");
            case NumericType numeric -> {
                var range = numeric.range();
                String bounds = range.minimum().isPresent() && range.maximum().isPresent()
                        ? " " + range.minimum().get().lexeme() + ".." + range.maximum().get().lexeme() : "";
                yield "NUMERIC" + bounds + range.unit().map(u -> " [" + qualified(u) + "]").orElse("");
            }
            case GeometryType geometry -> geometry.geometryKind().name();
            case CoordinateType coord -> (coord.multiCoordinate() ? "MULTICOORD" : "COORD") + " " + coord.dimensions() + "D";
            case ReferenceType reference -> "REFERENCE TO " + targetType(target, reference.targetRoots(), "ANYCLASS");
            case StructureValueType structure -> targetType(target, structure.targetRoots(), "ANYSTRUCTURE");
            default -> type.kind().name();
        };
    }

    private List<Column> models() {
        for (var entry : plan.models()) {
            if (!model.includes(entry.name().declared())) continue;
            long classes = plan.objects().stream().filter(o -> o.kind() == SymbolKind.CLASS
                    && o.model().equals(entry.symbol())).count();
            row(entry.name().declared().toString(), entry.languageVersion().literal(), entry.modelVersion(),
                    plan.rootModels().contains(entry.symbol()), entry.topics().size(), classes);
        }
        return List.of(text("name"), text("language_version"), text("model_version"), flag("is_root"),
                number("topic_count"), number("class_count"));
    }

    private List<Column> topics() {
        for (var topic : plan.topics()) {
            var name = topic.name().declared();
            if (!model.includes(name)) continue;
            row(name.last(), name.segments().getFirst(), name.toString(), topic.abstractTopic(),
                    topic.baseTopic().flatMap(plan::topic).map(t -> t.name().declared().toString()).orElse(null));
        }
        return List.of(text("name"), text("model"), text("qualified_name"), flag("abstract"), text("base_topic"));
    }

    private List<Column> objects(SymbolKind kind) {
        for (var object : plan.objects()) {
            var name = object.name().declared();
            if (object.kind() != kind || !model.visible(name)) continue;
            var base = object.baseType().flatMap(plan::object).map(t -> t.name().declared().toString()).orElse(null);
            row(name.last(), name.segments().getFirst(), topic(name), name.toString(),
                    object.modifiers().contains(Modifier.ABSTRACT), base, IqlModel.attributes(object).size(),
                    object.transferable());
        }
        return List.of(text("name"), text("model"), text("topic"), text("qualified_name"),
                flag("abstract"), text(kind == SymbolKind.CLASS ? "base_class" : "base_type"),
                number("attribute_count"), flag("transferable"));
    }

    private static String topic(QualifiedName name) {
        return name.segments().size() == 3 ? name.segments().get(1) : null;
    }

    private List<Column> views() {
        for (var entry : model.declarations(ViewSymbol.class)) {
            var name = entry.name();
            if (!model.visible(name)) continue;
            var view = entry.symbol();
            var bound = model.bindView(name, view);
            String kind = switch (view.formation().orElse(null)) {
                case ViewSymbol.Projection ignored -> "PROJECTION";
                case ViewSymbol.Join ignored -> "JOIN";
                case ViewSymbol.Union ignored -> "UNION";
                case ViewSymbol.Aggregation ignored -> "AGGREGATION";
                case ViewSymbol.Inspection ignored -> "INSPECTION";
                case null -> null;
            };
            String base = null;
            if (view.formation().orElse(null) instanceof ViewSymbol.Projection projection) {
                var basis = (ViewSymbol.Base) plan.schema().semanticGraph().symbol(projection.base()).orElseThrow();
                base = plan.object(new SymbolRef(plan.snapshotId(), basis.target()))
                        .map(t -> t.name().declared().toString()).orElse(null);
            }
            row(name.last(), name.toString(), kind, base, bound.isPresent(),
                    bound.map(v -> v.shape().slots().size()).orElse(null));
        }
        return List.of(text("name"), text("qualified_name"), text("view_kind"), text("base_class"),
                flag("queryable"), number("attribute_count"));
    }

    private List<Column> domains() {
        for (var entry : model.declarations(DomainSymbol.class)) {
            var name = entry.name();
            if (!model.visible(name)) continue;
            var domain = entry.symbol();
            row(name.last(), name.segments().getFirst(), topic(name), name.toString(),
                    model.domainType(domain).kind().name(), domain.mandatory(), domain.generic());
        }
        return List.of(text("name"), text("model"), text("topic"), text("qualified_name"), text("type"),
                flag("mandatory"), flag("generic"));
    }
}
