package guru.interlis.explorer;

/** SQL fragment builder shared with the TeaVM runtime. */
final class IqlJoiner {
    private final String delimiter;
    private final StringBuilder text = new StringBuilder();
    private boolean started;

    IqlJoiner(String delimiter) { this.delimiter = delimiter; }

    IqlJoiner add(String value) {
        if (started) text.append(delimiter);
        started = true;
        text.append(value);
        return this;
    }

    int length() { return text.length(); }
    @Override public String toString() { return text.toString(); }
}
