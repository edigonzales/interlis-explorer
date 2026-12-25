package guru.interlis.dbeaver.result;

import guru.interlis.dbeaver.datasource.InterlisDataSource;
import guru.interlis.explorer.ExplorerQueries.Occurrence;

import java.util.List;
import java.util.Optional;

/** One selected native row, with an opaque identity stable across sorting and filtering.
 * Its row occurrence and per-column occurrences are independent. */
public record QuerySelection(InterlisDataSource session, Optional<Occurrence> occurrence,
                             List<IqlResult.Cell> cells, Object rowIdentity) {
    public QuerySelection {
        cells = List.copyOf(cells);
    }
}
