package guru.interlis.explorer;

import guru.interlis.model.*;
import guru.interlis.model.calculation.UnitScales;
import guru.interlis.transfer.TransferPlan;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/** A reduced, finite conversion between two compatible declared quantities. */
record IqlConversion(BigDecimal multiplier, BigDecimal divisor) {
    static IqlBinder.Type target(SymbolId unit) {
        var range = new NumericRange(Optional.empty(), Optional.empty(), false, NumericDirection.NONE,
                Optional.of(unit), Optional.empty());
        return IqlBinder.Type.attribute(new NumericType(new TypeId("IQL.convertUnit." + unit.value()),
                new Origin.SyntheticOrigin(SyntheticReason.IMPLICIT_ELEMENT, Optional.empty()), range));
    }

    static IqlConversion bind(IqlModel model, IqlBinder.Type from, IqlBinder.Type to, IqlSyntax.Token at) {
        var originals = new HashMap<SymbolId, SymbolId>();
        TransferPlan plan = model.plan();
        var graph = plan.schema().semanticGraph();
        for (var ref : plan.schema().models()) {
            var schema = (ModelSymbol) graph.symbol(ref.symbol()).orElseThrow();
            schema.translation().ifPresent(t -> t.correspondences().forEach(c -> originals.put(c.translated(), c.original())));
        }
        try {
            var source = scale(model, from, originals, at);
            var target = scale(model, to, originals, at);
            if (!source.dimensions().equals(target.dimensions())) throw at.error("Incompatible unit dimensions");
            var a = source.factor();
            var b = target.factor();
            if (a.signum() == 0 || b.signum() == 0) throw at.error("Zero unit conversion factor");
            int scale = Math.max(a.scale(), b.scale());
            var x = a.setScale(scale).unscaledValue();
            var y = b.setScale(scale).unscaledValue();
            var gcd = x.gcd(y);
            x = x.divide(gcd);
            y = y.divide(gcd);
            // Prefer one multiplication if the ratio is an exact IQL decimal.
            var ratio = new BigDecimal(x).divide(new BigDecimal(y), 18, java.math.RoundingMode.HALF_UP);
            if (ratio.precision() <= 38 && ratio.multiply(new BigDecimal(y)).compareTo(new BigDecimal(x)) == 0) {
                return new IqlConversion(ratio.stripTrailingZeros(), BigDecimal.ONE);
            }
            if (x.abs().toString().length() > 20 || y.abs().toString().length() > 20) throw new ArithmeticException();
            return new IqlConversion(new BigDecimal(x), new BigDecimal(y));
        } catch (ArithmeticException ex) {
            throw new Iql.QueryException(Iql.Code.PRECISION, "Unit conversion exceeds decimal precision", at.start(), at.end());
        }
    }

    private static UnitScales.Scale scale(IqlModel model, IqlBinder.Type type, Map<SymbolId, SymbolId> originals,
                                          IqlSyntax.Token at) {
        if (type.metric() != null) {
            var metres = model.units().get("INTERLIS.m");
            return new UnitScales.Scale(BigDecimal.ONE, Map.of(metres,
                    type.metric() == IqlBinder.Metric.METRES ? BigInteger.ONE : BigInteger.TWO));
        }
        if (type.unit() == null || type.coordinateSystem() != null || type.value() instanceof NumericType n
                && (n.range().direction() != NumericDirection.NONE || n.range().circular()
                || n.range().referenceSystem().isPresent())) {
            throw at.error("Expected a numeric quantity with a convertible unit");
        }
        return UnitScales.resolve(type.unit(), id -> {
            var unit = (UnitSymbol) model.plan().schema().semanticGraph().symbol(id).orElseThrow();
            if (unit.abstractUnit()) throw at.error("Abstract units cannot be converted");
            return unit;
        }, id -> {
            while (originals.containsKey(id) && !originals.get(id).equals(id)) id = originals.get(id);
            return id;
        }, depth -> {
            if (depth > 128) throw at.limit("Unit conversion is too deeply nested");
        }, number -> {
            if (number.precision() > 4096 || Math.abs((long) number.scale()) > 4096) throw new ArithmeticException();
        }).orElseThrow(() -> at.error("Functional unit conversions are unsupported"));
    }
}
