package clre20.cmail;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 資料庫連線（SQLite 或 MySQL／MariaDB）與兩者語法差異的處理。
 *
 * <p>SQL 寫法：
 * <ul>
 *   <li>資料表名稱照寫，MySQL 時自動加上 table-prefix（多個插件共用同一個資料庫時不會撞名）。</li>
 *   <li>建表時用型別代號：{id} 自動編號主鍵、{int} 64 位元整數、{key} 可建索引的文字、{text} 長文字、
 *       {blob} 二進位、{real} 浮點數。</li>
 *   <li>保留字欄位（key、rank、read 等）用反引號包起來，兩種資料庫都接受。</li>
 *   <li>upsert／replace／insert ignore 用這裡的方法產生。</li>
 * </ul>
 *
 * <p>啟動時用 {@link #openAndMigrate} 開啟：會比對上次使用的資料庫（database-state.yml）與設定，
 * 不一致時先把舊資料庫升級到目前的結構，再把資料搬到新的資料庫（只搬到空的資料表，不會覆蓋或重複）。
 */
public final class SqlStore implements AutoCloseable {

    /** 後台訊息的來源：插件啟動時用 {@link #setText} 接上自己的 messages.yml（鍵見下方 text 呼叫）。 */
    @FunctionalInterface
    public interface Text {
        String get(String key, Object... vars);
    }

    /** 沒接上時只輸出鍵與變數，不寫死任何顯示文字。 */
    private static volatile Text text = (key, vars) -> key + " " + java.util.Arrays.toString(vars);

    public static void setText(Text t) {
        if (t != null) {
            text = t;
        }
    }

    public enum Type {
        SQLITE, MYSQL;

        public static Type parse(String s) {
            String v = s == null ? "" : s.trim().toLowerCase(Locale.ROOT);
            return v.equals("mysql") || v.equals("mariadb") ? MYSQL : SQLITE;
        }

        public String key() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /** 連線設定（config.yml 的 database 區段）。 */
    public record Settings(Type type, File sqliteFile, String host, int port, String database,
                           String username, String password, String prefix, String properties) {

        public static Settings load(JavaPlugin plugin, ConfigurationSection c, String defaultFile, String defaultPrefix) {
            String file = c == null ? defaultFile : c.getString("sqlite-file", defaultFile);
            if (file == null || file.isBlank() || file.contains("..")) {
                file = defaultFile;
            }
            ConfigurationSection m = c == null ? null : c.getConfigurationSection("mysql");
            String prefix = m == null ? defaultPrefix : m.getString("table-prefix", defaultPrefix);
            if (prefix == null || !prefix.matches("[A-Za-z0-9_]{0,32}")) {
                prefix = defaultPrefix;
            }
            return new Settings(Type.parse(c == null ? "sqlite" : c.getString("type", "sqlite")),
                    new File(plugin.getDataFolder(), file),
                    m == null ? "localhost" : m.getString("host", "localhost"),
                    m == null ? 3306 : Math.max(1, Math.min(65535, m.getInt("port", 3306))),
                    m == null ? "minecraft" : m.getString("database", "minecraft"),
                    m == null ? "root" : m.getString("username", "root"),
                    m == null ? "" : m.getString("password", ""),
                    prefix,
                    m == null ? "" : m.getString("properties", ""));
        }

        public Settings withType(Type t) {
            return new Settings(t, sqliteFile, host, port, database, username, password, prefix, properties);
        }

        /** 給後台看的位置（不含密碼）。 */
        public String describe() {
            return type == Type.SQLITE ? sqliteFile.getName() : username + "@" + host + ":" + port + "/" + database;
        }
    }

    /** 建立與升級資料表（每次啟動都會跑，必須可以重複執行）。 */
    @FunctionalInterface
    public interface Schema {
        void apply(SqlStore db) throws SQLException;
    }

    private static final int MAX_CACHED_SQL = 1024;
    private static final int COPY_BATCH = 500;

    private final Settings settings;
    private final Pattern tablePattern;
    private final Map<String, String> rewritten = new ConcurrentHashMap<>();
    private static final long VALIDATE_INTERVAL_MS = 30_000L;

    private Connection connection;
    private Connection proxy;
    private long lastValidated;

    private SqlStore(Settings settings, Collection<String> tables) {
        this.settings = settings;
        if (settings.type() == Type.MYSQL && !settings.prefix().isEmpty() && !tables.isEmpty()) {
            List<String> quoted = new ArrayList<>();
            for (String t : tables) {
                quoted.add(Pattern.quote(t));
            }
            tablePattern = Pattern.compile("(?<![A-Za-z0-9_.`'])(" + String.join("|", quoted) + ")(?![A-Za-z0-9_`'])");
        } else {
            tablePattern = null;
        }
    }

    /** 直接開啟（不比對、不搬資料）。 */
    public static SqlStore open(Settings settings, Collection<String> tables) throws SQLException {
        SqlStore s = new SqlStore(settings, tables);
        s.connection();
        return s;
    }

    /**
     * 開啟設定的資料庫並建立／升級資料表；上次用的資料庫類型不同時，先升級舊資料庫，再把資料搬過來。
     *
     * @param tables 資料表（依搬移順序，有外鍵的放在被參照的表後面）
     */
    public static SqlStore openAndMigrate(JavaPlugin plugin, Settings settings, List<String> tables, Schema schema)
            throws SQLException {
        return openAndMigrate(plugin.getDataFolder(), plugin.getLogger(), settings, tables, schema);
    }

    /** 同上，不需要插件實例（給不依賴 Bukkit 的程式碼與測試用）；狀態檔放在 dataFolder。 */
    public static SqlStore openAndMigrate(File dataFolder, Logger log, Settings settings, List<String> tables, Schema schema)
            throws SQLException {
        File stateFile = new File(dataFolder, "database-state.yml");
        YamlConfiguration state = YamlConfiguration.loadConfiguration(stateFile);
        Type last;
        if (state.contains("type")) {
            last = Type.parse(state.getString("type"));
        } else {
            // 還沒有紀錄：以前只支援 SQLite，有舊檔案就當作上次用 SQLite
            last = settings.sqliteFile().isFile() ? Type.SQLITE : settings.type();
        }

        SqlStore target = open(settings, tables);
        try {
            schema.apply(target);
            if (last != settings.type()) {
                Settings oldSettings = settings.withType(last);
                log.info(text.get("db-migrate-start", "from", last.key(), "to", settings.type().key(),
                        "source", oldSettings.describe()));
                SqlStore source;
                try {
                    source = open(oldSettings, tables);
                } catch (SQLException e) {
                    throw new SQLException(text.get("db-migrate-open-failed", "source", oldSettings.describe(),
                            "reason", e.getMessage(), "from", last.key()), e);
                }
                try (source) {
                    schema.apply(source);
                    copyAll(source, target, tables, log);
                }
            }
        } catch (SQLException | RuntimeException e) {
            target.close();
            throw e;
        }
        state.set("type", settings.type().key());
        try {
            state.save(stateFile);
        } catch (IOException e) {
            log.warning(text.get("db-state-failed", "reason", e.getMessage()));
        }
        return target;
    }

    private static void copyAll(SqlStore from, SqlStore to, List<String> tables, Logger log) throws SQLException {
        for (String table : tables) {
            if (!from.tableExists(table)) {
                continue;
            }
            long existing = to.count(table);
            if (existing > 0) {
                log.warning(text.get("db-migrate-skip", "table", table, "count", existing));
                continue;
            }
            List<String> columns = new ArrayList<>();
            try (Statement st = from.connection().createStatement();
                 ResultSet rs = st.executeQuery("SELECT * FROM " + from.sql(table))) {
                ResultSetMetaData md = rs.getMetaData();
                List<Integer> indexes = new ArrayList<>();
                for (int i = 1; i <= md.getColumnCount(); i++) {
                    String col = md.getColumnName(i);
                    if (to.hasColumn(table, col)) {
                        columns.add(col);
                        indexes.add(i);
                    }
                }
                if (columns.isEmpty()) {
                    continue;
                }
                List<String> quoted = new ArrayList<>();
                for (String c : columns) {
                    quoted.add("`" + c + "`");
                }
                String insert = "INSERT INTO " + to.sql(table) + " (" + String.join(", ", quoted) + ") VALUES ("
                        + "?, ".repeat(columns.size() - 1) + "?)";
                Connection tc = to.connection();
                boolean auto = tc.getAutoCommit();
                tc.setAutoCommit(false);
                long copied = 0;
                try (PreparedStatement ps = tc.prepareStatement(insert)) {
                    while (rs.next()) {
                        for (int i = 0; i < indexes.size(); i++) {
                            ps.setObject(i + 1, rs.getObject(indexes.get(i)));
                        }
                        ps.addBatch();
                        if (++copied % COPY_BATCH == 0) {
                            ps.executeBatch();
                        }
                    }
                    ps.executeBatch();
                    tc.commit();
                } catch (SQLException e) {
                    tc.rollback();
                    throw new SQLException(text.get("db-migrate-failed", "table", table, "reason", e.getMessage()), e);
                } finally {
                    tc.setAutoCommit(auto);
                }
                log.info(text.get("db-migrate-done", "table", table, "count", copied));
            }
        }
    }

    // ---------- 連線 ----------

    public Settings settings() {
        return settings;
    }

    public Type type() {
        return settings.type();
    }

    public boolean mysql() {
        return settings.type() == Type.MYSQL;
    }

    /**
     * 目前的連線；MySQL 斷線（例如閒置超過 wait_timeout）時自動重連。
     * 回傳的連線會自動改寫送出的 SQL（{@link #sql}），所以舊程式碼的 SQL 不用逐條修改。
     */
    public synchronized Connection connection() throws SQLException {
        if (connection != null && !connection.isClosed()) {
            if (!mysql()) {
                return proxy;
            }
            // MySQL 最多每 30 秒確認一次連線，不在每句 SQL 前都多一次網路往返
            long now = System.currentTimeMillis();
            if (now - lastValidated < VALIDATE_INTERVAL_MS || connection.isValid(2)) {
                if (now - lastValidated >= VALIDATE_INTERVAL_MS) {
                    lastValidated = now;
                }
                return proxy;
            }
        }
        if (connection != null) {
            try {
                connection.close();
            } catch (SQLException ignored) {
            }
        }
        connection = connect();
        proxy = rewriting(connection);
        lastValidated = System.currentTimeMillis();
        return proxy;
    }

    /** 會改寫 SQL 的連線包裝（prepareStatement、createStatement 出來的 Statement 都會改寫）。 */
    private Connection rewriting(Connection raw) {
        return (Connection) java.lang.reflect.Proxy.newProxyInstance(Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class}, (p, m, args) -> {
                    String name = m.getName();
                    if (args != null && args.length > 0 && args[0] instanceof String s
                            && (name.equals("prepareStatement") || name.equals("prepareCall") || name.equals("nativeSQL"))) {
                        args[0] = sql(s);
                    }
                    Object result = invoke(m, raw, args);
                    if (result instanceof Statement st && !(result instanceof PreparedStatement)) {
                        return rewritingStatement(st);
                    }
                    return result;
                });
    }

    private Statement rewritingStatement(Statement raw) {
        return (Statement) java.lang.reflect.Proxy.newProxyInstance(Statement.class.getClassLoader(),
                new Class<?>[]{Statement.class}, (p, m, args) -> {
                    if (args != null && args.length > 0 && args[0] instanceof String s && (m.getName().startsWith("execute")
                            || m.getName().equals("addBatch"))) {
                        args[0] = sql(s);
                    }
                    return invoke(m, raw, args);
                });
    }

    private static Object invoke(java.lang.reflect.Method m, Object target, Object[] args) throws Throwable {
        try {
            return m.invoke(target, args);
        } catch (java.lang.reflect.InvocationTargetException e) {
            throw e.getCause();
        }
    }

    private Connection connect() throws SQLException {
        if (mysql()) {
            loadDriver("com.mysql.cj.jdbc.Driver", "com.mysql.jdbc.Driver", "org.mariadb.jdbc.Driver");
            String props = settings.properties() == null ? "" : settings.properties().trim();
            if (props.startsWith("?")) {
                props = props.substring(1);
            }
            String url = "jdbc:mysql://" + settings.host() + ":" + settings.port() + "/" + settings.database()
                    + (props.isEmpty() ? "" : "?" + props);
            Connection c = DriverManager.getConnection(url, settings.username(), settings.password());
            try (Statement st = c.createStatement()) {
                st.execute("SET NAMES utf8mb4");
            }
            return c;
        }
        loadDriver("org.sqlite.JDBC");
        File file = settings.sqliteFile();
        File parent = file.getParentFile();
        if (parent != null && !parent.exists()) {
            parent.mkdirs();
        }
        Connection c = DriverManager.getConnection("jdbc:sqlite:" + file.getAbsolutePath());
        try (Statement st = c.createStatement()) {
            st.execute("PRAGMA busy_timeout=5000");
        }
        return c;
    }

    private static void loadDriver(String... names) {
        for (String n : names) {
            try {
                Class.forName(n);
                return;
            } catch (ClassNotFoundException ignored) {
            }
        }
    }

    /** 寫入失敗後呼叫：下次取得連線時一定重新確認（斷線就重連），不等 30 秒的確認間隔。 */
    public synchronized void markSuspect() {
        lastValidated = 0;
    }

    @Override
    public synchronized void close() {
        if (connection != null) {
            try {
                connection.close();
            } catch (SQLException ignored) {
            }
            connection = null;
            proxy = null;
        }
    }

    // ---------- SQL 改寫 ----------

    /** 套上資料表前綴與型別代號。 */
    public String sql(String raw) {
        String cached = rewritten.get(raw);
        if (cached != null) {
            return cached;
        }
        String out = rewrite(raw);
        if (rewritten.size() < MAX_CACHED_SQL) {
            rewritten.put(raw, out);
        }
        return out;
    }

    private static final Pattern ON_CONFLICT = Pattern.compile("(?i)ON\\s+CONFLICT\\s*\\([^)]*\\)\\s*DO\\s+UPDATE\\s+SET");
    private static final Pattern EXCLUDED = Pattern.compile("(?i)\\bexcluded\\.`?([A-Za-z0-9_]+)`?");
    private static final Pattern MAX2 = Pattern.compile("(?i)\\bMAX\\(([^(),]+),([^(),]+)\\)");
    private static final Pattern MIN2 = Pattern.compile("(?i)\\bMIN\\(([^(),]+),([^(),]+)\\)");
    private static final Pattern NOCASE = Pattern.compile("(?i)\\s+COLLATE\\s+NOCASE");
    private static final Pattern AUTOINC = Pattern.compile("(?i)INTEGER\\s+PRIMARY\\s+KEY\\s+AUTOINCREMENT");

    private String rewrite(String raw) {
        boolean my = mysql();
        String s = raw
                .replace("{id}", my ? "BIGINT PRIMARY KEY AUTO_INCREMENT" : "INTEGER PRIMARY KEY AUTOINCREMENT")
                .replace("{int}", my ? "BIGINT" : "INTEGER")
                .replace("{key}", my ? "VARCHAR(191)" : "TEXT")
                .replace("{text}", my ? "LONGTEXT" : "TEXT")
                .replace("{blob}", my ? "LONGBLOB" : "BLOB")
                .replace("{real}", my ? "DOUBLE" : "REAL")
                .replace("{rowid}", my ? "id" : "rowid");
        if (my) {
            // SQLite 寫法自動換成 MySQL（舊程式碼的 SQL 不用逐條改）
            s = ON_CONFLICT.matcher(s).replaceAll("ON DUPLICATE KEY UPDATE");
            s = MAX2.matcher(s).replaceAll("GREATEST($1,$2)");
            s = MIN2.matcher(s).replaceAll("LEAST($1,$2)");
            s = EXCLUDED.matcher(s).replaceAll("VALUES(`$1`)");
            s = NOCASE.matcher(s).replaceAll("");
            s = AUTOINC.matcher(s).replaceAll("BIGINT PRIMARY KEY AUTO_INCREMENT");
            s = s.replace("INSERT OR REPLACE INTO", "REPLACE INTO").replace("INSERT OR IGNORE INTO", "INSERT IGNORE INTO");
        }
        if (tablePattern != null) {
            Matcher m = tablePattern.matcher(s);
            StringBuilder sb = new StringBuilder();
            while (m.find()) {
                m.appendReplacement(sb, Matcher.quoteReplacement(settings.prefix() + m.group(1)));
            }
            m.appendTail(sb);
            s = sb.toString();
        }
        return s;
    }

    /** 實際的資料表名稱（含前綴）。 */
    public String table(String name) {
        return mysql() ? settings.prefix() + name : name;
    }

    public PreparedStatement prepare(String raw) throws SQLException {
        return connection().prepareStatement(sql(raw));
    }

    public PreparedStatement prepareWithKeys(String raw) throws SQLException {
        return connection().prepareStatement(sql(raw), Statement.RETURN_GENERATED_KEYS);
    }

    public void execute(String raw) throws SQLException {
        try (Statement st = connection().createStatement()) {
            st.execute(sql(raw));
        }
    }

    /** 只在 SQLite 執行（PRAGMA 等）。 */
    public void sqlite(String raw) throws SQLException {
        if (!mysql()) {
            execute(raw);
        }
    }

    // ---------- 方言 ----------

    private static String quoteList(List<String> cols) {
        List<String> out = new ArrayList<>(cols.size());
        for (String c : cols) {
            out.add(c.startsWith("`") ? c : "`" + c + "`");
        }
        return String.join(", ", out);
    }

    private static String placeholders(int n) {
        return "?, ".repeat(Math.max(0, n - 1)) + "?";
    }

    /**
     * INSERT … 衝突時更新。updates 是「欄位 = 運算式」，運算式中用 NEW(欄位) 代表這次要寫入的值，
     * 例如 {@code count = count + NEW(count)}。updates 為空時等同 insert ignore。
     */
    public String upsert(String table, List<String> cols, List<String> keys, List<String> updates) {
        String head = "INSERT INTO " + table + " (" + quoteList(cols) + ") VALUES (" + placeholders(cols.size()) + ")";
        if (updates.isEmpty()) {
            return insertIgnore(table, cols);
        }
        List<String> sets = new ArrayList<>();
        for (String u : updates) {
            String col = u.replace("`", "").trim();
            String expr = u.contains("=") ? u : "`" + col + "` = NEW(" + col + ")";
            sets.add(expr.replaceAll("NEW\\(`?([A-Za-z0-9_]+)`?\\)", mysql() ? "VALUES(`$1`)" : "excluded.`$1`"));
        }
        return mysql()
                ? head + " ON DUPLICATE KEY UPDATE " + String.join(", ", sets)
                : head + " ON CONFLICT(" + quoteList(keys) + ") DO UPDATE SET " + String.join(", ", sets);
    }

    /** INSERT OR REPLACE（整列取代）。 */
    public String replaceInto(String table, List<String> cols) {
        return (mysql() ? "REPLACE INTO " : "INSERT OR REPLACE INTO ") + table + " (" + quoteList(cols) + ") VALUES ("
                + placeholders(cols.size()) + ")";
    }

    /** INSERT OR IGNORE（主鍵或唯一鍵重複時不寫）。 */
    public String insertIgnore(String table, List<String> cols) {
        return (mysql() ? "INSERT IGNORE INTO " : "INSERT OR IGNORE INTO ") + table + " (" + quoteList(cols) + ") VALUES ("
                + placeholders(cols.size()) + ")";
    }

    // ---------- 結構 ----------

    public boolean tableExists(String table) throws SQLException {
        DatabaseMetaData md = connection().getMetaData();
        String name = table(table);
        try (ResultSet rs = md.getTables(mysql() ? connection().getCatalog() : null, null, name, new String[]{"TABLE"})) {
            if (rs.next()) {
                return true;
            }
        }
        if (mysql()) {
            return false;
        }
        try (ResultSet rs = md.getTables(null, null, name.toLowerCase(Locale.ROOT), new String[]{"TABLE"})) {
            return rs.next();
        }
    }

    public boolean hasColumn(String table, String column) throws SQLException {
        String name = table(table);
        try (ResultSet rs = connection().getMetaData().getColumns(mysql() ? connection().getCatalog() : null, null, name, null)) {
            while (rs.next()) {
                if (column.equalsIgnoreCase(rs.getString("COLUMN_NAME"))) {
                    return true;
                }
            }
        }
        return false;
    }

    /** 欄位不存在時新增（type 可用型別代號，例如 "{text} NOT NULL DEFAULT ''"）。 */
    public boolean addColumn(String table, String column, String type) throws SQLException {
        if (hasColumn(table, column)) {
            return false;
        }
        execute("ALTER TABLE " + table + " ADD COLUMN `" + column + "` " + type);
        return true;
    }

    /** 索引不存在時建立。 */
    public void createIndex(String name, String table, String columns, boolean unique) throws SQLException {
        String indexName = table(name);
        try (ResultSet rs = connection().getMetaData().getIndexInfo(mysql() ? connection().getCatalog() : null, null,
                table(table), false, false)) {
            while (rs.next()) {
                if (indexName.equalsIgnoreCase(rs.getString("INDEX_NAME"))) {
                    return;
                }
            }
        }
        try (Statement st = connection().createStatement()) {
            st.execute("CREATE " + (unique ? "UNIQUE " : "") + "INDEX " + (mysql() ? "" : "IF NOT EXISTS ")
                    + indexName + " ON " + table(table) + " (" + columns + ")");
        }
    }

    public long count(String table) throws SQLException {
        if (!tableExists(table)) {
            return 0;
        }
        try (Statement st = connection().createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + table(table))) {
            return rs.next() ? rs.getLong(1) : 0;
        }
    }
}
