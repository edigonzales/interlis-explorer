package guru.interlis.explorer;

import guru.interlis.model.SymbolRef;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

import static guru.interlis.explorer.IqlBinder.BoundPath;
import static guru.interlis.explorer.IqlBinder.Key;
import static guru.interlis.explorer.IqlSyntax.*;

/** Structural keys shared by grouping and SQL generation. Resolve names before comparing expressions. */
record IqlKeys(Map<Path, BoundPath> paths, Map<Path, SymbolRef> declarations) {
    private Object name(Path path) {
        return path == null ? "" : Objects.requireNonNull(declarations.get(path), path::name);
    }

    private Object literal(Literal literal) {
        if (literal.value() instanceof Path path) return name(path);
        // Keep equal-valued parameters distinct. Their tokens carry the original parameter name.
        return literal.token().kind() == Kind.WORD ? List.of(literal.token().text(), literal.value()) : literal.value();
    }

    List<?> filter(ElementFilter test) {
        return List.of(test.alias().text(), key(test.condition()));
    }

    Key key(Expression expression) {
        if (expression instanceof Predicate predicate) return predicateKey(predicate);
        if (expression instanceof Call c) return new Key(c.name().text().toUpperCase(Locale.ROOT), null,
                List.of(c.level(), name(c.unit()), c.arguments().stream().map(this::key).toList()));
        if (expression instanceof Literal l) return new Key("literal", null, List.of(l.kind(), literal(l), name(l.unit())));
        if (expression instanceof Arithmetic a) {
            return new Key(a.operator().text().toUpperCase(Locale.ROOT), null, a.right() == null
                    ? List.of(key(a.left()), a.scale()) : List.of(key(a.left()), key(a.right())));
        }
        if (expression instanceof Measurement m) {
            return new Key(m.name().text().toUpperCase(Locale.ROOT), paths.get(m.path()),
                    m.point() == null ? List.of() : List.of(m.point()));
        }
        if (expression instanceof Function f) {
            return new Key(f.name().text().toUpperCase(Locale.ROOT), paths.get(f.path()), List.of());
        }
        return new Key("", paths.get((Path) expression), List.of());
    }

    private Key predicateKey(Predicate predicate) {
        return switch (predicate) {
            case Not n -> new Key("NOT", null, List.of(key(n.operand())));
            case Truth n -> new Key("IS " + n.negated() + n.value(), null, List.of(key(n.operand())));
            case Junction j -> new Key(j.operator(), null, List.of(key(j.left()), key(j.right())));
            case Comparison c -> new Key(c.operator().text(), null, List.of(key(c.left()), key(c.right())));
            case In i -> new Key("IN", null, List.of(key(i.value()), i.negated(),
                    i.options().stream().map(this::key).toList()));
            case Branch b -> new Key("branch", null, List.of(key(b.value()), b.negated(), key(b.node())));
            case Between b -> new Key("BETWEEN", null, List.of(key(b.value()), b.negated(),
                    key(b.lower()), key(b.upper())));
            case Defined d -> new Key("DEFINED", null, List.of(key(d.value())));
            case Test t -> new Key("IS", paths.get(t.path()), List.of(t.state(), t.negated()));
            case ClassTest t -> new Key("OF", paths.get(t.object()), List.of(name(t.type()), t.only(), t.negated()));
            case TextSearch t -> new Key("text", null, List.of(key(t.value()), t.prefix(), literal(t.text())));
            case Duplicate d -> new Key("IS_DUPLICATE", null, d.fields().stream().map(paths::get).map(BoundPath::semantic).toList());
            case All all -> new Key("ALL", paths.get(all.path()), filter(all.test()));
            case Exists e -> new Key("EXISTS", paths.get(e.path()), e.test() == null ? List.of() : filter(e.test()));
            case Intersects i -> new Key(i.operation(), paths.get(i.path()), i.box());
            case SpatialRelation r -> new Key(r.operation(), paths.get(r.path()), List.of(paths.get(r.other()).semantic()));
            case WithinDistance w -> new Key("WITHIN_DISTANCE", paths.get(w.path()), List.of(w.x(), w.y(), w.radius(), name(w.unit())));
            case SpatialExists e -> new Key("spatialExists", null, List.of(name(e.source()), e.only(),
                    e.alias().text(), e.expansions().stream().map(x -> List.of(paths.get(x.path()).semantic(), x.optional(),
                            x.alias().text(), x.link() == null ? "" : x.link().text(),
                            x.position() == null ? "" : x.position().text())).toList(), key(e.filter())));
        };
    }
}
