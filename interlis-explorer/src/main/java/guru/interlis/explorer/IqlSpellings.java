package guru.interlis.explorer;

import guru.interlis.model.QualifiedName;
import guru.interlis.transfer.ObjectDescriptor;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Index of legal abbreviations for one statement and one declaration namespace. */
final class IqlSpellings {
    private final IqlModel model;
    private final Set<String> full = new HashSet<>();
    private final Map<String, Integer> counts = new HashMap<>();

    static IqlSpellings objects(IqlModel model, List<ObjectDescriptor> types) {
        return new IqlSpellings(model, types.stream().map(t -> t.name().declared()).toList());
    }

    IqlSpellings(IqlModel model, List<QualifiedName> names) {
        this.model = model;
        for (var name : names) {
            full.add(name.toString());
            if (model.visible(name)) counts.merge(name.last(), 1, Integer::sum);
            String relative = model.topicRelative(name);
            if (relative != null) counts.merge(relative, 1, Integer::sum);
        }
    }

    String qualified(QualifiedName name) {
        String relative = model.topicRelative(name);
        return relative != null && !full.contains(relative) && counts.get(relative) == 1
                ? relative : name.toString();
    }

    String shortest(QualifiedName name) {
        return model.visible(name) && counts.get(name.last()) == 1 ? name.last() : qualified(name);
    }

    String correction(QualifiedName name, int segments) {
        return switch (segments) {
            case 1 -> shortest(name);
            case 2 -> qualified(name);
            default -> name.toString();
        };
    }
}
