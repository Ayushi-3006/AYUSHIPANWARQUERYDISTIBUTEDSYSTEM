package com.distributed.service;

import org.apache.calcite.config.Lex;
import org.apache.calcite.plan.RelOptUtil;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.schema.SchemaPlus;
import org.apache.calcite.schema.impl.AbstractSchema;
import org.apache.calcite.schema.impl.AbstractTable;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.parser.SqlParser;
import org.apache.calcite.sql.validate.SqlConformanceEnum;
import org.apache.calcite.tools.FrameworkConfig;
import org.apache.calcite.tools.Frameworks;
import org.apache.calcite.tools.Planner;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rel.type.RelDataTypeFactory;

import org.springframework.stereotype.Service;

import java.util.*;

@Service
public class QueryAnalyzerService {

    private final QueryExecutorService executorService;
    private final RuleBasedOptimizerService optimizerService;

    public QueryAnalyzerService(QueryExecutorService executorService,
                                RuleBasedOptimizerService optimizerService) {
        this.executorService = executorService;
        this.optimizerService = optimizerService;
    }

    /**
     * Process the SQL: parse -> validate -> logical plan -> RBO -> execute.
     * Returns a Map that contains parse tree, logical plan(s), and execution result.
     */
    public Map<String, Object> processQuery(String sql) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("inputSql", sql);

        if (sql == null || sql.trim().isEmpty()) {
            response.put("error", "Empty SQL");
            return response;
        }

        // safe semicolon removal like original
        sql = sql.replaceAll(";+\\s*$", "").trim();
        String queryType = detectQueryType(sql);
        response.put("queryType", queryType);

        try {
            // Build a small mock schema for Calcite parsing and validation
            SchemaPlus rootSchema = Frameworks.createRootSchema(true);
            SchemaPlus mockSchema = rootSchema.add("mock_schema", new AbstractSchema());

            mockSchema.add("employees", new MockTable(Arrays.asList(
                    "id", "name", "age", "doj", "salary",
                    "department_id", "phone_no", "city"
            )));

            mockSchema.add("departments", new MockTable(Arrays.asList(
                    "dep_id", "dep_name", "manager_name", "city"
            )));

            FrameworkConfig config = Frameworks.newConfigBuilder()
                    .defaultSchema(mockSchema)
                    .parserConfig(SqlParser.config()
                            .withLex(Lex.MYSQL)
                            .withConformance(SqlConformanceEnum.DEFAULT))
                    .build();

            Planner planner = Frameworks.getPlanner(config);

            // 1) PARSE
            SqlNode parsed = planner.parse(sql);
            response.put("parsed", parsed.toString());

            // If not DQL/DML, execute directly and skip logical plan
            if (!(queryType.startsWith("DQL") || queryType.startsWith("DML"))) {
                response.put("note", "Non-DML/DQL detected. Executing directly.");
                Object execRes = executorService.executeUserQuery(sql);
                response.put("execution", execRes);
                return response;
            }

            // 2) VALIDATE
            SqlNode validated = planner.validate(parsed);

            // 3) LOGICAL PLAN (before optimization)
            RelNode logicalPlan = planner.rel(validated).rel;
            String beforePlan = RelOptUtil.toString(logicalPlan);
            response.put("logicalPlanBefore", beforePlan);

            // 4) JOIN detection: if contains JOIN, skip RBO and execute distributed join
            if (sql.toUpperCase().contains("JOIN")) {
                response.put("note", "JOIN detected → skipping RBO and using distributed execution.");
                Object execRes = executorService.executeUserQuery(sql); // Executor will route to distributed join
                response.put("execution", execRes);
                return response;
            }

            // 5) RBO (Rule-Based Optimization)
            response.put("rbo", "applying rule-based optimization");
            RelNode optimized = optimizerService.applyRules(logicalPlan);
            response.put("logicalPlanOptimized", RelOptUtil.toString(optimized));

            // 6) Execute query (single-node)
            Object execRes = executorService.executeUserQuery(sql);
            response.put("execution", execRes);

        } catch (Exception ex) {
            response.put("error", ex.getMessage());
            response.put("exception", ex.toString());
            ex.printStackTrace();
        }
        return response;
    }

    private String detectQueryType(String sql) {
        String u = sql.toUpperCase();
        if (u.startsWith("SELECT")) return "DQL (SELECT)";
        if (u.startsWith("INSERT")) return "DML (INSERT)";
        if (u.startsWith("UPDATE")) return "DML (UPDATE)";
        if (u.startsWith("DELETE")) return "DML (DELETE)";
        if (u.startsWith("CREATE") || u.startsWith("DROP") || u.startsWith("ALTER")) return "DDL";
        if (u.startsWith("GRANT") || u.startsWith("REVOKE")) return "DCL";
        if (u.startsWith("COMMIT") || u.startsWith("ROLLBACK")) return "TCL";
        return "UNKNOWN";
    }

    // -------------------------------------------------------------
    // MockTable for Calcite parsing — same behavior as original
    // -------------------------------------------------------------
    static class MockTable extends AbstractTable {
        private final List<String> columns;
        MockTable(List<String> c) { this.columns = c; }

        @Override
        public RelDataType getRowType(RelDataTypeFactory factory) {
            RelDataTypeFactory.Builder b = new RelDataTypeFactory.Builder(factory);
            for (String col : columns) {
                b.add(col, factory.createSqlType(org.apache.calcite.sql.type.SqlTypeName.VARCHAR));
            }
            return b.build();
        }
    }
}
