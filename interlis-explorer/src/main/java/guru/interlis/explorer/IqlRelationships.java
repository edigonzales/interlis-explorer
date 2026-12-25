package guru.interlis.explorer;

import guru.interlis.model.Modifier;
import guru.interlis.model.SymbolKind;
import guru.interlis.model.SymbolRef;
import guru.interlis.model.calculation.AssociationCardinalities;
import guru.interlis.transfer.ObjectDescriptor;
import guru.interlis.transfer.RoleSlot;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static guru.interlis.explorer.IqlModel.Role;
import static guru.interlis.explorer.IqlModel.shortName;

/** Effective participant routes for one model snapshot. Keep the source role even for reflexive links. */
final class IqlRelationships {
    private final IqlModel model;
    private final List<ObjectDescriptor> associations;
    private final Map<SymbolRef, List<Role>> byOwner = new HashMap<>();

    IqlRelationships(IqlModel model) {
        this.model = model;
        associations = model.plan().objects().stream().filter(t -> t.kind() == SymbolKind.ASSOCIATION).toList();
    }

    List<Role> roles(ObjectDescriptor owner) {
        return byOwner.computeIfAbsent(owner.symbol(), ignored -> computeRoles(owner));
    }

    List<Role> links(ObjectDescriptor owner, String name) {
        return roles(owner).stream().filter(r -> accessible(owner, r)
                        && shortName(r.target()).equals(name))
                .map(r -> link(r.association(), r.source(), r.target())).toList();
    }

    List<Role> outgoing(ObjectDescriptor owner, String name) {
        return roles(owner).stream().filter(r -> accessible(owner, r)
                        && shortName(r.source()).equals(name))
                .map(r -> link(r.association(), r.source(), model.roleSlots(r.association()).size() == 2 ? r.target() : null))
                .distinct().toList();
    }

    List<Role> qualified(ObjectDescriptor owner, String source, String association) {
        return model.resolve(outgoing(owner, source), association, r -> r.association().name().declared());
    }

    String qualifiedName(ObjectDescriptor owner, Role link) {
        String source = shortName(link.source());
        var name = link.association().name().declared();
        var types = outgoing(owner, source).stream().map(Role::association).toList();
        var spellings = IqlSpellings.objects(model, types);
        if (spellings.shortest(name).equals(name.last())
                && !model.booleanFilter(model.member(owner, source).orElse(null), name.last())
                && !name.last().equalsIgnoreCase("FIRST") && !name.last().equalsIgnoreCase("LAST")) return name.last();
        return spellings.qualified(name);
    }

    String qualifiedPath(ObjectDescriptor owner, Role link) {
        return shortName(link.source()) + "[" + qualifiedName(owner, link) + "]";
    }

    Role linkFor(ObjectDescriptor owner, Role participant) {
        if (!accessible(owner, participant)) return null;
        return link(participant.association(), participant.source(),
                model.roleSlots(participant.association()).size() == 2 ? participant.target() : null);
    }

    private Role link(ObjectDescriptor association, RoleSlot source, RoleSlot opposite) {
        var slots = model.roleSlots(association);
        var cardinality = opposite == null ? guru.interlis.model.Cardinality.unboundedFrom(0)
                : AssociationCardinalities.links(slots.size(), opposite.role().cardinality(),
                association.associationCardinality().orElseThrow());
        return new Role(association, source, opposite, cardinality, true);
    }

    private boolean accessible(ObjectDescriptor owner, Role route) {
        var source = route.source();
        if (source == null || source.role().external()) return false;
        if (owner.modifiers().contains(Modifier.EXTENDED) && owner.topic().equals(route.association().topic())) return true;
        return source.role().targetRoots().stream().map(root -> new SymbolRef(model.plan().snapshotId(), root))
                .anyMatch(root -> model.derives(owner, root) && model.plan().object(root)
                        .filter(type -> type.topic().equals(route.association().topic())).isPresent());
    }

    Role participant(ObjectDescriptor owner, Role link, String name) {
        return roles(owner).stream().filter(r -> r.association().equals(link.association())
                && link.source().equals(r.source()) && shortName(r.target()).equals(name))
                // An explicit traversal via a set of links preserves one end per link,
                // even for a single-valued role and repeated links between the same pair.
                .map(r -> new Role(r.association(), r.source(), r.target(), link.cardinality(), false))
                .findFirst().orElse(null);
    }

    private boolean accepts(ObjectDescriptor owner, RoleSlot source) {
        return source.role().targetRoots().stream().anyMatch(root ->
                model.derives(owner, new SymbolRef(model.plan().snapshotId(), root)));
    }

    private List<Role> computeRoles(ObjectDescriptor owner) {
        if (owner.kind() == SymbolKind.ASSOCIATION) {
            return model.roleSlots(owner).stream().map(slot -> Role.endpoint(owner, slot)).toList();
        }
        if (owner.kind() != SymbolKind.CLASS) return List.of();
        var result = new ArrayList<Role>();
        for (var association : associations) {
            var roles = model.roleSlots(association);
            for (var source : roles) {
                if (!accepts(owner, source)) continue;
                for (var target : roles) {
                    if (source.equals(target) || target.role().hiding()) continue;
                    result.add(new Role(association, source, target,
                            AssociationCardinalities.participants(roles.size(), target.role().cardinality()), false));
                }
            }
        }
        return result.stream().filter(candidate -> result.stream().noneMatch(other -> hides(other, candidate))).toList();
    }

    private boolean hides(Role other, Role candidate) {
        if (other.association().equals(candidate.association())
                || !shortName(other.source()).equals(shortName(candidate.source()))
                || !shortName(other.target()).equals(shortName(candidate.target()))) return false;
        return model.derives(other.association(), candidate.association().symbol()) && replacesBase(other)
                || model.derives(candidate.association(), other.association().symbol()) && !replacesBase(candidate);
    }

    private static boolean replacesBase(Role route) {
        return route.source().role().hiding() || route.association().modifiers().contains(Modifier.EXTENDED);
    }
}
