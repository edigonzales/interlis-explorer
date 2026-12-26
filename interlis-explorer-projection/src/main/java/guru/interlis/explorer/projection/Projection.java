package guru.interlis.explorer.projection;

import guru.interlis.execution.CancellationToken;
import guru.interlis.explorer.projection.internal.StoreCodec;
import guru.interlis.explorer.projection.internal.ValueProjection;
import guru.interlis.transfer.TransferEvent.*;
import guru.interlis.transfer.TransferReader;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import guru.interlis.explorer.projection.internal.QueryProjection;

/** One FULL transfer per instance. The caller owns the reader and discards partial output on failure. */
public final class Projection {
    /** Immutable rows in physical column order. Nullable columns use Java null. */
    public sealed interface Row permits TransferRow, BasketRow, ObjectRow, Scalar, ReferenceRow {}
    public record TransferRow(boolean singleton, String header) implements Row {}
    public record BasketRow(long position, String bid, String metadata) implements Row {}
    public record ObjectRow(long position, long basketPosition, String type, String tid, String oid,
                            String identity, String consistency, String fields) implements Row {}
    public record Scalar(long objectPosition, String path, String text, Long integer, String number,
                         Boolean bool, LocalDate date, BigDecimal decimal, String plain,
                         LocalTime time, LocalDateTime timestamp) implements Row {}
    /** Target positions remain null until all candidate objects have been imported. */
    public record ReferenceRow(long sourcePosition, int position, String slot, String value, String targetKey,
                               boolean stable, String targetBasket, boolean external, Long targetPosition,
                               String path) implements Row {}

    private final ValueProjection<RuntimeException> values;
    private final Consumer<Row> output;
    private final TransferReader reader;
    private final CancellationToken cancellation;
    private long basket;
    private long object;
    private boolean started;

    /** The sink runs synchronously on the reader thread and can apply backpressure per row. */
    public Projection(TransferReader reader, CancellationToken cancellation, Consumer<Row> output) {
        this(reader, cancellation, output, null);
    }

    /** Optional derived rows use ProjectionSchema column order. */
    public Projection(TransferReader reader, CancellationToken cancellation, Consumer<Row> output,
                      BiConsumer<String, Object[]> extra) {
        this.reader = reader;
        this.cancellation = cancellation;
        this.output = output;
        var plan = reader.transferPlan();
        values = extra != null ? new QueryProjection<RuntimeException>(
                plan, new StoreCodec(plan), cancellation) {
            @Override protected void scalar(Scalar row) { output.accept(row); }
            @Override protected void reference(ReferenceRow row) { output.accept(row); }
            @Override protected void writeAssociation(long id, String type, long object, String path, String fields) {
                extra.accept("association", new Object[]{id, type, object, path, fields});
            }
            @Override protected void writeRole(long id, String slot, Long target, String path, String order,
                                                String key, boolean invalid, String malformed) {
                extra.accept("association_role", new Object[]{id, slot, target, path, order, key, invalid, malformed});
            }
            @Override protected void writeGeometry(long object, String path, String crs, byte[] wkb, String error) {
                extra.accept("geometry", new Object[]{object, path, crs, wkb, error});
            }
            @Override protected void state(long object, String path, String state) {
                extra.accept("value_state", new Object[]{object, path, state});
            }
            @Override protected void element(long object, String path, int index, String type) {
                extra.accept("collection_element", new Object[]{object, path, index, type});
            }
        } : new ValueProjection<>(plan, new StoreCodec(plan), cancellation) {
            @Override protected void scalar(Scalar row) { output.accept(row); }
            @Override protected void reference(ReferenceRow row) { output.accept(row); }
        };
    }

    /** Consumes one event with no read-ahead. Returns false at verified EOF. */
    public boolean advance() {
        var next = reader.readNext(cancellation);
        if (!started && !(next.orElse(null) instanceof StartTransfer)) {
            throw new IllegalArgumentException("Import requires a reader positioned before StartTransfer");
        }
        if (next.isEmpty()) return false;
        switch (next.orElseThrow()) {
            case StartTransfer start -> {
                output.accept(values.transferRow(reader, start));
                started = true;
            }
            case StartBasket start -> output.accept(values.basketRow(++basket, start));
            case ObjectEvent occurrence -> {
                output.accept(values.objectRow(++object, basket, occurrence));
                values.project(object, occurrence.object().data());
            }
            case EndBasket ignored -> {}
            case EndTransfer ignored -> {}
        }
        return true;
    }
}
