/** Streaming Explorer rows and lexical SQL completion without a database driver. */
module guru.interlis.explorer.projection {
    requires transitive guru.interlis.model;
    requires transitive guru.interlis.transfer;
    requires com.google.gson;
    exports guru.interlis.explorer.projection;
    exports guru.interlis.explorer.projection.internal to guru.interlis.explorer;
}
