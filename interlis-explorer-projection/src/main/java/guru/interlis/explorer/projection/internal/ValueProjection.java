package guru.interlis.explorer.projection.internal;

import guru.interlis.explorer.projection.Projection.*;
import guru.interlis.transfer.TransferReader;
import guru.interlis.transfer.TransferEvent.*;
import guru.interlis.transfer.TransferIdentity.ObjectKey;

import guru.interlis.execution.CancellationToken;
import guru.interlis.model.CollectionType;
import guru.interlis.model.DomainReferenceType;
import guru.interlis.model.DomainSymbol;
import guru.interlis.model.FormattedType;
import guru.interlis.model.SymbolId;
import guru.interlis.model.SymbolKind;
import guru.interlis.model.SymbolRef;
import guru.interlis.model.TypeRef;
import guru.interlis.transfer.AttributeSlot;
import guru.interlis.transfer.ObjectDescriptor;
import guru.interlis.transfer.RoleSlot;
import guru.interlis.transfer.TransferGeometry;
import guru.interlis.transfer.TransferIdentity.BasketId;
import guru.interlis.transfer.TransferIdentity.TransferId;
import guru.interlis.transfer.TransferPlan;
import guru.interlis.transfer.TransferValue.*;
import guru.interlis.transfer.TransferValue;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.LocalDateTime;
import java.time.temporal.TemporalAccessor;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;

/** Shared traversal with optional JDBC-only projections at the original value positions. */
public abstract class ValueProjection<E extends Exception> {
    protected final TransferPlan plan;
    protected final StoreCodec codec;
    private final CancellationToken cancellation;
    private final Map<SymbolRef, AttributeSlot> attributes = new HashMap<>();
    private final Map<SymbolId, SymbolId> domains = new HashMap<>();
    private int referencePosition;

    protected ValueProjection(TransferPlan plan, StoreCodec codec, CancellationToken cancellation) {
        this.plan = plan;
        this.codec = codec;
        this.cancellation = cancellation;
        for (var object : plan.objects()) {
            for (var slot : object.slots()) {
                if (slot instanceof AttributeSlot attribute) {
                    attributes.put(attribute.symbol(), attribute);
                }
            }
        }
    }

    public final TransferRow transferRow(TransferReader reader, StartTransfer start) {
        if (!reader.stableIdentityNamespaces().isEmpty()) {
            throw new IllegalArgumentException("The store profile does not support stable identity aliases");
        }
        return new TransferRow(true, codec.header(start, reader.xtfEncoding()).toString());
    }

    public final BasketRow basketRow(long position, StartBasket start) {
        if (start.kind() != BasketKind.FULL || start.startState().isPresent() || start.endState().isPresent()) {
            throw new IllegalArgumentException("The store only supports FULL baskets without incremental state");
        }
        startBasket(start);
        return new BasketRow(position, start.id().value(), codec.basket(start).toString());
    }

    public final ObjectRow objectRow(long position, long basket, ObjectEvent occurrence) {
        if (occurrence.operation().isPresent()) {
            throw new IllegalArgumentException("The store does not support incremental object operations");
        }
        var value = occurrence.object();
        var identity = value.identity();
        return new ObjectRow(position, basket, codec.objectName(value.type()),
                identity.tid().map(ObjectKey::value).orElse(null), identity.oid().map(ObjectKey::value).orElse(null),
                codec.identity(identity).toString(), occurrence.consistency().name(), codec.fields(value.data()).toString());
    }

    protected abstract void scalar(Scalar row) throws E;
    protected abstract void reference(ReferenceRow row) throws E;
    protected void state(long object, String path, String state) throws E {}
    protected void element(long object, String path, int index, String type) throws E {}
    protected void invalidGeometry(long object, String path) throws E {}
    protected void geometry(long object, String path, TypeRef type, TransferGeometry value) throws E {}
    protected void embeddedAssociation(long object, String path, SymbolRef slot, TransferValue value) throws E {}
    protected void association(long object, String path, ObjectDescriptor type, Structured data,
                               RoleSlot embeddedOwner, TransferValue bareReference) throws E {}

    public final void startBasket(StartBasket basket) {
        domains.clear();
        var topics = new ArrayList<>(basket.additionalTopics());
        topics.addFirst(basket.topic());
        for (var topic : topics) {
            for (var binding : plan.topic(topic).orElseThrow().genericBindings()) {
                if (binding.alternatives().size() == 1) {
                    domains.put(binding.genericDomain(), binding.alternatives().getFirst());
                }
            }
        }
        for (var binding : basket.domainBindings()) {
            domains.put(binding.generic().symbol(), binding.concrete().symbol());
        }
    }

    public final void project(long objectPosition, Structured data) throws E {
        referencePosition = 0;
        var type = plan.object(data.type()).orElseThrow();
        if (type.kind() == SymbolKind.ASSOCIATION) {
            association(objectPosition, "", type, data, null, null);
        }
        structure(objectPosition, "", type, data);
    }

    private void structure(long object, String path, ObjectDescriptor type, Structured value) throws E {
        for (var field : value.values().entrySet()) {
            String slot = codec.slotName(field.getKey());
            String fieldPath = path + '/' + slot;
            if (type.kind() != SymbolKind.ASSOCIATION) {
                var symbol = plan.symbol(field.getKey()).known().orElseThrow();
                if (symbol.kind() == SymbolKind.ROLE) {
                    embeddedAssociation(object, fieldPath, field.getKey(), field.getValue());
                }
            }
            var attribute = attributes.get(field.getKey());
            visit(object, fieldPath, slot, attribute == null ? null : attribute.declaredType(), field.getValue());
        }
    }

    private void visit(long object, String path, String slot, TypeRef type, TransferValue value) throws E {
        cancellation.throwIfCancellationRequested();
        if (value instanceof Undefined || value instanceof Malformed
                || value instanceof Reference ref && ref.invalidOrderPosition().isPresent()) {
            state(object, path, value instanceof Undefined ? "UNDEFINED" : "INVALID");
        }
        switch (value) {
            case Structured data -> structure(object, path, plan.object(data.type()).orElseThrow(), data);
            case Repeated list -> {
                TypeRef element = elementType(type);
                for (int index = 0; index < list.values().size(); index++) {
                    var item = list.values().get(index);
                    element(object, path, index, item instanceof Structured data ? codec.objectName(data.type()) : null);
                    visit(object, path + '/' + index, slot, element, item);
                }
            }
            case Reference reference -> reference(new ReferenceRow(object, ++referencePosition, slot,
                    StoreCodec.reference(reference).toString(), reference.target().value(),
                    !(reference.target() instanceof TransferId), reference.targetBasket().map(BasketId::value).orElse(null),
                    reference.external(), null, path));
            case InvalidGeometry ignored -> invalidGeometry(object, path);
            case TransferGeometry geometry -> geometry(object, path, type, geometry);
            case Text text -> text(object, path, text.value(), temporal(type, text.value()));
            case Enumeration enumeration -> text(object, path, String.join(".", enumeration.path()), null);
            case Oid oid -> text(object, path, oid.lexeme(), null);
            case NumberValue number -> {
                var exact = number.exactValue();
                var normalized = exact.stripTrailingZeros();
                int digits = digits(normalized);
                var decimal = normalized.scale() <= 18 && (long) digits - normalized.scale() <= 20
                        ? normalized.setScale(18) : null;
                scalar(new Scalar(object, path, null, integral(number), exact.toString(), null, null, decimal,
                        plain(normalized, digits), null, null));
            }
            case BooleanValue bool -> scalar(new Scalar(object, path, null, null, null, bool.value(),
                    null, null, null, null, null));
            default -> {}
        }
    }

    // TeaVM precision() overestimates the 38-digit all-nines boundary.
    private static int digits(BigDecimal value) {
        return value.unscaledValue().abs().toString().length();
    }

    public static String plain(BigDecimal value) {
        var normalized = value.stripTrailingZeros();
        return plain(normalized, digits(normalized));
    }

    private static String plain(BigDecimal normalized, int digits) {
        if (Math.abs((long) normalized.scale()) + digits > 65_536) {
            throw new ArithmeticException("Numeric expansion exceeds the IQL limit");
        }
        return normalized.toPlainString();
    }

    private void text(long object, String path, String text, TemporalAccessor temporal) throws E {
        scalar(new Scalar(object, path, text, null, null, null, temporal instanceof LocalDate day ? day : null,
                null, null, temporal instanceof LocalTime time ? time : null,
                temporal instanceof LocalDateTime stamp ? stamp : null));
    }

    private static Long integral(NumberValue number) {
        try {
            return number.exactValue().longValueExact();
        } catch (ArithmeticException ignored) {
            return null;
        }
    }

    private TemporalAccessor temporal(TypeRef type, String value) {
        var descriptor = type == null ? null : plan.type(type).known().orElse(null);
        if (descriptor instanceof DomainReferenceType reference) {
            var domain = domain(reference.targetDomain());
            return domain == null ? null : temporal(ref(domain.typeId()), value);
        }
        if (!(descriptor instanceof FormattedType formatted) || formatted.predefined().isEmpty()) return null;
        var kind = formatted.predefined().get();
        if (value.length() > 23) return null;
        boolean variableWidth = formatted.origin() instanceof guru.interlis.model.Origin.PredefinedOrigin origin
                && origin.language() == guru.interlis.model.LanguageVersion.ILI23;
        if (variableWidth && !VARIABLE_WIDTH.matcher(value).matches()) return null;
        try {
            return switch (kind) {
                case DATE -> LocalDate.parse(value, variableWidth ? DATE23 : DATE24);
                case TIMEOFDAY -> LocalTime.parse(value, variableWidth ? TIME23 : TIME24);
                case DATETIME -> LocalDateTime.parse(value, variableWidth ? STAMP23 : STAMP24);
            };
        } catch (DateTimeParseException invalid) {
            return null;
        }
    }

    // Single-letter DateTimeFormatter fields also accept excess leading zeros.
    private static final java.util.regex.Pattern VARIABLE_WIDTH = java.util.regex.Pattern.compile(
            "(?:[0-9]{4}-[0-9]{1,2}-[0-9]{1,2}T?)?(?:[0-9]{2}:[0-9]{1,2}:[0-9]{1,2}(?:\\.[0-9]{1,3})?)?");
    private static final DateTimeFormatter DATE23 = layout("uuuu-M-d", false);
    private static final DateTimeFormatter DATE24 = layout("uuuu-MM-dd", false);
    private static final DateTimeFormatter TIME23 = layout("HH:m:s", true);
    private static final DateTimeFormatter TIME24 = layout("HH:mm:ss", true);
    private static final DateTimeFormatter STAMP23 = layout("uuuu-M-d'T'HH:m:s", true);
    private static final DateTimeFormatter STAMP24 = layout("uuuu-MM-dd'T'HH:mm:ss", true);

    private static DateTimeFormatter layout(String pattern, boolean time) {
        var builder = new java.time.format.DateTimeFormatterBuilder().appendPattern(pattern);
        if (time) builder.optionalStart().appendFraction(java.time.temporal.ChronoField.NANO_OF_SECOND, 1, 3, true).optionalEnd();
        return builder.toFormatter(java.util.Locale.ROOT).withResolverStyle(java.time.format.ResolverStyle.STRICT);
    }

    private TypeRef elementType(TypeRef type) {
        var descriptor = type == null ? null : plan.type(type).known().orElse(null);
        if (descriptor instanceof DomainReferenceType reference) {
            var domain = domain(reference.targetDomain());
            return domain == null ? null : elementType(ref(domain.typeId()));
        }
        return descriptor instanceof CollectionType collection ? ref(collection.elementType()) : type;
    }

    protected final DomainSymbol domain(SymbolId id) {
        return plan.symbol(new SymbolRef(plan.snapshotId(), domains.getOrDefault(id, id)))
                .known().orElse(null) instanceof DomainSymbol domain ? domain : null;
    }

    protected final TypeRef ref(guru.interlis.model.TypeId id) {
        return new TypeRef(plan.snapshotId(), id);
    }

}
