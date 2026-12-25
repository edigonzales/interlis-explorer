package guru.interlis.explorer;

import guru.interlis.model.CoordinateType;
import guru.interlis.model.CollectionType;
import guru.interlis.model.PathIndex;
import guru.interlis.model.ReferenceType;
import guru.interlis.model.StructureValueType;
import guru.interlis.model.SymbolKind;
import guru.interlis.model.TypeDescriptor;
import guru.interlis.transfer.ObjectDescriptor;
import guru.interlis.transfer.RoleSlot;
import guru.interlis.transfer.TransferSlot;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

import static guru.interlis.explorer.IqlModel.shortName;
import static guru.interlis.explorer.IqlSql.*;

final class IqlPaths {
    private final IqlSql sql;

    IqlPaths(IqlSql sql) { this.sql = sql; }

    Identity identity(Scope scope, IqlSyntax.Path path) {
        return identity(scope, resolve(scope, path));
    }

    // Positions and link IDs are independent namespaces. A missing key must
    // stay unknown even when comparing a class with an association.
    record ComparisonKey(String id, String link) {
        String compare(String operator, ComparisonKey other) {
            if (link.equals(other.link)) return "(" + id + " " + operator + " " + other.id + ")";
            String equality = "(" + link + " = " + other.link + " AND " + id + " = " + other.id + ")";
            return "(CASE WHEN " + id + " IS NULL OR " + other.id + " IS NULL THEN NULL ELSE "
                    + (operator.equals("=") ? "" : "NOT ") + equality + " END)";
        }
    }

    ComparisonKey comparisonKey(Scope scope, IqlSyntax.Path path) {
        Binding binding = resolve(scope, path);
        String valid = null;
        if (binding instanceof Value field) {
            if (field.role() != null && !field.role().link()) {
                valid = "NOT " + endpoint(scope, field) + ".invalid";
            } else if (field.type() instanceof ReferenceType) {
                valid = sql.projectionTable(scope, field, scope.projectedStates, "value_state") + ".state IS NULL";
            }
        }
        ComparisonKey key = occurrenceKey(scope, binding);
        if (valid == null) return key;
        return new ComparisonKey("CASE WHEN " + valid + " THEN " + key.id() + " END", key.link());
    }

    private ComparisonKey occurrenceKey(Scope scope, Binding binding) {
        if (binding instanceof Value field && (field.role() == null
                ? sql.model.target(field.type()) : sql.model.roleTarget(field.role())).isEmpty()) {
            // ANYCLASS can also resolve to an independently identifiable association.
            String table = identity(scope, field).objectTable();
            String link = standaloneLink(scope, table);
            return new ComparisonKey("coalesce(" + link + ", " + table + ".position)", "(" + link + " IS NOT NULL)");
        }
        Row row = binding instanceof Row object ? object : traverse(scope, (Value) binding);
        if (row.associationId() != null) return new ComparisonKey(row.associationId(), "TRUE");
        if (row.type().kind() == SymbolKind.ASSOCIATION) {
            return new ComparisonKey(standaloneLink(scope, row.objectTable()), "TRUE");
        }
        return new ComparisonKey(row.position(), "FALSE");
    }

    private Identity identity(Scope scope, Binding binding) {
        if (binding instanceof Value link && link.role() != null && link.role().link()) binding = traverse(scope, link);
        if (binding instanceof Value field) {
            var roots = field.role() == null ? ((ReferenceType) field.type()).targetRoots()
                    : field.role().target().role().targetRoots();
            if (sql.model.commonTarget(roots).isEmpty()) {
                // ANYCLASS and unrelated roots have identity even without common attributes.
                String link = field.role() == null ? reference(scope, field) : endpoint(scope, field);
                String table = scope.identityObjects.computeIfAbsent(link, ignored -> {
                    String target = sql.alias();
                    String allowed = roots.isEmpty() ? "" : " AND " + target + ".type_name IN " + typeNames(sql.model.allowedTargets(roots));
                    scope.pathJoin(" LEFT JOIN object " + target + " ON " + target + ".position = " + link + ".target_position" + allowed);
                    return target;
                });
                return new Identity(table + ".type_name", table, null);
            }
            binding = traverse(scope, field);
        }
        var row = (Row) binding;
        String table = row.objectTable();
        if (table == null) {
            table = scope.identityObjects.computeIfAbsent(row.position(), position -> {
                String object = sql.alias();
                scope.pathJoin(" LEFT JOIN object " + object + " ON " + object + ".position = " + position);
                return object;
            });
        }
        return new Identity(row.typeName(), table, row.type().kind() == SymbolKind.ASSOCIATION ? row.valuePath().sql() : null);
    }

    Binding resolve(Scope scope, IqlSyntax.Path path) {
        var pathBinding = sql.bound.paths().get(path);
        Binding binding = scope.alias(pathBinding.root());
        for (int i = 0; i < pathBinding.steps().size(); i++) {
            binding = step(scope, binding, path, pathBinding, i);
        }
        return binding;
    }

    Binding step(Scope scope, Binding binding, IqlSyntax.Path path, IqlBinder.BoundPath bound, int index) {
        var row = binding instanceof Row object ? object : traverse(scope, (Value) binding);
        var step = bound.steps().get(index);
        if (step == IqlModel.Parent.INSTANCE) return parent(scope, row);
        var token = path.segments().get(bound.segments().get(index));
        var field = member(scope, row, token, (IqlModel.Member) step);
        return indexed(scope, field, bound.indices().get(index));
    }

    // A missing structure can still carry its owner's position (single slot)
    // or the owner may be present only because of LEFT EXPAND.
    private Row parent(Scope scope, Row child) {
        Row owner = child.container();
        String present = child.typeName() + " IS NOT NULL";
        Function<String, String> guard = expression -> expression == null ? null
                : "CASE WHEN " + present + " THEN " + expression + " END";
        var row = new Row(owner.type(), guard.apply(owner.fields()), guard.apply(owner.typeName()),
                guard.apply(owner.position()), owner.valuePath(), guard.apply(owner.associationId()),
                guard.apply(owner.identity()), null, owner.inspectable(), owner.container());
        String state = scope.indexedStates.get(child);
        var slot = scope.predecessors.get(child);
        if (state == null && slot != null) state = sql.state(scope, slot);
        scope.indexedStates.put(row, "CASE WHEN NOT (" + present + ") THEN "
                + (state == null ? "'UNKNOWN'" : "coalesce((" + state + "), 'UNKNOWN')") + " END");
        return row;
    }

    record IndexKey(Row owner, SqlText path, IqlModel.Role role, PathIndex index) {}

    Binding indexed(Scope scope, Value field, PathIndex index) {
        if (index == null) return field;
        var key = new IndexKey(field.owner(), field.path(), field.role(), index);
        if (field.type() instanceof CoordinateType coordinate) {
            return scope.indexed.computeIfAbsent(key, ignored -> {
                var type = IqlModel.axis(coordinate, index, field.token());
                int offset = index.position().orElseThrow().intValueExact() - 1;
                String number = text(field.raw(), "$[1][" + offset + "][1]");
                String table = sql.alias();
                scope.pathJoin(" LEFT JOIN LATERAL (" + IqlNumbers.ordinate(number) + ") " + table + " ON TRUE");
                return new Value(type, field.raw(), field.position(), field.path(), field.token(),
                        null, field.owner(), table + ".ordinate");
            });
        }
        return scope.indexed.computeIfAbsent(key, ignored -> field.role() == null
                ? listElement(scope, field, index) : orderedTarget(scope, field, index));
    }

    private Binding listElement(Scope scope, Value field, PathIndex index) {
        var table = sql.alias();
        var rows = collectionRows(field, (CollectionType) field.type(), field.token(), table);
        if (index.kind() == PathIndex.Kind.LAST) {
            scope.pathJoin(" LEFT JOIN LATERAL (SELECT * FROM " + rows.from() + " WHERE " + rows.restriction()
                    + " ORDER BY " + table + ".element_index DESC LIMIT 1) " + table + " ON TRUE");
        } else {
            var offset = index.position().orElse(java.math.BigInteger.ONE).subtract(java.math.BigInteger.ONE);
            String match = offset.bitLength() > 63 ? "FALSE" : table + ".element_index = " + offset;
            scope.pathJoin(" LEFT JOIN " + rows.from() + " ON " + rows.restriction() + " AND " + match);
        }
        String state = sql.state(scope, field);
        String itemState = sql.state(scope, rows.element());
        scope.indexedStates.put(rows.element(), "CASE WHEN " + table + ".source_position IS NULL THEN coalesce(("
                + state + "), 'MISSING') ELSE " + itemState + " END");
        return rows.element();
    }

    private Row orderedTarget(Scope scope, Value field, PathIndex index) {
        var rows = roleRows(field);
        var result = sql.alias();
        var end = rows.endpoint();
        String position = end + ".order_position";
        String match = index.position().map(n -> " AND " + position + " = " + quote(n.toString())).orElse("");
        String order = index.kind() == PathIndex.Kind.LAST ? " DESC" : " ASC";
        // Only supplied positions participate. Never choose between ties.
        boolean link = field.role().link();
        var identity = link ? rows.target().associationId() : rows.target().position();
        scope.pathJoin(" LEFT JOIN LATERAL (SELECT min(" + identity + ") AS target, count(*) AS n"
                + " FROM " + rows.from() + " WHERE " + rows.restriction() + " AND NOT " + end + ".invalid AND "
                + position + " IS NOT NULL" + match + " GROUP BY " + position
                + " ORDER BY " + IqlNumbers.key(position) + order + " LIMIT 1) " + result + " ON TRUE");
        var table = sql.alias();
        scope.pathJoin(" LEFT JOIN " + (link ? "association " : "object ") + table + " ON " + result + ".n = 1 AND "
                + table + (link ? ".id" : ".position") + " = " + result + ".target");
        var target = link ? associationRow(rows.target().type(), table) : targetRow(scope, rows.target().type(), table);
        scope.indexedStates.put(target, "CASE WHEN " + field.position() + " IS NULL THEN 'UNKNOWN' WHEN "
                + result + ".n IS NULL THEN 'MISSING' WHEN " + result + ".n > 1 THEN 'INVALID' END");
        return target;
    }

    Value follow(Scope scope, Row row, IqlSyntax.Token token, List<IqlModel.Member> steps) {
        Value result = null;
        for (var step : steps) {
            if (result != null) row = traverse(scope, result);
            var name = shortName(step instanceof IqlModel.Attribute a ? a.slot() : ((IqlModel.Role) step).target());
            result = member(scope, row, new IqlSyntax.Token(IqlSyntax.Kind.WORD, name, token.start(), token.end()), step);
        }
        return result;
    }

    Value member(Scope scope, Row row, IqlSyntax.Token member, IqlModel.Member field) {
        if (row.type().kind() == SymbolKind.VIEW) {
            var view = sql.model.view(row.type());
            return follow(scope, objectRow(view.base(), row.objectTable()), member, view.columns().get(member.text()));
        }
        if (field instanceof IqlModel.Role role) {
            return new Value(null, null, row.position(), null, member, role, row);
        }
        var attribute = (IqlModel.Attribute) field;
        var slot = attribute.slot();
        var qualified = effectiveSlot(row.type(), row.typeName(), slot,
                actual -> sql.model.attribute(actual, member.text()).orElse(null));
        return new Value(attribute.type(), extract(row.fields(), "'$.\"' || " + qualified.sql() + " || '\"'"),
                row.position(), row.valuePath().child(qualified), member, null, row);
    }

    SqlText effectiveSlot(ObjectDescriptor owner, String typeName, TransferSlot declared,
                                  Function<ObjectDescriptor, TransferSlot> lookup) {
        var base = SqlText.literal(declared.name().declared().toString());
        var alternatives = new ArrayList<String>();
        for (var actual : sql.model.descendants(owner)) {
            var effective = lookup.apply(actual);
            if (effective != null && !effective.name().declared().equals(declared.name().declared())) {
                alternatives.add(" WHEN " + quote(name(actual)) + " THEN " + quote(effective.name().declared().toString()));
            }
        }
        return alternatives.isEmpty() ? base
                : SqlText.dynamic("(CASE " + typeName + String.join("", alternatives) + " ELSE " + base.sql() + " END)");
    }

    Row traverse(Scope scope, Value value) {
        var target = value.role() != null ? roleTarget(scope, value) : switch (value.type()) {
            case StructureValueType structure -> new Row(requiredTarget(structure, value), extract(value.raw(), "'$[2]'"),
                    structureName(value), value.position(), value.path(), null, "NULL", null, inspectable(value), value.owner());
            case ReferenceType reference -> referenceTarget(scope, value, reference);
            case CollectionType ignored -> throw value.token().error("Use EXISTS or EXPAND to navigate a LIST or BAG");
            default -> throw value.token().error("This value has no nested members");
        };
        scope.predecessors.putIfAbsent(target, value);
        return target;
    }

    ObjectDescriptor requiredTarget(TypeDescriptor type, Value value) {
        return sql.model.target(type).orElseThrow(() -> value.token().error("No common model type is known for this path"));
    }

    String reference(Scope scope, Value value) {
        return scope.references.computeIfAbsent(new Occurrence(value.position(), value.path()), ignored -> {
            String reference = sql.alias();
            scope.pathJoin(" LEFT JOIN reference " + reference + " ON " + projectionKey(reference, value));
            return reference;
        });
    }

    Row referenceTarget(Scope scope, Value value, ReferenceType type) {
        var reference = reference(scope, value);
        return scope.navigations.computeIfAbsent(reference, ignored -> joinTarget(scope, requiredTarget(type, value),
                sql.model.allowedTargets(type.targetRoots()), reference + ".target_position"));
    }

    // Bind the owner first. A link exists independently of its other ends.
    // Deduplicate only the attachment, never different link IDs. A correlated
    // EXISTS here would first form the Cartesian product of owners and links.
    String links(Value value, boolean fields) {
        var role = value.role();
        String link = sql.alias();
        String source = sql.alias();
        String columns = link + (fields ? ".*" : ".id");
        String ordering = "";
        if (fields && role.ordered()) {
            String end = sql.alias();
            String pos = sql.alias();
            columns += ", " + pos + ".order_position, " + pos + ".invalid";
            // A missing or damaged end must neither suppress nor multiply its link.
            ordering = " LEFT JOIN LATERAL (SELECT CASE WHEN count(*) = 1 THEN min(" + end
                    + ".order_position) END AS order_position, count(*) > 1 OR coalesce(bool_or(" + end
                    + ".invalid), false) AS invalid FROM association_role " + end + " WHERE "
                    + end + ".association_id = " + link + ".id AND " + end + ".slot = "
                    + roleSlot(role.association(), link + ".type_name", role.target()) + ") " + pos + " ON TRUE";
        }
        return "SELECT " + columns + " FROM association " + link
                + " JOIN (SELECT DISTINCT association_id, slot, target_position FROM association_role) " + source
                + " ON " + source + ".association_id = " + link + ".id" + ordering
                + " WHERE " + source + ".target_position = " + value.owner().position()
                + " AND " + link + ".type_name IN " + typeNames(sql.model.descendants(role.association()))
                + " AND " + source + ".slot = " + roleSlot(role.association(), link + ".type_name", role.source());
    }

    String linkSummary(Scope scope, Value value) {
        var key = new RoleKey(value.owner().position(), value.role());
        return scope.linkSummaries.computeIfAbsent(key, ignored -> {
            String summary = sql.alias();
            scope.pathJoin(" LEFT JOIN LATERAL (SELECT count(*) AS n, CASE WHEN count(*) = 1 THEN min(id) END AS id"
                    + " FROM (" + links(value, false) + ")) " + summary + " ON TRUE");
            return summary;
        });
    }

    Row roleTarget(Scope scope, Value value) {
        if (value.role().link()) {
            String summary = linkSummary(scope, value);
            return scope.navigations.computeIfAbsent(summary, ignored -> {
                String link = sql.alias();
                scope.pathJoin(" LEFT JOIN association " + link + " ON " + link + ".id = " + summary + ".id");
                return associationRow(value.role().association(), link);
            });
        }
        String end = endpoint(scope, value);
        var roots = value.role().target().role().targetRoots();
        return scope.navigations.computeIfAbsent(end, ignored -> joinTarget(scope,
                sql.model.commonTarget(roots).orElseThrow(), sql.model.allowedTargets(roots), end + ".target_position"));
    }

    // Resolve a single link end once, keeping the supplied key independent of navigability.
    String endpoint(Scope scope, Value value) {
        String key = value.owner().position() + ":" + value.owner().associationId() + ":" + value.token().text();
        return scope.endpoints.computeIfAbsent(key, ignored -> {
            String end = sql.alias();
            scope.pathJoin(" LEFT JOIN LATERAL (SELECT count(*) AS n, bool_or(e.invalid) AS invalid,"
                    + " CASE WHEN count(*) = 1 THEN min(e.target_position) END AS target_position,"
                    + " CASE WHEN count(*) = 1 THEN min(COALESCE(e.supplied_key,t.tid,t.oid,t.position::VARCHAR)) END AS identity_key,"
                    + " min(t.type_name) AS actual_type, min(a.source_position) AS source_position,"
                    + " CASE WHEN count(*) = 1 THEN min(e.reference_path) END AS reference_path"
                    + " FROM (" + roles(value) + ") e JOIN association a ON a.id = e.association_id"
                    + " LEFT JOIN object t ON e.target_position = t.position) " + end + " ON TRUE");
            return end;
        });
    }

    Row joinTarget(Scope scope, ObjectDescriptor type, List<ObjectDescriptor> allowed, String position) {
        String joined = sql.alias();
        scope.pathJoin(" LEFT JOIN object " + joined + " ON " + joined + ".position = " + position
                + " AND " + joined + ".type_name IN " + typeNames(allowed));
        return targetRow(scope, type, joined);
    }

    Row targetRow(Scope scope, ObjectDescriptor type, String joined) {
        Row object = objectRow(type, joined);
        if (type.kind() != SymbolKind.ASSOCIATION) return object;
        return new Row(type, object.fields(), object.typeName(), object.position(), SqlText.literal(""),
                standaloneLink(scope, joined), object.identity(), joined, false);
    }

    private String standaloneLink(Scope scope, String table) {
        return scope.identityLinks.computeIfAbsent(table, source -> {
            String association = sql.alias();
            scope.pathJoin(" LEFT JOIN association " + association + " ON " + association + ".source_position = "
                    + source + ".position AND " + association + ".value_path = '' AND " + association
                    + ".type_name = " + source + ".type_name");
            return association + ".id";
        });
    }

    String roles(Value value) {
        var role = value.role();
        Row owner = value.owner();
        String end = sql.alias();
        String endpoint = "SELECT " + end + ".target_position, " + end + ".order_position, " + end
                + ".supplied_key, " + end + ".invalid, " + end + ".association_id, "
                + end + ".reference_path";
        if (role.source() == null) {
            return endpoint + " FROM association_role " + end
                    + " WHERE " + end + ".association_id = " + owner.associationId() + " AND " + end + ".slot = "
                    + roleSlot(role.association(), owner.typeName(), role.target());
        }
        String record = sql.alias();
        String source = sql.alias();
        return endpoint + " FROM association " + record
                + " JOIN association_role " + source + " ON " + source + ".association_id = " + record + ".id"
                + " JOIN association_role " + end + " ON " + end + ".association_id = " + record + ".id"
                + " WHERE " + source + ".target_position = " + owner.position()
                + " AND " + record + ".type_name IN " + typeNames(sql.model.descendants(role.association()))
                + " AND " + source + ".slot = " + roleSlot(role.association(), record + ".type_name", role.source())
                + " AND " + end + ".slot = " + roleSlot(role.association(), record + ".type_name", role.target());
    }

    String roleSlot(ObjectDescriptor type, String actual, RoleSlot slot) {
        return effectiveSlot(type, actual, slot, association -> sql.model.roleSlots(association).stream()
                .filter(member -> shortName(member).equals(shortName(slot))).findFirst().orElse(null)).sql();
    }

    String roleCount(Scope scope, Value value) {
        if (value.role().link()) return linkSummary(scope, value) + ".n";
        var key = new RoleKey(value.owner().position(), value.role());
        return scope.roleCounts.computeIfAbsent(key, ignored -> {
            var rows = roleRows(value);
            String count = sql.alias();
            scope.joins.add(" LEFT JOIN LATERAL (SELECT count(*) AS n FROM " + rows.from()
                    + " WHERE " + rows.restriction() + ") " + count + " ON TRUE");
            return count + ".n";
        });
    }

    ExpandedScope expand(Scope parent, IqlSyntax.Expansion expansion) {
        var field = value(resolve(parent, expansion.path()), expansion.path().last());
        var name = expansion.alias();
        var filter = sql.bound.paths().get(expansion.path()).filter();
        var positionName = expansion.position();
        if (field.role() != null && field.role().multiple()) {
            if (field.role().link()) return expandLinks(parent, field, expansion, filter);
            var rows = roleRows(field);
            if (expansion.optional() || filter != null) {
                // Resolve and type-check inside the lateral relation. An unmatched link
                // must not remove the owner or produce extra placeholder rows.
                String table = sql.alias();
                String end = rows.endpoint();
                String from = "LATERAL (SELECT " + rows.target().objectTable() + ".*, "
                        + end + ".order_position, " + end + ".invalid, " + end + ".association_id FROM "
                        + elements(parent, rows.from(), rows.restriction(), rows.target(), filter).source()
                        + ") " + table + (expansion.optional() ? " ON TRUE" : "");
                rows = new RoleRows(from, "TRUE", objectRow(rows.target().type(), table), table);
            }
            var target = rows.target();
            var scope = new Scope(parent, rows.from(), rows.restriction(), name.text(), target);
            scope.optional = expansion.optional();
            if (expansion.link() != null) {
                String link = sql.alias();
                scope.pathJoin(" LEFT JOIN association " + link + " ON " + link + ".id = " + rows.endpoint() + ".association_id");
                scope.bindings.put(expansion.link().text(), associationRow(field.role().association(), link));
            }
            var occurrence = target.inspectable() ? new Occurrence(target.position(), target.valuePath()) : null;
            String order = roleOrder(scope, positionName, field.role(), rows.endpoint(), target)
                    + target.position() + ", " + rows.endpoint() + ".association_id";
            return new ExpandedScope(scope, order, occurrence);
        }
        var type = (CollectionType) field.type();
        String item = sql.alias();
        var rows = collectionRows(field, type, name, item);
        if (filter != null) {
            var elements = elements(parent, rows.from(), rows.restriction(), rows.element(), filter);
            String table = sql.alias();
            String from = "LATERAL (SELECT " + item + ".* FROM " + elements.source() + ") " + table;
            var output = collectionRows(field, type, name, table);
            rows = new CollectionRows(from, "TRUE", output.element(), output.position());
        }
        var scope = expansion.optional()
                ? new Scope(parent, rows.from() + " ON " + rows.restriction(), "TRUE", name.text(), rows.element())
                : new Scope(parent, rows.from(), rows.restriction(), name.text(), rows.element());
        scope.optional = expansion.optional();
        if (positionName != null) {
            var index = rows.position();
            if (expansion.optional()) index = new Position(index.sql(),
                    "CASE WHEN " + index.sql() + " IS NULL THEN 'UNKNOWN' END");
            scope.bindings.put(positionName.text(), index);
        }
        var path = switch (rows.element()) {
            case Row row -> row.valuePath();
            case Value element -> element.path();
            default -> throw new IllegalStateException("Expected a collection element");
        };
        String position = rows.element() instanceof Row row ? row.position() : ((Value) rows.element()).position();
        var occurrence = inspectable(field) ? new Occurrence(position, path) : null;
        return new ExpandedScope(scope, rows.position().sql(), occurrence);
    }

    private String roleOrder(Scope scope, IqlSyntax.Token alias, IqlModel.Role role, String end, Row row) {
        if (!role.ordered()) return "";
        String position = end + ".order_position";
        if (alias != null) {
            scope.bindings.put(alias.text(), new Position(position, "CASE WHEN " + row.position()
                    + " IS NULL THEN 'UNKNOWN' WHEN " + end + ".invalid THEN 'INVALID' WHEN "
                    + position + " IS NULL THEN 'MISSING' END"));
        }
        return IqlNumbers.key(position) + " NULLS LAST, ";
    }

    private ExpandedScope expandLinks(Scope parent, Value field, IqlSyntax.Expansion expansion,
                                      IqlBinder.BoundFilter filter) {
        var rows = roleRows(field);
        String from = rows.from();
        Row row = rows.target();
        String table = rows.endpoint();
        if (filter != null) {
            var elements = elements(parent, from, rows.restriction(), row, filter);
            table = sql.alias();
            from = "LATERAL (SELECT " + rows.endpoint() + ".* FROM " + elements.source() + ") " + table;
            row = associationRow(row.type(), table);
        }
        var scope = new Scope(parent, from + (expansion.optional() ? " ON TRUE" : ""), "TRUE",
                expansion.alias().text(), row);
        scope.optional = expansion.optional();
        String order = roleOrder(scope, expansion.position(), field.role(), table, row) + row.associationId();
        return new ExpandedScope(scope, order, new Occurrence(row.position(), row.valuePath()));
    }

    static boolean inspectable(Value value) {
        return value.owner() != null && value.owner().inspectable();
    }

    record Elements(Scope scope, Binding item, String condition) {
        // Render after resolving the aggregate argument, which may add projection joins.
        String source() {
            return scope.sourceSql() + " WHERE " + scope.restriction
                    + (condition == null ? "" : " AND (" + condition + ")");
        }
    }

    Elements elements(Scope parent, Value field, IqlSyntax.Path path) {
        var filter = sql.bound.paths().get(path).filter();
        if (field.role() != null) {
            var rows = roleRows(field);
            return elements(parent, rows.from(), rows.restriction(), rows.target(), filter);
        }
        var rows = collectionRows(field, (CollectionType) field.type(), field.token(), sql.alias());
        return elements(parent, rows.from(), rows.restriction(), rows.element(), filter);
    }

    private Elements elements(Scope parent, String from, String restriction, Binding item, IqlBinder.BoundFilter filter) {
        var scope = new Scope(parent, from, restriction, filter == null ? "" : filter.syntax().alias().text(), item);
        String condition = filter == null ? null : sql.predicate(scope, filter.syntax().condition());
        return new Elements(scope, item, condition);
    }

    private CollectionRows collectionRows(Value value, CollectionType type, IqlSyntax.Token name, String item) {
        String from = "collection_element " + item;
        String restriction = item + ".source_position = " + value.position()
                + " AND " + item + ".collection_path = " + value.path().sql();
        String index = item + ".element_index";
        var position = new Position("(" + index + " + 1)");
        String raw = extract(value.raw(), "'$[2][' || " + index + " || ']'");
        var element = new Value(sql.model.type(type.elementType()), raw, item + ".source_position",
                SqlText.dynamic(item + ".collection_path || '/' || " + index), name, null, null);
        if (element.type() instanceof StructureValueType structure) {
            String typeName = item + ".type_name";
            var row = new Row(requiredTarget(structure, element), extract(element.raw(), "'$[2]'"),
                    typeName, element.position(), element.path(), null, typeName, null, inspectable(value), value.owner());
            return new CollectionRows(from, restriction, row, position);
        }
        return new CollectionRows(from, restriction, element, position);
    }

    RoleRows roleRows(Value value) {
        if (value.role().link()) {
            String table = sql.alias();
            return new RoleRows("LATERAL (" + links(value, true) + ") " + table,
                    "TRUE", associationRow(value.role().association(), table), table);
        }
        var roots = value.role().target().role().targetRoots();
        var type = sql.model.commonTarget(roots).orElseThrow(() -> value.token().error("No common target class for this role"));
        String role = sql.alias();
        String target = sql.alias();
        String from = "LATERAL (" + roles(value) + ") " + role + " JOIN object " + target
                + " ON " + target + ".position = " + role + ".target_position";
        var row = objectRow(type, target);
        return new RoleRows(from, target + ".type_name IN " + typeNames(sql.model.allowedTargets(roots)), row, role);
    }
}
