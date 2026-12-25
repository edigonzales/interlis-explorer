package guru.interlis.explorer;

import guru.interlis.model.*;
import guru.interlis.transfer.*;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** The transfer layout, including the declarations that determine dependent projections.
 * Source ranges, local compiler IDs, comments and revisions never enter the digest. */
final class StoreSignature {
    private final TransferPlan plan;
    private final MessageDigest digest;
    private final Map<SymbolId, String> names = new HashMap<>();
    private final Set<SymbolId> definitions = new HashSet<>();

    private StoreSignature(TransferPlan plan) {
        this.plan = plan;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
        plan.schema().semanticGraph().qualifiedNames().forEach((name, ids) ->
                ids.forEach(id -> names.put(id, name.toString())));
    }

    static String of(TransferPlan plan) {
        return new StoreSignature(plan).compute();
    }

    private String compute() {
        for (var model : plan.models()) {
            name(model.name());
            add(model.languageVersion(), model.modelVersion(), model.xmlNamespace(), model.incrementalTransferAllowed());
        }
        for (var topic : plan.topics()) {
            name(topic.name());
            add(topic.abstractTopic(), topic.baseTopic().map(this::name));
            topic.dependencies().forEach(t -> add("dependency", name(t)));
            topic.objectTypes().forEach(t -> add("member", name(t)));
            oids(topic.oidRules());
            for (var binding : topic.genericBindings()) {
                add("binding", binding.state());
                symbol(binding.genericDomain());
                binding.alternatives().forEach(this::symbol);
            }
        }
        for (var object : plan.objects()) {
            name(object.name());
            add(object.kind(), object.baseType().map(this::name), object.modifiers().stream().sorted().toList(),
                    object.associationCardinality());
            oids(object.oidRules());
            for (var slot : object.slots()) {
                name(slot.name());
                switch (slot) {
                    case AttributeSlot a -> {
                        add("attribute", a.cardinality(), a.attribute().mandatory(), a.attribute().transientAttribute());
                        type(a.declaredType().type());
                        type(a.effectiveType().type());
                    }
                    case RoleSlot r -> {
                        var role = r.role();
                        add("role", role.cardinality(), role.aggregation(), role.ordered(), role.external(), role.hiding());
                        for (var target : role.targets()) {
                            add(name(target.base()), target.restrictions().stream().map(this::name).toList());
                        }
                    }
                }
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private void oids(List<OidRule> rules) {
        for (var rule : rules) {
            add("oid", rule.basket(), rule.domain().isPresent());
            rule.domain().ifPresent(this::symbol);
        }
    }

    private void name(TransferName n) {
        add("declaration", n.declared(), n.transfer(), name(n.canonical()));
    }

    private String name(SymbolRef ref) { return name(ref.symbol()); }
    private String name(SymbolId id) {
        var name = names.get(id);
        if (name == null) throw new IllegalArgumentException("Unnamed transfer declaration");
        return name;
    }

    private void symbol(SymbolId id) {
        add("ref", name(id));
        if (!definitions.add(id)) return;
        var symbol = plan.schema().semanticGraph().symbol(id).orElseThrow();
        switch (symbol) {
            case DomainSymbol domain -> {
                add(domain.generic(), domain.mandatory(), domain.header().metaAttributes().values().get("CRS") == null
                        ? "" : domain.header().metaAttributes().values().get("CRS").text());
                domain.baseDomain().ifPresent(this::symbol);
                type(domain.typeId());
            }
            case UnitSymbol unit -> {
                add(unit.designation(), unit.abstractUnit(), unit.conversionFunction());
                unit.base().ifPresent(this::symbol);
                unit.derivedFrom().ifPresent(this::symbol);
                unit.components().forEach(part -> {
                    add(part.operator());
                    symbol(part.unit());
                });
                unit.conversionFactors().forEach(factor ->
                        add(factor.operator(), factor.kind(), factor.decimal().map(DecimalLiteral::exactValue)));
            }
            default -> add(symbol.kind());
        }
    }

    private void range(NumericRange range) {
        add(range.minimum().map(DecimalLiteral::exactValue), range.maximum().map(DecimalLiteral::exactValue),
                range.circular(), range.direction());
        range.unit().ifPresent(this::symbol);
        range.referenceSystem().ifPresent(ref -> {
            add("system", ref.domain(), ref.axis(), ref.startBasket().map(this::name));
            symbol(ref.target());
        });
    }

    private void type(TypeId id) {
        var t = plan.type(new TypeRef(plan.snapshotId(), id)).known().orElseThrow();
        add(t.kind());
        switch (t) {
            case BooleanType ignored -> { }
            case AlignmentType a -> add(a.alignment());
            case TextType text -> add(text.textKind(), text.maxLength());
            case BlackboxType b -> add(b.blackboxKind());
            case NumericType n -> range(n.range());
            case OidType o -> {
                add(o.oidKind(), o.isNoOid());
                o.valueType().ifPresent(this::type);
            }
            case DomainReferenceType d -> symbol(d.targetDomain());
            case CollectionType c -> {
                add(c.collectionKind(), c.cardinality());
                type(c.elementType());
            }
            case EnumerationType e -> add(e.ordered(), e.circular(), e.treeValues(),
                    e.finalSubtrees().stream().sorted().toList(), e.values().stream().map(EnumerationValue::path).toList());
            case ReferenceType r -> add(r.external(), r.target().map(this::name),
                    r.restrictions().stream().map(this::name).toList());
            case StructureValueType s -> add(s.target().map(this::name), s.restrictions().stream().map(this::name).toList());
            case ClassValueType c -> add(c.structureValue(), c.restrictions().stream().map(this::name).toList());
            case AttributePathType a -> {
                add(a.mandatoryRestrictions().stream().sorted().toList());
                a.restrictions().forEach(this::type);
            }
            case CoordinateType c -> {
                add(c.dimensions(), c.multiCoordinate(), c.referenceSystem(), c.rotation());
                c.axes().forEach(this::range);
            }
            case GeometryType g -> {
                add(g.geometryKind(), g.directed(), g.withoutOverlaps(), g.lineForms().stream().map(this::name).toList(),
                        g.lineAttributes().map(this::name));
                g.vertexDomain().ifPresent(this::symbol);
                g.overlap().ifPresent(v -> {
                    switch (v) {
                        case GeometryType.Explicit e -> add(e.value().exactValue());
                        case GeometryType.TrackWidth w -> symbol(w.coordinateDomain());
                    }
                });
            }
            case FormattedType f -> {
                add(f.formatName(), f.predefined(), f.minimum(), f.maximum(), f.structure().map(this::name));
                f.baseDomain().ifPresent(this::symbol);
                f.parts().forEach(p -> add(p.attribute().map(this::name), p.width(), p.format().map(this::name), p.literal()));
            }
            case GenericType g -> add(g.name());
            default -> throw new IllegalArgumentException("Unsupported stored type " + t.kind());
        }
    }

    private void add(Object... values) {
        for (var value : values) {
            byte[] bytes = value.toString().getBytes(StandardCharsets.UTF_8);
            digest.update(Integer.toString(bytes.length).getBytes(StandardCharsets.US_ASCII));
            digest.update((byte) ':');
            digest.update(bytes);
        }
    }
}
