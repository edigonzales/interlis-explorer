/** Model resolution and local transfer sessions for Explorer clients. */
module guru.interlis.explorer.host {
    requires transitive java.sql;
    requires transitive guru.interlis.model;
    requires transitive guru.interlis.repository;
    requires transitive guru.interlis.transfer;
    requires transitive guru.interlis.explorer;
    requires guru.interlis.compiler;
    requires guru.interlis.workspace;
    requires guru.interlis.xtf;

    exports guru.interlis.explorer.host;
}
