package guru.interlis.dbeaver.editor;

import guru.interlis.explorer.Iql;

/** Exact selected text (or the full document) and its UTF-16 document offset. */
record IqlQueryText(String text, int offset) {
    static IqlQueryText from(String document, int start, int length) {
        return length == 0 ? new IqlQueryText(document, 0)
                : new IqlQueryText(document.substring(start, start + length), start);
    }

    int documentStart(Iql.QueryException failure) {
        return offset + Math.clamp(failure.start(), 0, text.length());
    }

    int documentEnd(Iql.QueryException failure) {
        return offset + Math.clamp(failure.end(), documentStart(failure) - offset, text.length());
    }
}
