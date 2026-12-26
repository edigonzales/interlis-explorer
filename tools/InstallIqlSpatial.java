import java.sql.DriverManager;

/** Provision the signed extension in the same user directory as the handbook tests. */
class InstallIqlSpatial {
    public static void main(String[] args) throws Exception {
        try (var connection = DriverManager.getConnection("jdbc:duckdb:");
             var statement = connection.createStatement()) {
            statement.execute("INSTALL spatial FROM 'https://extensions.duckdb.org'");
            statement.execute("LOAD spatial");
        }
    }
}
