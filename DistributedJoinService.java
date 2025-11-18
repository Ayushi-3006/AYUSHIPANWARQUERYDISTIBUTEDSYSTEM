package com.distributed.service;

import org.springframework.stereotype.Service;

import java.sql.*;
import java.util.*;

/**
 * Distributed join service — converted from your original QueryExecutorDistributed.
 * - Preserves the original parsing / ON / WHERE / projection / postfix evaluation logic.
 * - Returns JSON-friendly Map with "columns" and "rows" (each row is a List<String>).
 *
 * NOTE: This class intentionally contains inner helper classes (TableRef, ColumnRef, Projection)
 * to keep it self-contained. These mirror the logic in your original code.
 */
@Service
public class DistributedJoinService {

    /**
     * Execute a distributed join between mysql (left) and postgres (right) based on SQL.
     * Returns Map with "columns": List<String>, "rows": List<List<String>>, "rowCount": int.
     */
    public Map<String, Object> executeDistributedJoin(Connection mysql, Connection pg, String sql) {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            Map<String, Object> result = runDistributedJoin(mysql, pg, sql);
            out.putAll(result);
        } catch (Exception ex) {
            ex.printStackTrace();
            out.put("error", ex.getMessage());
        }
        return out;
    }

    private Map<String, Object> runDistributedJoin(Connection mysql, Connection pg, String sql) throws Exception {
        if (sql == null) throw new IllegalArgumentException("SQL is null");

        String cleaned = sql.replaceAll("\\s+", " ").trim();
        String upper = cleaned.toUpperCase(Locale.ROOT);

        // Basic indices
        int idxSelect = upper.indexOf("SELECT ");
        int idxFrom = upper.indexOf(" FROM ", idxSelect);
        if (idxFrom < 0) throw new IllegalArgumentException("Malformed SQL: missing FROM");

        int idxJoin = upper.indexOf(" JOIN ", idxFrom);
        if (idxJoin < 0) throw new IllegalArgumentException("Malformed SQL: missing JOIN");

        int idxOn = upper.indexOf(" ON ", idxJoin);
        if (idxOn < 0) throw new IllegalArgumentException("Malformed SQL: missing ON for JOIN");

        // Extract SELECT clause
        String selectClause = cleaned.substring(idxSelect + 7, idxFrom).trim();

        // Extract left/right table tokens
        String leftToken = cleaned.substring(idxFrom + 6, idxJoin).trim();
        String rightToken = cleaned.substring(idxJoin + 6, idxOn).trim();

        TableRef leftRef = parseTableRef(leftToken);
        TableRef rightRef = parseTableRef(rightToken);

        // Extract ON clause (until WHERE/ORDER/GROUP/LIMIT or end)
        int idxWhere = indexOfKeyword(upper, idxOn + 4, Arrays.asList(" WHERE ", " ORDER BY ", " GROUP BY ", " LIMIT "));
        String onPart = (idxWhere < 0) ? cleaned.substring(idxOn + 4).trim() : cleaned.substring(idxOn + 4, idxWhere).trim();

        // Clean ON clause tokens
        onPart = stripQuotesAndParen(onPart);

        // Find equality operator (first '=')
        int eqIndex = onPart.indexOf('=');
        if (eqIndex < 0) throw new IllegalArgumentException("Unsupported ON clause (no '=' found): " + onPart);

        String leftSide = onPart.substring(0, eqIndex).trim().split("\\s+")[0];
        String rightSide = onPart.substring(eqIndex + 1).trim().split("\\s+")[0];

        ColumnRef leftCol = parseColumnRef(leftSide);
        ColumnRef rightCol = parseColumnRef(rightSide);

        // Ensure orientation (leftCol should belong to leftRef). If swapped, swap sides
        if (!leftCol.belongsTo(leftRef) && rightCol.belongsTo(leftRef)) {
            ColumnRef tmpC = leftCol; leftCol = rightCol; rightCol = tmpC;
            TableRef tmpT = leftRef; leftRef = rightRef; rightRef = tmpT;
        }

        // Extract WHERE clause (if any)
        String whereClause = null;
        if (idxWhere >= 0) {
            int idxEnd = indexOfKeyword(upper, idxWhere + 7, Arrays.asList(" ORDER BY ", " GROUP BY ", " LIMIT "));
            whereClause = (idxEnd < 0) ? cleaned.substring(idxWhere + 7).trim() : cleaned.substring(idxWhere + 7, idxEnd).trim();
            whereClause = whereClause.trim();
            // remove trailing semicolon if present
            whereClause = whereClause.replaceAll(";+\\s*$", "");
        }

        // Parse projections
        List<Projection> projections = parseSelect(selectClause);

        // Decide which columns to fetch
        Set<String> leftCols = new LinkedHashSet<>();
        Set<String> rightCols = new LinkedHashSet<>();
        leftCols.add(leftCol.column);
        rightCols.add(rightCol.column);

        boolean fetchLeftAll = false, fetchRightAll = false;
        for (Projection p : projections) {
            if (p.isAll()) {
                if (p.tableAlias == null) { fetchLeftAll = fetchRightAll = true; break; }
                if (p.belongsTo(leftRef)) fetchLeftAll = true;
                if (p.belongsTo(rightRef)) fetchRightAll = true;
            } else {
                if (p.belongsTo(leftRef)) leftCols.add(p.column);
                else if (p.belongsTo(rightRef)) rightCols.add(p.column);
                else { leftCols.add(p.column); rightCols.add(p.column); } // ambiguous / unqualified
            }
        }
        if (fetchLeftAll) leftCols = null;
        if (fetchRightAll) rightCols = null;

        // Fetch right side (Postgres)
        String rightSql = (rightCols == null) ? ("SELECT * FROM " + rightRef.table) : ("SELECT " + String.join(", ", rightCols) + " FROM " + rightRef.table);
        Map<String, List<Map<String,String>>> rightMap = new HashMap<>();
        List<String> rightMeta = new ArrayList<>();
        try (Statement s = pg.createStatement();
             ResultSet rs = s.executeQuery(rightSql)) {

            ResultSetMetaData md = rs.getMetaData();
            for (int i = 1; i <= md.getColumnCount(); i++) rightMeta.add(md.getColumnLabel(i));

            while (rs.next()) {
                Map<String,String> row = new LinkedHashMap<>();
                for (String c : rightMeta) row.put(c, rs.getString(c));
                String key = rs.getString(rightCol.column);
                rightMap.computeIfAbsent(key, k -> new ArrayList<>()).add(row);
            }
        }

        // Fetch left side (MySQL)
        String leftSql = (leftCols == null) ? ("SELECT * FROM " + leftRef.table) : ("SELECT " + String.join(", ", leftCols) + " FROM " + leftRef.table);
        List<Map<String,String>> leftRows = new ArrayList<>();
        List<String> leftMeta = new ArrayList<>();
        try (Statement s = mysql.createStatement();
             ResultSet rs = s.executeQuery(leftSql)) {

            ResultSetMetaData md = rs.getMetaData();
            for (int i = 1; i <= md.getColumnCount(); i++) leftMeta.add(md.getColumnLabel(i));

            while (rs.next()) {
                Map<String,String> row = new LinkedHashMap<>();
                for (String c : leftMeta) row.put(c, rs.getString(c));
                leftRows.add(row);
            }
        }

        // Build merged rows
        List<Map<String,String>> mergedRows = new ArrayList<>();
        for (Map<String,String> lrow : leftRows) {
            String key = lrow.get(leftCol.column);
            List<Map<String,String>> matches = (key == null) ? null : rightMap.get(key);
            if (matches == null) continue;
            for (Map<String,String> rrow : matches) {
                Map<String,String> merged = new LinkedHashMap<>();
                for (String c : leftMeta) merged.put("L." + c, lrow.get(c));
                for (String c : rightMeta) merged.put("R." + c, rrow.get(c));
                mergedRows.add(merged);
            }
        }

        // Prepare WHERE expression (to postfix) if present
        List<String> postfix = null;
        if (whereClause != null && !whereClause.isEmpty()) {
            postfix = toPostfix(whereClause);
        }

        // Prepare column headers (based on projections)
        List<String> headers = new ArrayList<>();
        for (Projection p : projections) headers.add(p.header());

        List<List<String>> resultRows = new ArrayList<>();

        // Iterate mergedRows, evaluate WHERE (if any), then project
        for (Map<String,String> m : mergedRows) {
            boolean pass = true;
            if (postfix != null) {
                pass = evalPostfixOnRow(postfix, m, leftRef, rightRef);
            }
            if (!pass) continue;

            List<String> outRow = new ArrayList<>();
            for (Projection p : projections) {
                String out = p.extract(m);
                outRow.add(out);
            }
            resultRows.add(outRow);
        }

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("columns", headers);
        res.put("rows", resultRows);
        res.put("rowCount", resultRows.size());
        return res;
    }

    // ----------------------------
    // Convert WHERE expression string to postfix tokens (supports AND/OR and parentheses)
    // ----------------------------
    private List<String> toPostfix(String where) {
        List<String> tokens = new ArrayList<>();
        String s = where.trim();
        int i = 0;
        int n = s.length();
        StringBuilder cur = new StringBuilder();
        while (i < n) {
            char ch = s.charAt(i);
            if (ch == '(' || ch == ')') {
                if (cur.length() > 0) {
                    tokens.add(cur.toString().trim());
                    cur.setLength(0);
                }
                tokens.add(String.valueOf(ch));
                i++;
                continue;
            }
            if (matchWordAt(s, i, "AND")) {
                if (cur.length() > 0) { tokens.add(cur.toString().trim()); cur.setLength(0); }
                tokens.add("AND");
                i += 3;
                continue;
            }
            if (matchWordAt(s, i, "OR")) {
                if (cur.length() > 0) { tokens.add(cur.toString().trim()); cur.setLength(0); }
                tokens.add("OR");
                i += 2;
                continue;
            }
            if (ch == '\'' || ch == '"') {
                char quote = ch;
                cur.append(ch);
                i++;
                while (i < n) {
                    cur.append(s.charAt(i));
                    if (s.charAt(i) == quote) { i++; break; }
                    i++;
                }
                continue;
            }
            cur.append(ch);
            i++;
        }
        if (cur.length() > 0) tokens.add(cur.toString().trim());

        List<String> output = new ArrayList<>();
        Deque<String> opStack = new ArrayDeque<>();
        Map<String, Integer> prec = new HashMap<>();
        prec.put("OR", 1);
        prec.put("AND", 2);

        for (String tk : tokens) {
            if (tk.equals("(")) {
                opStack.push(tk);
            } else if (tk.equals(")")) {
                while (!opStack.isEmpty() && !opStack.peek().equals("(")) output.add(opStack.pop());
                if (!opStack.isEmpty() && opStack.peek().equals("(")) opStack.pop();
            } else if (tk.equalsIgnoreCase("AND") || tk.equalsIgnoreCase("OR")) {
                String op = tk.toUpperCase();
                while (!opStack.isEmpty() && !opStack.peek().equals("(")
                        && prec.getOrDefault(opStack.peek(), 0) >= prec.getOrDefault(op, 0)) {
                    output.add(opStack.pop());
                }
                opStack.push(op);
            } else {
                output.add(tk);
            }
        }
        while (!opStack.isEmpty()) output.add(opStack.pop());
        return output;
    }

    // ----------------------------
    // Evaluate postfix boolean expression on merged row
    // ----------------------------
    private boolean evalPostfixOnRow(List<String> postfix, Map<String,String> row, TableRef leftRef, TableRef rightRef) {
        Deque<Boolean> st = new ArrayDeque<>();
        for (String tk : postfix) {
            if ("AND".equalsIgnoreCase(tk)) {
                if (st.size() < 2) return false;
                boolean b2 = st.pop(), b1 = st.pop();
                st.push(b1 & b2);
            } else if ("OR".equalsIgnoreCase(tk)) {
                if (st.size() < 2) return false;
                boolean b2 = st.pop(), b1 = st.pop();
                st.push(b1 | b2);
            } else {
                boolean val = evalComparisonToken(tk, row, leftRef, rightRef);
                st.push(val);
            }
        }
        return st.isEmpty() ? true : st.pop();
    }

    // ----------------------------
    // Evaluate a single comparison token against the merged row
    // token examples: e.city = 'Delhi', e.salary > 30000, d.dep_id <> 5
    // ----------------------------
    private boolean evalComparisonToken(String token, Map<String,String> row, TableRef leftRef, TableRef rightRef) {
        if (token == null) return false;
        String t = token.trim();
        // remove outer parentheses
        while (t.startsWith("(") && t.endsWith(")")) {
            t = t.substring(1, t.length() - 1).trim();
        }

        // find operator (support !=, <>, >=, <= first)
        String op = null;
        String[] parts = null;

        String[] ops = {"!=", "<>", ">=", "<=", "=", ">", "<"};
        for (String o : ops) {
            int idx = indexOfOperator(t, o);
            if (idx >= 0) {
                op = o;
                parts = new String[]{ t.substring(0, idx).trim(), t.substring(idx + o.length()).trim() };
                break;
            }
        }
        if (op == null || parts == null) {
            // unsupported token, default false
            return false;
        }

        String leftExpr = stripQuotesAndParen(parts[0]);
        String rightExpr = parts[1].trim();
        String literal = null;
        boolean rightIsColumn = false;
        if ((rightExpr.startsWith("'") && rightExpr.endsWith("'")) || (rightExpr.startsWith("\"") && rightExpr.endsWith("\""))) {
            literal = rightExpr.substring(1, rightExpr.length() - 1);
        } else {
            if (isNumeric(rightExpr)) {
                literal = rightExpr;
            } else {
                rightIsColumn = true;
            }
        }

        // Evaluate left value (could be column or literal)
        String leftVal;
        boolean leftIsCol = looksLikeColumnRef(leftExpr);
        if (leftIsCol) {
            ColumnRef cref = parseColumnRef(leftExpr);
            leftVal = fetchValueFromMerged(cref, row, leftRef, rightRef);
        } else {
            leftVal = stripQuotes(leftExpr);
        }

        String rightVal;
        if (rightIsColumn) {
            ColumnRef crefR = parseColumnRef(rightExpr);
            rightVal = fetchValueFromMerged(crefR, row, leftRef, rightRef);
        } else {
            rightVal = literal;
        }

        // Compare (handle nulls)
        if (leftVal == null && rightVal == null) {
            return "=".equals(op);
        }
        if (leftVal == null || rightVal == null) return false;

        if (isNumeric(leftVal) && isNumeric(rightVal)) {
            double a = Double.parseDouble(leftVal);
            double b = Double.parseDouble(rightVal);
            switch (op) {
                case "=": return a == b;
                case "!=":
                case "<>": return a != b;
                case ">": return a > b;
                case "<": return a < b;
                case ">=": return a >= b;
                case "<=": return a <= b;
                default: return false;
            }
        } else {
            switch (op) {
                case "=": return leftVal.equalsIgnoreCase(rightVal);
                case "!=":
                case "<>": return !leftVal.equalsIgnoreCase(rightVal);
                case ">": return leftVal.compareTo(rightVal) > 0;
                case "<": return leftVal.compareTo(rightVal) < 0;
                case ">=": return leftVal.compareTo(rightVal) >= 0;
                case "<=": return leftVal.compareTo(rightVal) <= 0;
                default: return false;
            }
        }
    }

    // ----------------------------
    // Helper: fetch value from merged row based on column ref
    // ----------------------------
    private String fetchValueFromMerged(ColumnRef cref, Map<String,String> row, TableRef leftRef, TableRef rightRef) {
        if (cref.tableAlias != null) {
            if (cref.belongsTo(leftRef)) return row.get("L." + cref.column);
            if (cref.belongsTo(rightRef)) return row.get("R." + cref.column);
        }
        String v = row.get("L." + cref.column);
        if (v != null) return v;
        return row.get("R." + cref.column);
    }

    // ----------------------------
    // Utilities
    // ----------------------------
    private static boolean isNumeric(String s) {
        if (s == null) return false;
        try { Double.parseDouble(s); return true; }
        catch (NumberFormatException ex) { return false; }
    }

    private static boolean looksLikeColumnRef(String s) {
        if (s == null) return false;
        String cleaned = s.replace("`", "").replace("\"", "").trim();
        return cleaned.matches("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)?");
    }

    private static int indexOfOperator(String s, String op) {
        int idx = -1;
        boolean inSingle = false, inDouble = false;
        for (int i = 0; i <= s.length() - op.length(); i++) {
            char c = s.charAt(i);
            if (c == '\'' && !inDouble) inSingle = !inSingle;
            if (c == '"' && !inSingle) inDouble = !inDouble;
            if (inSingle || inDouble) continue;
            if (s.regionMatches(i, op, 0, op.length())) { idx = i; break; }
        }
        return idx;
    }

    private static String stripQuotesAndParen(String s) {
        if (s == null) return null;
        return s.replace("`", "").replace("\"", "").replace("(", "").replace(")", "").trim();
    }

    private static String stripQuotes(String s) {
        if (s == null) return null;
        String t = s.trim();
        if ((t.startsWith("'") && t.endsWith("'")) || (t.startsWith("\"") && t.endsWith("\""))) {
            return t.substring(1, t.length() - 1);
        }
        return t;
    }

    private static boolean matchWordAt(String s, int pos, String word) {
        int end = pos + word.length();
        if (end > s.length()) return false;
        String sub = s.substring(pos, end);
        if (!sub.equalsIgnoreCase(word)) return false;
        boolean startOk = (pos == 0) || Character.isWhitespace(s.charAt(pos - 1)) || s.charAt(pos - 1) == '(';
        boolean endOk = (end == s.length()) || Character.isWhitespace(s.charAt(end)) || s.charAt(end) == ')';
        return startOk && endOk;
    }

    // ----------------------------
    // Mini parser helpers (table/column/projection)
    // ----------------------------
    private static TableRef parseTableRef(String token) {
        token = token.trim();
        token = token.replace("`", "").replace("\"", "");
        String[] parts = token.split("\\s+");
        if (parts.length == 1) return new TableRef(parts[0], null);
        if (parts.length >= 2) {
            if (parts[1].equalsIgnoreCase("AS") && parts.length >= 3) return new TableRef(parts[0], parts[2]);
            return new TableRef(parts[0], parts[1]);
        }
        return new TableRef(token, null);
    }

    private static ColumnRef parseColumnRef(String expr) {
        expr = expr.trim().replace("`", "").replace("\"", "");
        String[] p = expr.split("\\.");
        if (p.length == 2) return new ColumnRef(p[0].trim(), p[1].trim());
        return new ColumnRef(null, p[0].trim());
    }

    private static List<Projection> parseSelect(String clause) {
        List<Projection> out = new ArrayList<>();
        String[] parts = clause.split(",");
        for (String part : parts) {
            String token = part.trim();
            String before = token;
            String alias = null;
            int asIdx = indexOfWordIgnoreCase(before, " AS ");
            if (asIdx >= 0) {
                alias = before.substring(asIdx + 4).trim();
                before = before.substring(0, asIdx).trim();
            } else {
                String[] toks = before.split("\\s+");
                if (toks.length == 2) { alias = toks[1].trim(); before = toks[0].trim(); }
            }
            before = before.replace("`", "").replace("\"", "");
            if ("*".equals(before)) { out.add(new Projection(token, null, "*", alias)); continue; }
            if (before.endsWith(".*")) {
                String tbl = before.substring(0, before.length() - 2).trim();
                out.add(new Projection(token, tbl, "*", alias)); continue;
            }
            String[] q = before.split("\\.");
            if (q.length == 2) out.add(new Projection(token, q[0].trim(), q[1].trim(), alias));
            else out.add(new Projection(token, null, q[0].trim(), alias));
        }
        return out;
    }

    private static int indexOfKeyword(String upper, int from, List<String> keywords) {
        int best = -1;
        for (String kw : keywords) {
            int idx = upper.indexOf(kw, from);
            if (idx >= 0 && (best < 0 || idx < best)) best = idx;
        }
        return best;
    }

    private static int indexOfWordIgnoreCase(String s, String word) {
        return s.toUpperCase(Locale.ROOT).indexOf(word.toUpperCase(Locale.ROOT));
    }

    // ----------------------------
    // Small data classes (inner, mirrors original)
    // ----------------------------
    private static class TableRef {
        String table;
        String alias;
        TableRef(String t, String a) { this.table = normalizeIdent(t); this.alias = (a == null ? normalizeIdent(t) : normalizeIdent(a)); }
    }

    private static class ColumnRef {
        String tableAlias;
        String column;
        ColumnRef(String t, String c) { this.tableAlias = (t == null ? null : normalizeIdent(t)); this.column = normalizeIdent(c); }
        boolean belongsTo(TableRef tref) {
            if (tableAlias == null) return false;
            return tableAlias.equalsIgnoreCase(tref.alias) || tableAlias.equalsIgnoreCase(tref.table);
        }
    }

    private static class Projection {
        String raw;
        String tableAlias;
        String column;
        String alias;
        Projection(String raw, String tableAlias, String column, String alias) {
            this.raw = raw; this.tableAlias = (tableAlias == null ? null : normalizeIdent(tableAlias));
            this.column = normalizeIdent(column); this.alias = alias;
        }
        boolean isAll() { return "*".equals(column); }
        boolean belongsTo(TableRef tref) {
            if (tableAlias == null) return false;
            return tableAlias.equalsIgnoreCase(tref.alias) || tableAlias.equalsIgnoreCase(tref.table);
        }
        String header() { return alias != null ? alias : raw; }
        String extract(Map<String,String> merged) {
            if (isAll()) {
                StringBuilder sb = new StringBuilder();
                for (String k : merged.keySet()) {
                    String v = merged.get(k);
                    if (v != null) sb.append(v).append(" ");
                }
                return sb.toString().trim();
            }
            String v = merged.get("L." + column);
            if (v != null) return v;
            v = merged.get("R." + column);
            if (v != null) return v;
            return "NULL";
        }
    }

    private static String normalizeIdent(String s) {
        if (s == null) return null;
        return s.replace("`", "").replace("\"", "").trim();
    }
}
