package guru.interlis.dbeaver.inspector;

import guru.interlis.dbeaver.datasource.InterlisDataSource;
import guru.interlis.explorer.ExplorerQueries.Occurrence;

import java.util.ArrayDeque;
import java.util.List;

/** The inspector's visits and in-flight navigation, owned by the SWT thread. */
final class InspectionHistory {
    enum Move { NEW, BACK, FORWARD }

    record ViewState(List<String> expanded, String selection) {
        static final ViewState EMPTY = new ViewState(List.of(), null);

        ViewState {
            expanded = List.copyOf(expanded);
        }
    }

    private record Visit(InterlisDataSource session, long position, ViewState state) {}

    record Load(InspectionRequest request, Move move, ViewState restore) {}

    private final ArrayDeque<Visit> back = new ArrayDeque<>();
    private final ArrayDeque<Visit> forward = new ArrayDeque<>();
    private InspectionRequest current;
    private Load pending;

    void clear() {
        pending = null;
        current = null;
        back.clear();
        forward.clear();
    }

    Load start(InspectionRequest request) {
        clear();
        return pending = new Load(request, Move.NEW, ViewState.EMPTY);
    }

    Load follow(long position) {
        return pending == null && current != null
                ? load(new Visit(current.source(), position, ViewState.EMPTY), Move.NEW) : null;
    }

    boolean canGo(Move move) {
        return pending == null && switch (move) {
            case BACK -> !back.isEmpty();
            case FORWARD -> !forward.isEmpty();
            case NEW -> false;
        };
    }

    Load go(Move move) {
        if (!canGo(move)) return null;
        return move == Move.BACK ? load(back.getFirst(), move) : load(forward.getFirst(), move);
    }

    private Load load(Visit visit, Move move) {
        var occurrence = new Occurrence(visit.position(), "");
        return pending = new Load(new InspectionRequest(visit.session(), occurrence), move, visit.state());
    }

    boolean finish(Load load, boolean loaded, ViewState leaving) {
        if (pending != load) return false;
        pending = null;
        if (!load.request().isConnected()) {
            clear();
            return false;
        }
        if (!loaded) return false;
        if (current != null) {
            var previous = new Visit(current.source(), current.occurrence().sourcePosition(), leaving);
            switch (load.move()) {
                case NEW -> {
                    back.push(previous);
                    forward.clear();
                }
                case BACK -> {
                    back.pop();
                    forward.push(previous);
                }
                case FORWARD -> {
                    forward.pop();
                    back.push(previous);
                }
            }
        }
        current = load.request();
        return true;
    }
}
