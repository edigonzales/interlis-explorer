package guru.interlis.explorer;

import guru.interlis.transfer.ObjectDescriptor;

import java.util.List;

import static guru.interlis.explorer.IqlSyntax.Path;

/** Resolves a type and its members statically, without selecting any particular collection occurrence. */
record IqlCatalogPath(ObjectDescriptor owner, IqlModel.Member member) {
    ObjectDescriptor target(IqlModel model) {
        return member == null ? owner : model.elementTarget(member).orElse(null);
    }

    static IqlCatalogPath resolve(IqlModel model, IqlDiagnostics diagnostics, Path path) {
        var tokens = path.segments();
        int length = path.qualification();
        var prefix = new Path(tokens.subList(0, length));
        var candidates = model.describable(prefix.name());
        if (candidates.size() != 1) {
            if (model.unsupportedView(prefix.name())) {
                throw prefix.last().error("Unsupported INTERLIS view " + prefix.name());
            }
            throw diagnostics.source(prefix, candidates, model.describable(null), "class, association, structure or view");
        }
        var result = new IqlCatalogPath(candidates.getFirst(), null);
        for (int i = length; i < tokens.size(); i++) {
            var token = tokens.get(i);
            var owner = result.target(model);
            if (owner == null) throw tokens.get(i - 1).error("No common model type is known for this path");
            var member = model.member(owner, token.text()).orElse(null);
            if (member == null) {
                if (model.roles(owner).stream().anyMatch(r -> r.name().equals(token.text()))) {
                    throw token.error("Ambiguous member " + token.text() + " on " + owner.name().declared());
                }
                throw diagnostics.member(owner, token, List.of());
            }
            result = new IqlCatalogPath(owner, member);
        }
        return result;
    }
}
