/** Model resolution, XTF import, DuckDB storage, inspection and IQL for Explorer clients. */
module guru.interlis.explorer {
    requires transitive java.sql;
    requires transitive guru.interlis.model;
    requires transitive guru.interlis.repository;
    requires transitive guru.interlis.transfer;
    requires guru.interlis.compiler;
    requires guru.interlis.workspace;
    requires guru.interlis.xtf;
    requires com.google.gson;
    requires guru.interlis.explorer.projection;
    requires duckdb.jdbc;

    exports guru.interlis.explorer;
    exports guru.interlis.explorer.host;
}
