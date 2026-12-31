package com.eda.mvp;

import com.eda.delivery.protocol.PlatformWireV2.Key;
import com.eda.delivery.protocol.PlatformWireV2.ProjectionPayload;
import com.eda.delivery.protocol.ReceiverProtocol;
import com.eda.domain.model.CanonicalTypedValue;
import com.eda.domain.model.CanonicalTypedValue.Type;
import com.eda.platform.PlatformPlanningV2;
import com.eda.platform.PlatformPlanningV2.Entry;
import com.eda.platform.PlatformPlanningV2.FullReferenceObservation;
import com.eda.platform.PlatformPlanningV2.Projection;
import java.math.BigDecimal;
import java.sql.*;
import java.util.*;

/**
 * Structured, parameterized read-only PostgreSQL source connector.
 * Never accepts raw JDBC URLs or user-supplied SQL queries.
 */
public final class PostgresJdbcSource {
    private static final String SQL_IDENT = "[A-Za-z_][A-Za-z0-9_]{0,62}";

    public record Config(
            String host,
            int port,
            String database,
            String schema,
            String table,
            List<String> primaryKeyColumns,
            String username,
            String credentialRef
    ) {
        public Config {
            host = EndpointGuard.normalizeHost(host);
            if (port < 1 || port > 65535) throw new IllegalArgumentException("invalid port");
            requireIdent(database, "database");
            schema = (schema == null || schema.isBlank()) ? "public" : schema.strip();
            requireIdent(schema, "schema");
            requireIdent(table, "table");
            if (primaryKeyColumns == null || primaryKeyColumns.isEmpty() || primaryKeyColumns.size() > 4) {
                throw new IllegalArgumentException("1 to 4 primaryKeyColumns required");
            }
            List<String> cleanedPks = new ArrayList<>(primaryKeyColumns.size());
            Set<String> seen = new HashSet<>();
            for (String col : primaryKeyColumns) {
                String c = col == null ? "" : col.strip();
                requireIdent(c, "primaryKeyColumn");
                if (!seen.add(c)) throw new IllegalArgumentException("duplicate primaryKeyColumn");
                cleanedPks.add(c);
            }
            primaryKeyColumns = List.copyOf(cleanedPks);
            if (username == null || username.isBlank() || username.length() > 128) {
                throw new IllegalArgumentException("valid username required");
            }
            username = username.strip();
            EndpointGuard.validateCredentialRef(credentialRef);
        }

        public String containerKey() {
            return schema + "." + table;
        }

        public String digest() {
            var d = new ReceiverProtocol.Digester("eda-mvp-pg-source-v1");
            d.add(host);
            d.add(Integer.toString(port));
            d.add(database);
            d.add(schema);
            d.add(table);
            d.add(Integer.toString(primaryKeyColumns.size()));
            primaryKeyColumns.forEach(d::add);
            d.add(username);
            d.add(credentialRef);
            return d.finish();
        }
    }

    public record ColumnMeta(String name, String dataType, boolean nullable) {}
    public record ConnectionCheck(boolean ok, String container, int sampledCount, List<ColumnMeta> columns) {}

    private static void requireIdent(String value, String field) {
        if (value == null || !value.matches(SQL_IDENT)) {
            throw new IllegalArgumentException("invalid SQL identifier for " + field);
        }
    }

    private static String quoteIdent(String ident) {
        requireIdent(ident, "identifier");
        return "\"" + ident + "\"";
    }

    private static Connection openReadOnly(Config cfg, EndpointGuard guard) throws SQLException {
        EndpointGuard.PinnedEndpoint pinned = guard.checkTcpEndpoint(cfg.host(), cfg.port());
        String secret = guard.resolveSecret(cfg.credentialRef());
        String url = "jdbc:postgresql://" + pinned.dialUriHost() + ":" + pinned.port() + "/" + cfg.database();
        Properties props = new Properties();
        props.setProperty("user", cfg.username());
        props.setProperty("password", secret);
        props.setProperty("ApplicationName", "eda-mvp-readonly");
        props.setProperty("connectTimeout", "5");
        props.setProperty("socketTimeout", "10");
        props.setProperty("loginTimeout", "5");
        props.setProperty("allowEncodingChanges", "false");
        props.setProperty("defaultRowFetchSize", "500");

        Connection conn = DriverManager.getConnection(url, props);
        try {
            conn.setAutoCommit(false);
            conn.setReadOnly(true);
            conn.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            try (Statement st = conn.createStatement()) {
                st.execute("SET TRANSACTION READ ONLY");
                st.execute("SET LOCAL statement_timeout = '10000'");
            }
            return conn;
        } catch (SQLException | RuntimeException e) {
            try { conn.close(); } catch (SQLException suppressed) { e.addSuppressed(suppressed); }
            throw e;
        }
    }

    private static List<ColumnMeta> inspectColumns(Connection conn, Config cfg) throws SQLException {
        List<ColumnMeta> cols = new ArrayList<>();
        String sql = """
                SELECT column_name, data_type, is_nullable
                FROM information_schema.columns
                WHERE table_schema = ? AND table_name = ?
                ORDER BY ordinal_position
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, cfg.schema());
            ps.setString(2, cfg.table());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String colName = rs.getString(1);
                    requireIdent(colName, "table column");
                    cols.add(new ColumnMeta(colName, rs.getString(2), "YES".equalsIgnoreCase(rs.getString(3))));
                }
            }
        }
        if (cols.isEmpty()) {
            throw new IllegalArgumentException("table not found or has no readable columns: " + cfg.containerKey());
        }
        Set<String> names = new HashSet<>();
        for (ColumnMeta c : cols) names.add(c.name());
        for (String pk : cfg.primaryKeyColumns()) {
            if (!names.contains(pk)) {
                throw new IllegalArgumentException("primary key column missing in table: " + pk);
            }
        }
        return cols;
    }

    public static ConnectionCheck testConnection(Config cfg, EndpointGuard guard) {
        try (Connection conn = openReadOnly(cfg, guard)) {
            try {
                List<ColumnMeta> cols = inspectColumns(conn, cfg);
                String countSql = "SELECT COUNT(*) FROM (SELECT 1 FROM "
                        + quoteIdent(cfg.schema()) + "." + quoteIdent(cfg.table())
                        + " LIMIT " + (PlatformPlanningV2.MAX_PROJECTION_KEYS + 1) + ") bounded";
                int count = 0;
                try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(countSql)) {
                    if (rs.next()) count = rs.getInt(1);
                }
                conn.rollback();
                return new ConnectionCheck(true, cfg.containerKey(), count, cols);
            } catch (SQLException | RuntimeException e) {
                conn.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new IllegalArgumentException("PostgreSQL read-only connection check failed");
        }
    }

    public static FullReferenceObservation readObservation(
            String sourceId,
            String scopeKey,
            String resourceType,
            String registrationVersion,
            long ordinal,
            Config cfg,
            EndpointGuard guard
    ) {
        try (Connection conn = openReadOnly(cfg, guard)) {
            try {
                List<ColumnMeta> cols = inspectColumns(conn, cfg);
                StringJoiner selectCols = new StringJoiner(", ");
                for (ColumnMeta c : cols) selectCols.add(quoteIdent(c.name()));
                StringJoiner orderCols = new StringJoiner(", ");
                for (String pk : cfg.primaryKeyColumns()) orderCols.add(quoteIdent(pk) + " ASC");

                String query = "SELECT " + selectCols + " FROM "
                        + quoteIdent(cfg.schema()) + "." + quoteIdent(cfg.table())
                        + " ORDER BY " + orderCols;

                List<Entry> entries = new ArrayList<>();
                try (PreparedStatement ps = conn.prepareStatement(query);
                     ResultSet rs = ps.executeQuery()) {
                    ResultSetMetaData meta = rs.getMetaData();
                    int colCount = meta.getColumnCount();
                    Map<String, Integer> colIndex = new HashMap<>();
                    for (int i = 1; i <= colCount; i++) {
                        colIndex.put(cols.get(i - 1).name(), i);
                    }

                    while (rs.next()) {
                        if (entries.size() >= PlatformPlanningV2.MAX_PROJECTION_KEYS) {
                            throw new IllegalArgumentException("PostgreSQL table exceeds MVP snapshot row cap");
                        }
                        String recordId = buildRecordKey(rs, cfg.primaryKeyColumns(), colIndex);
                        Map<String, CanonicalTypedValue> fields = new TreeMap<>();
                        for (int i = 1; i <= colCount; i++) {
                            String colName = cols.get(i - 1).name();
                            fields.put(colName, toTypedValue(rs, i, meta.getColumnType(i)));
                        }
                        entries.add(new Entry(
                                Key.resource(cfg.containerKey(), resourceType, recordId),
                                ProjectionPayload.encode(fields)
                        ));
                    }
                }
                conn.rollback();
                Projection projection = new Projection(entries);
                String revision = "pg-" + projection.digest().substring(0, 24);
                return new FullReferenceObservation(sourceId, scopeKey, registrationVersion, ordinal, revision, projection);
            } catch (SQLException | RuntimeException e) {
                conn.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new IllegalArgumentException("PostgreSQL snapshot observation failed");
        }
    }

    private static String buildRecordKey(ResultSet rs, List<String> pks, Map<String, Integer> colIndex) throws SQLException {
        if (pks.size() == 1) {
            Object raw = rs.getObject(colIndex.get(pks.get(0)));
            if (raw == null) throw new IllegalArgumentException("NULL primary key encountered");
            String key = raw.toString().strip();
            if (key.isEmpty()) throw new IllegalArgumentException("blank primary key encountered");
            return key;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < pks.size(); i++) {
            Object raw = rs.getObject(colIndex.get(pks.get(i)));
            if (raw == null) throw new IllegalArgumentException("NULL composite primary key encountered");
            String part = raw.toString().strip();
            if (part.isEmpty()) throw new IllegalArgumentException("blank composite primary key encountered");
            if (i > 0) sb.append('|');
            sb.append(part.length()).append(':').append(part);
        }
        return sb.toString();
    }

    static CanonicalTypedValue toTypedValue(ResultSet rs, int index, int sqlType) throws SQLException {
        Object obj = rs.getObject(index);
        if (obj == null || rs.wasNull()) {
            return new CanonicalTypedValue(Type.NULL, null);
        }
        return switch (sqlType) {
            case Types.BOOLEAN, Types.BIT -> new CanonicalTypedValue(Type.BOOLEAN, rs.getBoolean(index));
            case Types.TINYINT, Types.SMALLINT, Types.INTEGER, Types.BIGINT ->
                    new CanonicalTypedValue(Type.INTEGER, Long.toString(rs.getLong(index)));
            case Types.NUMERIC, Types.DECIMAL, Types.REAL, Types.FLOAT, Types.DOUBLE -> {
                BigDecimal dec = rs.getBigDecimal(index);
                yield new CanonicalTypedValue(Type.DECIMAL, canonicalDecimal(dec));
            }
            case Types.TIMESTAMP, Types.TIMESTAMP_WITH_TIMEZONE -> {
                Timestamp ts = rs.getTimestamp(index);
                yield new CanonicalTypedValue(Type.STRING, ts.toInstant().toString());
            }
            default -> {
                if (obj instanceof byte[] bytes) {
                    yield new CanonicalTypedValue(Type.STRING, HexFormat.of().formatHex(bytes));
                }
                yield new CanonicalTypedValue(Type.STRING, obj.toString());
            }
        };
    }

    static String canonicalDecimal(BigDecimal value) {
        BigDecimal stripped = value.stripTrailingZeros();
        if (stripped.compareTo(BigDecimal.ZERO) == 0) return "0";
        if (stripped.scale() < 0) stripped = stripped.setScale(0);
        return stripped.toPlainString();
    }
}
