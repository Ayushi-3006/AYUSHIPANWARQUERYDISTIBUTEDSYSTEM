package com.distributed.service;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.sql.*;
import java.util.*;

@Service
public class QueryExecutorService {

    private final DataSource mysqlDataSource;
    private final DataSource postgresDataSource;
    private final DistributedJoinService distributedJoinService;

    public QueryExecutorService(@Qualifier("mysqlDataSource") DataSource mysqlDataSource,
                                @Qualifier("postgresDataSource") DataSource postgresDataSource,
                                DistributedJoinService distributedJoinService) {
        this.mysqlDataSource = mysqlDataSource;
        this.postgresDataSource = postgresDataSource;
        this.distributedJoinService = distributedJoinService;
    }

    /**
     * Executes the SQL by routing to MySQL, PostgreSQL, or distributed join as per the original logic.
     * Returns either a List<Map<String,String>> for SELECT or a Map with rowsAffected or error.
     */
    public Object executeUserQuery(String sql) {
        if (sql == null || sql.trim().isEmpty()) {
            return Map.of("error", "Empty SQL");
        }

        String upper = sql.toUpperCase(Locale.ROOT);

        try (Connection mysqlConn = mysqlDataSource.getConnection();
             Connection pgConn = postgresDataSource.getConnection()) {

            boolean mentionsEmp = upper.contains("EMPLOYEES");
            boolean mentionsDep = upper.contains("DEPARTMENTS");
            boolean hasJoin = upper.contains(" JOIN ");

            // Employees-only -> MySQL
            if (mentionsEmp && !mentionsDep && !hasJoin) {
                return runSingleNodeQuery(mysqlConn, sql);
            }

            // Departments-only -> Postgres
            if (mentionsDep && !mentionsEmp && !hasJoin) {
                return runSingleNodeQuery(pgConn, sql);
            }

            // JOIN -> distributed execution
            if (hasJoin || (mentionsEmp && mentionsDep)) {
                return distributedJoinService.executeDistributedJoin(mysqlConn, pgConn, sql);
            }

            // Fallback -> MySQL
            return runSingleNodeQuery(mysqlConn, sql);

        } catch (Exception e) {
            e.printStackTrace();
            return Map.of("error", "Executor Error: " + e.getMessage());
        }
    }

    private Object runSingleNodeQuery(Connection conn, String sql) throws Exception {
        try (Statement st = conn.createStatement()) {
            boolean hasResult = st.execute(sql);

            if (!hasResult) {
                int updateCount = st.getUpdateCount();
                return Map.of("rowsAffected", updateCount);
            }

            // SELECT result: return list of rows
            try (ResultSet rs = st.getResultSet()) {
                List<Map<String, String>> rows = new ArrayList<>();
                ResultSetMetaData md = rs.getMetaData();
                int cols = md.getColumnCount();

                while (rs.next()) {
                    Map<String, String> row = new LinkedHashMap<>();
                    for (int i = 1; i <= cols; i++) {
                        row.put(md.getColumnLabel(i), rs.getString(i));
                    }
                    rows.add(row);
                }
                return Map.of("columns", getColumnLabels(md), "rows", rows);
            }
        }
    }

    private List<String> getColumnLabels(ResultSetMetaData md) throws SQLException {
        int cols = md.getColumnCount();
        List<String> labels = new ArrayList<>(cols);
        for (int i = 1; i <= cols; i++) labels.add(md.getColumnLabel(i));
        return labels;
    }
}
