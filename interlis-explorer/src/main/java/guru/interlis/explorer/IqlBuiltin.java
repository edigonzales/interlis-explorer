package guru.interlis.explorer;

import static guru.interlis.explorer.IqlBinder.Argument;
import static guru.interlis.explorer.QueryCursor.Kind;

/** Qualified INTERLIS calls. The parser, binder and completion use the same spellings. */
enum IqlBuiltin {
    CONVERT_UNIT("convertUnit", Kind.NUMBER, "Convert to the comparison operand's unit", Argument.NUMBER),
    MY_CLASS("myClass", Kind.TEXT, "Actual class or structure of an occurrence", Argument.INSTANCE),
    IS_OF_CLASS("isOfClass", Kind.BOOLEAN, "Instance of a class or subclass", Argument.INSTANCE, Argument.CLASS),
    IS_SUB_CLASS("isSubClass", Kind.BOOLEAN, "Same class or subclass", Argument.CLASS, Argument.CLASS),
    SUB_VALUE("isEnumSubVal", Kind.BOOLEAN, "Strict descendant of an enumeration node",
            Argument.ENUMERATION, Argument.ENUMERATION),
    IN_RANGE("inEnumRange", Kind.BOOLEAN, "Inclusive model range between enumeration branches",
            Argument.ENUM_VALUE, Argument.ENUMERATION, Argument.ENUMERATION),
    LEN("len", Kind.NUMBER, "Canonical length of TEXT", Argument.SINGLE_TEXT),
    LEN_M("lenM", Kind.NUMBER, "Canonical length of MTEXT", Argument.TEXT),
    TRIM("trim", Kind.TEXT, "Strip outer spaces from TEXT", Argument.SINGLE_TEXT),
    TRIM_M("trimM", Kind.TEXT, "Strip outer spaces from MTEXT", Argument.TEXT),
    ELEMENT_COUNT("elementCount", Kind.NUMBER, "Count structures in a LIST or BAG", Argument.STRUCTURES),
    OBJECT_COUNT("objectCount", Kind.NUMBER, "Count role targets. Incomplete resolution returns NULL.", Argument.ROLE_TARGETS);

    final String spelling;
    final Kind result;
    final String description;
    final java.util.List<Argument> arguments;

    IqlBuiltin(String spelling, Kind result, String description, Argument... arguments) {
        this.spelling = spelling;
        this.result = result;
        this.description = description;
        this.arguments = java.util.List.of(arguments);
    }

    static IqlBuiltin find(String name) {
        for (var fn : values()) if (fn.spelling.equalsIgnoreCase(name)) return fn;
        return null;
    }

    static IqlBuiltin qualified(IqlSyntax.Token token) {
        return token.text().regionMatches(true, 0, "INTERLIS.", 0, 9) ? find(token.text().substring(9)) : null;
    }
}
