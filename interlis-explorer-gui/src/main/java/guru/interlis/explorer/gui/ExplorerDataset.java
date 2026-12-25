package guru.interlis.explorer.gui;

import guru.interlis.execution.CancellationToken;
import guru.interlis.explorer.DuckDbStore.StoredObject;
import guru.interlis.explorer.DuckDbStore;
import guru.interlis.explorer.host.ExplorerSession;
import guru.interlis.model.QualifiedName;
import guru.interlis.model.SymbolKind;
import guru.interlis.repository.FetchPolicy;
import guru.interlis.repository.HostRepositories;
import guru.interlis.repository.ModelSourceLocations;
import guru.interlis.repository.RepositoryCacheConfiguration;
import guru.interlis.repository.RepositoryConfig;
import guru.interlis.repository.RepositorySource;
import guru.interlis.transfer.ObjectDescriptor;
import guru.interlis.transfer.RoleSlot;
import guru.interlis.transfer.TransferEvent;
import guru.interlis.transfer.TransferIdentity.TransferId;
import guru.interlis.transfer.TransferPlan;
import guru.interlis.transfer.TransferValue.Reference;
import guru.interlis.validation.LocalValidator;
import guru.interlis.validation.PlanningProblem;
import guru.interlis.validation.RuntimeBindings;
import guru.interlis.validation.ValidationOptions;
import guru.interlis.validation.ValidationPlan;
import guru.interlis.validation.ValidationPlanner;
import guru.interlis.validation.ValidationPlanningResult;
import guru.interlis.validation.ValidationProfile;
import guru.interlis.validation.ValidationReport;
import guru.interlis.validation.jts.JtsGeometryEngine;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/** Adapts an imported session for Swing display and local validation. */
record ExplorerDataset(ExplorerSession session, ValidationPlanningResult validationPlanning)
        implements AutoCloseable {
    static final int OBJECT_LIMIT = 100;

    record Link(int start, int end, String menuLabel, long targetPosition) { }

    record LinkedText(String text, List<Link> links) {
        LinkedText {
            links = List.copyOf(links);
        }
    }

    private record ReferenceKey(long position, QualifiedName slot, Reference reference) { }

    /** Captured on the store's owning thread and safe to validate after the store closes. */
    record ObjectValidation(ValidationPlan plan, TransferEvent.StartBasket basket, TransferEvent.ObjectEvent object) {
        ValidationReport validate(CancellationToken cancellation) {
            return LocalValidator.validateObject(plan, basket, object, ValidationOptions.defaults(), cancellation);
        }
    }

    static ExplorerDataset open(List<Path> models, Path xtf, CancellationToken cancellation)
            throws IOException, SQLException {
        return open(models, xtf, cancellation, false);
    }

    static ExplorerDataset openWithSpatial(List<Path> models, Path xtf, CancellationToken cancellation)
            throws IOException, SQLException {
        return open(models, xtf, cancellation, true);
    }

    private static ExplorerDataset open(List<Path> models, Path xtf, CancellationToken cancellation, boolean spatial)
            throws IOException, SQLException {
        var base = xtf.toAbsolutePath().getParent();
        var sources = new LinkedHashSet<RepositorySource>();
        sources.add(ModelSourceLocations.parse(".", base));
        for (var model : models) {
            sources.add(ModelSourceLocations.parse(model.toAbsolutePath().getParent().toString(), base));
        }
        sources.add(ModelSourceLocations.parse("https://models.geo.admin.ch/", base));
        sources.add(ModelSourceLocations.parse(ModelSourceLocations.PUBLIC_REPOSITORY, base));
        var configured = new RepositoryConfig(List.copyOf(sources), FetchPolicy.defaults());
        ExplorerSession session;
        try (var repositories = HostRepositories.createObserved(base,
                RepositoryCacheConfiguration.defaults(Path.of(System.getProperty("user.home"))), ignored -> {})) {
            session = ExplorerSession.openWithModelSources(xtf, models, repositories, configured, spatial, cancellation);
        }
        try {
            cancellation.throwIfCancellationRequested();
            var bindings = RuntimeBindings.empty().withGeometry(JtsGeometryEngine.standard());
            var validation = ValidationPlanner.plan(session.plan(), ValidationProfile.LOCAL_ONLY, bindings);
            cancellation.throwIfCancellationRequested();
            return new ExplorerDataset(session, validation);
        } catch (RuntimeException | Error failure) {
            try {
                session.close();
            } catch (IOException | SQLException | RuntimeException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    TransferPlan plan() {
        return session.plan();
    }

    DuckDbStore store() {
        return session.store();
    }

    Path directory() {
        return session.directory();
    }

    Set<QualifiedName> storedObjectTypes() {
        return session.storedObjectTypes();
    }

    List<StoredObject> objects(ObjectDescriptor type) throws SQLException {
        return store().objects(type.name().declared(), OBJECT_LIMIT);
    }

    List<StoredObject> objectsIncluding(ObjectDescriptor type, StoredObject selected) throws SQLException {
        var objects = objects(type);
        if (objects.stream().anyMatch(object -> object.position() == selected.position())) {
            return objects;
        }
        var visible = new ArrayList<>(objects);
        visible.add(selected);
        return List.copyOf(visible);
    }

    Map<Long, LinkedText> associationLabels(ObjectDescriptor type, List<StoredObject> objects) throws SQLException {
        if (type.kind() != SymbolKind.ASSOCIATION) {
            return Map.of();
        }
        var roles = type.slots().stream().filter(RoleSlot.class::isInstance).map(RoleSlot.class::cast).toList();
        var anonymous = objects.stream().filter(object ->
                object.object().identity().tid().isEmpty() && object.object().identity().oid().isEmpty()).toList();
        var positions = anonymous.stream().map(StoredObject::position).collect(Collectors.toSet());
        var slots = roles.stream().map(role -> role.name().declared()).collect(Collectors.toSet());
        var targets = new HashMap<ReferenceKey, Long>();
        for (var entry : store().resolvedReferences(positions, slots)) {
            targets.put(new ReferenceKey(entry.sourcePosition(), entry.slot(), entry.reference()), entry.targetPosition());
        }
        var labels = new HashMap<Long, LinkedText>();
        for (var object : anonymous) {
            var label = new StringBuilder(objectLabel(object));
            var links = new ArrayList<Link>();
            String separator = "  ";
            for (var role : roles) {
                var name = role.name().declared();
                var raw = object.object().value(role.symbol());
                var reference = raw.filter(Reference.class::isInstance).map(Reference.class::cast);
                var target = "→ " + reference.map(ExplorerDataset::displayReference).orElse(raw.isPresent() ? "Invalid" : "Absent");
                label.append(separator).append(name.last()).append(' ');
                int start = label.length();
                label.append(target);
                var position = reference.map(value -> targets.get(new ReferenceKey(object.position(), name, value)));
                position.ifPresent(resolved -> links.add(new Link(start, label.length(), name.last() + " " + target, resolved)));
                separator = ", ";
            }
            labels.put(object.position(), new LinkedText(label.toString(), links));
        }
        return Map.copyOf(labels);
    }

    static String objectLabel(StoredObject object) {
        var identity = object.object().identity();
        return identity.tid().map(tid -> "TID " + tid.value())
                .or(() -> identity.oid().map(oid -> "OID " + oid.value()))
                .orElseGet(() -> "Object " + object.position());
    }

    static String displayReference(Reference reference) {
        var target = reference.target();
        String label = (target instanceof TransferId ? "TID " : "OID ") + target.value();
        return reference.targetBasket().map(basket -> label + " (BID " + basket.value() + ")").orElse(label);
    }

    ObjectValidation objectValidation(StoredObject selected) throws SQLException {
        var validationPlan = switch (validationPlanning) {
            case ValidationPlanningResult.Ready ready -> ready.plan();
            case ValidationPlanningResult.Rejected rejected -> throw new IllegalStateException(rejected.problems().stream()
                    .map(PlanningProblem::message).collect(Collectors.joining("\n", "Validation plan unavailable.\n", "")));
        };
        var context = store().objectContext(selected.position())
                .orElseThrow(() -> new IllegalStateException("The selected object could not be found."));
        return new ObjectValidation(validationPlan, context.basket(),
                new TransferEvent.ObjectEvent(selected.object(), Optional.empty(), context.consistency()));
    }

    @Override
    public void close() throws IOException, SQLException {
        session.close();
    }
}
