package guru.interlis.explorer;

import guru.interlis.model.*;
import guru.interlis.transfer.*;

import java.util.*;

/** A virtual row shape and its mapping to a single class, resolved in the plan snapshot. */
record IqlView(ObjectDescriptor shape, ObjectDescriptor base, Map<String, List<IqlModel.Member>> columns,
               List<Condition> selections) {
    sealed interface Condition permits Defined, Negation, Junction {}
    record Defined(List<IqlModel.Member> path) implements Condition {}
    record Negation(Condition operand) implements Condition {}
    record Junction(Condition left, BinaryOperator operator, Condition right) implements Condition {}

    static Optional<IqlView> bind(TransferPlan plan, IqlModel model, QualifiedName name, ViewSymbol view) {
        var graph = plan.schema().semanticGraph();
        if (!(view.formation().orElse(null) instanceof ViewSymbol.Projection projection)
                || view.baseView().isPresent() || !view.baseExtensions().isEmpty()) return Optional.empty();
        var basis = (ViewSymbol.Base) graph.symbol(projection.base()).orElseThrow();
        var base = plan.object(new SymbolRef(plan.snapshotId(), basis.target())).orElse(null);
        if (base == null || base.kind() != SymbolKind.CLASS || base.topic().isEmpty()) return Optional.empty();
        var resolver = new Resolver(graph, model, basis, base);
        var slots = new ArrayList<TransferSlot>();
        var columns = new LinkedHashMap<String, List<IqlModel.Member>>();
        var selections = new ArrayList<Condition>();
        try {
            for (var id : view.members()) {
                if (!(graph.symbol(id).orElseThrow() instanceof AttributeSymbol attr)) continue;
                if (attr.derivations().size() != 1) return Optional.empty();
                var path = resolver.path(attr.derivations().getFirst());
                if (!(path.getLast() instanceof IqlModel.Attribute a)) return Optional.empty();
                var slot = a.slot();
                var ref = new SymbolRef(plan.snapshotId(), id);
                var column = name.child(attr.name().value());
                slots.add(new AttributeSlot(ref, new TransferName(column, column, ref), slot.member(),
                        attr, slot.effectiveType(), slot.cardinality()));
                columns.put(attr.name().value(), path);
            }
            for (var id : view.selections()) selections.add(resolver.condition(id));
        } catch (Unsupported ignored) {
            return Optional.empty();
        }
        var ref = new SymbolRef(plan.snapshotId(), view.id());
        var shape = new ObjectDescriptor(ref, new TransferName(name, name, ref), base.model(), base.topic(),
                SymbolKind.VIEW, Optional.empty(), slots, List.of(), Set.of(), Optional.empty());
        return Optional.of(new IqlView(shape, base, Map.copyOf(columns), List.copyOf(selections)));
    }

    private static final class Unsupported extends Exception {}

    private record Resolver(SemanticGraph graph, IqlModel model, ViewSymbol.Base basis, ObjectDescriptor base) {
        Condition condition(ExpressionId id) throws Unsupported {
            var expr = graph.expression(id).orElseThrow();
            if (expr instanceof DefinedExpression d) return new Defined(path(d.operand()));
            if (expr instanceof UnaryExpression u && u.operator() == UnaryOperator.NOT) {
                return new Negation(condition(u.operand()));
            }
            if (expr instanceof BinaryExpression b && (b.operator() == BinaryOperator.AND || b.operator() == BinaryOperator.OR)) {
                return new Junction(condition(b.left()), b.operator(), condition(b.right()));
            }
            throw new Unsupported();
        }

        List<IqlModel.Member> path(ExpressionId id) throws Unsupported {
            if (!(graph.expression(id).orElseThrow() instanceof PathExpression expr)) throw new Unsupported();
            var steps = expr.path().steps();
            if (steps.size() < 2 || !(steps.getFirst() instanceof PathStep.ViewBaseStep root)
                    || !root.base().equals(basis.id())) throw new Unsupported();
            var result = new ArrayList<IqlModel.Member>();
            var owner = base;
            for (var step : steps.subList(1, steps.size())) {
                if (!result.isEmpty()) owner = model.target(result.getLast()).orElseThrow(Unsupported::new);
                if (step instanceof PathStep.AttributeStep a) {
                    var slot = model.attribute(owner, a.name()).filter(s -> s.symbol().symbol().equals(a.target()))
                            .orElseThrow(Unsupported::new);
                    result.add(new IqlModel.Attribute(slot, model.type(slot)));
                } else if (step instanceof PathStep.AssociationAccessStep r && !r.associationObject()) {
                    result.add(model.roles(owner).stream().filter(role -> !role.multiple()
                            && role.association().symbol().symbol().equals(r.association())
                            && role.source().symbol().symbol().equals(r.sourceRole())
                            && role.target().symbol().symbol().equals(r.targetRole())).findFirst().orElseThrow(Unsupported::new));
                } else throw new Unsupported();
            }
            return List.copyOf(result);
        }
    }
}
